package com.shyntax.audio

import android.content.Context
import java.io.File
import java.security.MessageDigest

/**
 * Stores user-selected custom album/track cover art in app-private `filesDir/custom_covers/`
 * keyed by SHA-256 of the track URI. Never modifies original audio files and takes top
 * precedence in `loadArtwork` over cache, embedded tags, local folder art, and online art.
 */
object ManualCoverStore {
    private const val DIR_NAME = "custom_covers"

    fun coverFileNameForUri(uri: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(uri.toByteArray(Charsets.UTF_8))
        val hex = buildString(digest.size * 2) {
            for (b in digest) {
                val v = b.toInt() and 0xFF
                append(HEX_CHARS[v ushr 4])
                append(HEX_CHARS[v and 0x0F])
            }
        }
        return "$hex.jpg"
    }

    private const val HEX_CHARS = "0123456789abcdef"

    fun coverDir(context: Context): File =
        File((context.applicationContext ?: context).filesDir, DIR_NAME)

    fun coverFile(context: Context, uri: String): File =
        File(coverDir(context), coverFileNameForUri(uri))

    fun hasManualCover(context: Context, uri: String): Boolean {
        if (uri.isBlank()) return false
        return runCatching { coverFile(context, uri).isFile }.getOrDefault(false)
    }

    fun readCoverBytes(context: Context, uri: String): ByteArray? {
        if (uri.isBlank()) return null
        return runCatching {
            val file = coverFile(context, uri)
            if (file.isFile) file.readBytes().takeIf { it.isNotEmpty() } else null
        }.getOrNull()
    }

    fun saveCoverBytes(context: Context, uri: String, bytes: ByteArray): Boolean {
        if (uri.isBlank() || bytes.isEmpty()) return false
        return runCatching {
            val dir = coverDir(context)
            if (!dir.exists()) dir.mkdirs()
            val target = File(dir, coverFileNameForUri(uri))
            val tmp = File(dir, "${target.name}.tmp")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(target)) {
                target.writeBytes(bytes)
                tmp.delete()
            }
            target.isFile && target.length() > 0L
        }.getOrDefault(false)
    }

    fun clearManualCover(context: Context, uri: String): Boolean {
        if (uri.isBlank()) return false
        return runCatching {
            val file = coverFile(context, uri)
            if (file.exists()) file.delete() else false
        }.getOrDefault(false)
    }
}
