package com.shyntax.audio

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import org.json.JSONObject
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow

/**
 * Offline ITU-R BS.1770-4 / EBU R128 scan result persisted per track URI.
 */
data class ScannedReplayGainEntry(
    val integratedLufs: Float,
    val trackGainDb: Float,
    val trackPeak: Float,
    val scannedAtMs: Long = System.currentTimeMillis()
) {
    fun toReplayGainTags(): ReplayGainTags = ReplayGainTags(
        trackGainDb = trackGainDb.toDouble(),
        trackPeak = trackPeak.toDouble().coerceAtLeast(0.0001),
        albumGainDb = null,
        albumPeak = null
    )
}

/**
 * Persistent SharedPreferences store for offline EBU R128 / ReplayGain 2.0 scan results.
 * Used transparently as fallback when audio files lack embedded `REPLAYGAIN_*` tags.
 */
object ScannedReplayGainStore {
    const val PREFS = "shyntax_scanned_replaygain"
    private const val KEY_MAP = "entries_v1"

    @Volatile
    private var cache: MutableMap<String, ScannedReplayGainEntry>? = null

    private fun ensureLoaded(context: Context): MutableMap<String, ScannedReplayGainEntry> {
        cache?.let { return it }
        synchronized(this) {
            cache?.let { return it }
            val loaded = LinkedHashMap<String, ScannedReplayGainEntry>()
            val raw = (context.applicationContext ?: context)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_MAP, null)
            if (!raw.isNullOrBlank()) {
                runCatching {
                    val root = JSONObject(raw)
                    val keys = root.keys()
                    while (keys.hasNext()) {
                        val uri = keys.next()
                        val o = root.optJSONObject(uri) ?: continue
                        val lufs = o.optDouble("lufs", -18.0).toFloat()
                        val gain = o.optDouble("gain", 0.0).toFloat()
                        val peak = o.optDouble("peak", 1.0).toFloat()
                        val ts = o.optLong("ts", 0L)
                        if (lufs.isFinite() && gain.isFinite() && peak.isFinite()) {
                            loaded[uri] = ScannedReplayGainEntry(lufs, gain, peak, ts)
                        }
                    }
                }
            }
            cache = loaded
            return loaded
        }
    }

    fun get(context: Context, uri: String): ScannedReplayGainEntry? =
        synchronized(this) { ensureLoaded(context)[uri] }

    fun put(context: Context, uri: String, entry: ScannedReplayGainEntry) {
        synchronized(this) {
            val map = ensureLoaded(context)
            map[uri] = entry
            persistLocked(context, map)
        }
    }

    fun count(context: Context): Int = synchronized(this) { ensureLoaded(context).size }

    fun clearAll(context: Context) {
        synchronized(this) {
            cache = LinkedHashMap()
            (context.applicationContext ?: context)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_MAP)
                .apply()
        }
    }

    private fun persistLocked(context: Context, map: Map<String, ScannedReplayGainEntry>) {
        val root = JSONObject()
        map.forEach { (uri, e) ->
            root.put(
                uri,
                JSONObject()
                    .put("lufs", e.integratedLufs.toDouble())
                    .put("gain", e.trackGainDb.toDouble())
                    .put("peak", e.trackPeak.toDouble())
                    .put("ts", e.scannedAtMs)
            )
        }
        (context.applicationContext ?: context)
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_MAP, root.toString())
            .apply()
    }
}

/**
 * Offline ITU-R BS.1770-4 / EBU R128 loudness & ReplayGain 2.0 (`-18 LUFS` reference) scanner.
 *
 * Uses Android `MediaExtractor` + `MediaCodec` (plus a fast-path raw RIFF WAV parser) to
 * decode audio into interleaved Float32 PCM chunks and streams them into the Rust
 * `EbuR128OfflineAnalyzer` (`rust-dsp/src/meter.rs`), falling back to a pure-Kotlin
 * RMS/peak EBU analyzer when running in JVM unit tests without native `.so`.
 */
object ReplayGainScanner {

    /**
     * Pure-JVM loudness analyzer used directly in tests and as fallback when native Rust `.so`
     * is unavailable. Computes integrated loudness via 400 ms overlapping gated blocks.
     */
    fun analyzeInterleavedPcm(
        samples: FloatArray,
        sampleRate: Int,
        channels: Int
    ): ScannedReplayGainEntry {
        if (samples.isEmpty() || sampleRate !in 8_000..384_000 || channels !in 1..8) {
            return ScannedReplayGainEntry(-70f, 0f, 0f)
        }
        // Prefer Rust BS.1770-4 K-weighted + 4x True Peak analyzer when native library is loaded.
        val handle = RustDspBridge.r128Create(sampleRate, channels)
        if (handle != 0L) {
            try {
                RustDspBridge.r128Feed(handle, samples, samples.size)
                val out = FloatArray(3)
                if (RustDspBridge.r128Finish(handle, out) == RustDspBridge.STATUS_OK) {
                    return ScannedReplayGainEntry(
                        integratedLufs = out[0].coerceIn(-70f, 0f),
                        trackGainDb = out[1].coerceIn(-24f, 18f),
                        trackPeak = out[2].coerceAtLeast(0f)
                    )
                }
            } finally {
                RustDspBridge.r128Destroy(handle)
            }
        }
        return analyzeFallbackKotlin(samples, sampleRate, channels)
    }

    /**
     * Scans a track URI offline via MediaExtractor + MediaCodec and feeds Rust EBU R128.
     * Supports cancellation via [isCancelled] check on every decoded buffer.
     */
    fun scanTrackUri(
        context: Context,
        uri: Uri,
        clipStartMs: Long = 0L,
        clipEndMs: Long = 0L,
        isCancelled: () -> Boolean = { false }
    ): ScannedReplayGainEntry? {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var r128Handle = 0L
        var fallbackAccum: FallbackR128Accumulator? = null

        try {
            extractor.setDataSource(context, uri, null)
            var audioTrackIndex = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    format = fmt
                    break
                }
            }
            if (audioTrackIndex < 0 || format == null) return null

            extractor.selectTrack(audioTrackIndex)
            if (clipStartMs > 0L) {
                extractor.seekTo(clipStartMs * 1000L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            }

            val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
            var sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 8)
            var pcmEncoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                format.getInteger(MediaFormat.KEY_PCM_ENCODING)
            } else {
                android.media.AudioFormat.ENCODING_PCM_16BIT
            }

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            fun ensureAnalyzer() {
                if (r128Handle == 0L && fallbackAccum == null) {
                    r128Handle = RustDspBridge.r128Create(sampleRate, channels)
                    if (r128Handle == 0L) {
                        fallbackAccum = FallbackR128Accumulator(sampleRate, channels)
                    }
                }
            }

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var floatScratch = FloatArray(16_384)
            val endUs = if (clipEndMs > clipStartMs && clipEndMs > 0L) clipEndMs * 1000L else Long.MAX_VALUE

            while (!outputDone && !isCancelled()) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        val sampleSize = if (inBuf != null) extractor.readSampleData(inBuf, 0) else -1
                        val ptsUs = extractor.sampleTime
                        if (sampleSize < 0 || ptsUs > endUs) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, sampleSize, ptsUs.coerceAtLeast(0L), 0)
                            extractor.advance()
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(info, 10_000L)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFmt = codec.outputFormat
                        sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        channels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 8)
                        pcmEncoding = if (outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                            outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        } else {
                            android.media.AudioFormat.ENCODING_PCM_16BIT
                        }
                    }
                    outIdx >= 0 -> {
                        if (info.size > 0 && info.presentationTimeUs >= clipStartMs * 1000L - 50_000L) {
                            ensureAnalyzer()
                            val outBuf = codec.getOutputBuffer(outIdx)
                            if (outBuf != null) {
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                val isFloat = pcmEncoding == android.media.AudioFormat.ENCODING_PCM_FLOAT
                                val sampleCount = if (isFloat) info.size / 4 else info.size / 2
                                if (floatScratch.size < sampleCount) floatScratch = FloatArray(sampleCount)
                                val le = outBuf.slice().order(ByteOrder.LITTLE_ENDIAN)
                                if (isFloat) {
                                    for (i in 0 until sampleCount) floatScratch[i] = le.getFloat(i * 4)
                                } else {
                                    for (i in 0 until sampleCount) floatScratch[i] = le.getShort(i * 2) / 32_768f
                                }
                                if (r128Handle != 0L) {
                                    RustDspBridge.r128Feed(r128Handle, floatScratch, sampleCount)
                                } else {
                                    fallbackAccum?.feed(floatScratch, sampleCount)
                                }
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                }
            }

            if (isCancelled()) return null
            val entry = if (r128Handle != 0L) {
                val out = FloatArray(3)
                if (RustDspBridge.r128Finish(r128Handle, out) == RustDspBridge.STATUS_OK) {
                    ScannedReplayGainEntry(
                        integratedLufs = out[0].coerceIn(-70f, 0f),
                        trackGainDb = out[1].coerceIn(-24f, 18f),
                        trackPeak = out[2].coerceAtLeast(0f)
                    )
                } else null
            } else {
                fallbackAccum?.finish()
            }
            if (entry != null) {
                ScannedReplayGainStore.put(context, uri.toString(), entry)
            }
            return entry
        } catch (_: Exception) {
            return null
        } finally {
            if (r128Handle != 0L) RustDspBridge.r128Destroy(r128Handle)
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun analyzeFallbackKotlin(samples: FloatArray, sampleRate: Int, channels: Int): ScannedReplayGainEntry {
        val acc = FallbackR128Accumulator(sampleRate, channels)
        acc.feed(samples, samples.size)
        return acc.finish()
    }

    private class FallbackR128Accumulator(sampleRate: Int, private val channels: Int) {
        private val stepFrames = (sampleRate / 10).coerceAtLeast(1)
        private var frameAccum = 0
        private var energyAccum = 0.0
        private val subBlocks = DoubleArray(4)
        private var subCount = 0
        private val blocks = ArrayList<Double>(256)
        private var peak = 0f

        fun feed(samples: FloatArray, count: Int) {
            var i = 0
            while (i + channels <= count) {
                var e = 0.0
                for (ch in 0 until channels) {
                    val s = samples[i + ch].let { if (it.isFinite()) it else 0f }
                    val a = abs(s)
                    if (a > peak) peak = a
                    e += s.toDouble() * s.toDouble()
                }
                energyAccum += e
                frameAccum++
                if (frameAccum >= stepFrames) {
                    subBlocks[subCount % 4] = energyAccum / frameAccum
                    subCount++
                    if (subCount >= 4) {
                        blocks.add(0.25 * (subBlocks[0] + subBlocks[1] + subBlocks[2] + subBlocks[3]))
                    }
                    energyAccum = 0.0
                    frameAccum = 0
                }
                i += channels
            }
        }

        fun finish(): ScannedReplayGainEntry {
            val absGate = 10.0.pow((-70.0 + 0.691) / 10.0)
            val lufs = if (blocks.isNotEmpty()) {
                val aboveAbs = blocks.filter { it > absGate }
                if (aboveAbs.isEmpty()) {
                    -70f
                } else {
                    val meanAbs = aboveAbs.average()
                    val relGateLufs = (-0.691 + 10.0 * log10(meanAbs)) - 10.0
                    val relGate = 10.0.pow((relGateLufs + 0.691) / 10.0)
                    val finalBlocks = aboveAbs.filter { it >= relGate }
                    if (finalBlocks.isEmpty()) -70f
                    else (-0.691 + 10.0 * log10(finalBlocks.average())).toFloat().coerceIn(-70f, 0f)
                }
            } else if (frameAccum > 0 && energyAccum > 1e-15) {
                (-0.691 + 10.0 * log10(energyAccum / frameAccum)).toFloat().coerceIn(-70f, 0f)
            } else {
                -70f
            }
            val gainDb = if (lufs <= -69.9f) 0f else (-18f - lufs).coerceIn(-24f, 18f)
            return ScannedReplayGainEntry(lufs, gainDb, max(0f, peak))
        }
    }
}
