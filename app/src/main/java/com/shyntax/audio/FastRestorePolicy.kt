package com.shyntax.audio

/**
 * Keputusan restore lagu terakhir saat aplikasi dibuka.
 *
 * Lagu terakhir (URI+posisi+metadata tersimpan) disiapkan segera sesudah
 * controller tersambung, tanpa menunggu pustaka selesai dimuat. Pustaka
 * menyusul di latar; antrean diperluas sesudahnya tanpa mengganggu
 * pemutaran. Pemutaran otomatis hanya bila sebelumnya memang berputar
 * (was_playing) atau pengguna menekan Play (forcePlay).
 */
object FastRestorePolicy {
    enum class Action { RESTORE_NOW, WAIT_FOR_LIBRARY, NONE }

    data class Decision(val action: Action, val shouldPlay: Boolean)

    fun decide(
        savedUri: String?,
        libraryRestoreFinished: Boolean,
        forcePlay: Boolean,
        wasPlaying: Boolean
    ): Decision {
        if (!savedUri.isNullOrBlank()) {
            // Selalu sekarang, pustaka selesai atau belum.
            return Decision(Action.RESTORE_NOW, shouldPlay = forcePlay || wasPlaying)
        }
        if (!forcePlay) return Decision(Action.NONE, shouldPlay = false)
        // Tidak ada lagu terakhir: Play berarti lagu pertama pustaka,
        // itu memang harus menunggu pustaka (atau langsung bila sudah ada).
        return if (libraryRestoreFinished) Decision(Action.RESTORE_NOW, shouldPlay = true)
        else Decision(Action.WAIT_FOR_LIBRARY, shouldPlay = true)
    }

    /**
     * Saat pustaka selesai dimuat dan pemutar hanya memegang lagu hasil
     * restore cepat, antrean diperluas ke seluruh pustaka: item sebelum
     * lagu aktif disisipkan di depan, sisanya ditambahkan di belakang,
     * tanpa menyentuh item yang sedang diputar.
     * Mengembalikan (jumlah sisip depan, indeks lagu aktif di pustaka),
     * atau null bila tidak perlu/tidak aman diperluas.
     */
    fun queueExpansion(
        playerItemCount: Int,
        playbackQueueSize: Int,
        activeIndexInLibrary: Int,
        librarySize: Int,
        alreadyExpanded: Boolean
    ): Pair<Int, Int>? {
        if (alreadyExpanded) return null
        if (playerItemCount != 1 || playbackQueueSize > 1) return null
        if (activeIndexInLibrary !in 0 until librarySize) return null
        if (librarySize <= 1) return null
        return activeIndexInLibrary to activeIndexInLibrary
    }
}
