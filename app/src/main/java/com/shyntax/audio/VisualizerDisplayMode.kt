package com.shyntax.audio

/**
 * Tiga mode tampilan visualizer di layar Putar (keputusan King):
 *
 * - [Off]: pemutar biasa, visualizer/Milkdrop berhenti total, hemat baterai.
 * - [Background]: visualizer jadi latar di belakang UI pemutar.
 * - [BackgroundFullscreen]: seperti Background, tapi sesudah 2 detik tanpa
 *   sentuhan UI pemutar fade out dan visualizer memenuhi layar; sentuh
 *   layar memunculkan UI lagi, Back keluar ke mode Background.
 */
enum class VisualizerDisplayMode(val prefValue: String, val label: String) {
    Off("off", "Mati"),
    Background("background", "Background"),
    BackgroundFullscreen("background_fullscreen", "Fullscreen");

    /** Mode berikutnya untuk satu tombol 3 fungsi: Mati -> Background -> Fullscreen -> Mati. */
    fun next(): VisualizerDisplayMode = entries[(ordinal + 1) % entries.size]

    companion object {
        fun fromPref(value: String?): VisualizerDisplayMode =
            entries.firstOrNull { it.prefValue == value } ?: Off
    }
}

/**
 * State machine murni mode tampilan + timer fade fullscreen.
 *
 * Waktu disuntikkan sebagai [nowMs] supaya bisa dites di JVM tanpa jam
 * Android. Compose yang menggerakkannya: sentuhan layar memanggil
 * [onTouch], LaunchedEffect memanggil [onTimerElapsed] sesudah jeda, dan
 * Back memanggil [onBack].
 */
data class VisualizerDisplayState(
    val mode: VisualizerDisplayMode = VisualizerDisplayMode.Off,
    val uiVisible: Boolean = true,
    val lastTouchMs: Long = 0L
) {
    /** UI pemutar sedang disembunyikan demi fullscreen (system bar ikut sembunyi). */
    val isFullscreenHidden: Boolean
        get() = mode == VisualizerDisplayMode.BackgroundFullscreen && !uiVisible

    /** Visualizer perlu dirender sama sekali (mode Mati = berhenti total). */
    val visualizerActive: Boolean get() = mode != VisualizerDisplayMode.Off

    /** Ganti mode dari tombol 3 mode: UI selalu muncul, timer mulai ulang. */
    fun onModeSelected(newMode: VisualizerDisplayMode, nowMs: Long): VisualizerDisplayState =
        copy(mode = newMode, uiVisible = true, lastTouchMs = nowMs)

    /** Satu ketuk tombol visualizer: putar ke mode berikutnya. */
    fun onCycleMode(nowMs: Long): VisualizerDisplayState =
        onModeSelected(mode.next(), nowMs)

    /**
     * Sentuhan layar: bila UI sedang sembunyi (fullscreen), sentuhan itu
     * memunculkannya lagi; dalam semua kasus timer 2 detik mulai ulang.
     */
    fun onTouch(nowMs: Long): VisualizerDisplayState =
        copy(uiVisible = true, lastTouchMs = nowMs)

    /**
     * Timer fade diperiksa pada [nowMs]: hanya mode BackgroundFullscreen
     * dengan UI tampil yang boleh menyembunyikan UI, dan hanya sesudah
     * [FADE_DELAY_MS] tanpa sentuhan.
     */
    fun onTimerElapsed(nowMs: Long): VisualizerDisplayState =
        if (mode == VisualizerDisplayMode.BackgroundFullscreen &&
            uiVisible &&
            nowMs - lastTouchMs >= FADE_DELAY_MS
        ) {
            copy(uiVisible = false)
        } else {
            this
        }

    /**
     * Back saat fullscreen tersembunyi: keluar ke mode Background (bukan
     * keluar aplikasi). Mengembalikan null bila Back bukan urusan
     * visualizer dan harus diteruskan ke perilaku biasa.
     */
    fun onBack(nowMs: Long): VisualizerDisplayState? =
        if (isFullscreenHidden) {
            copy(mode = VisualizerDisplayMode.Background, uiVisible = true, lastTouchMs = nowMs)
        } else {
            null
        }

    companion object {
        const val FADE_DELAY_MS = 2_000L
    }
}
