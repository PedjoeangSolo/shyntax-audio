package com.shyntax.audio

/**
 * Pure persistence helper for saving and restoring the user's ordered playback queue
 * alongside `shyntax_playback_state` without depending on Android `org.json` stubs.
 */
object PlaybackQueuePersistence {
    const val KEY_QUEUE_URIS = "queue_uris"
    const val DEFAULT_MAX_ITEMS = 500

    /**
     * Serializes an ordered list of track URI strings into a compact JSON string array,
     * preserving order, skipping blank entries, and capping at [maxItems].
     */
    fun serializeQueueUris(uris: List<String>, maxItems: Int = DEFAULT_MAX_ITEMS): String {
        val cap = maxItems.coerceAtLeast(0)
        if (cap == 0) return "[]"
        val sb = StringBuilder("[")
        var count = 0
        for (raw in uris) {
            if (raw.isBlank()) continue
            if (count >= cap) break
            if (count > 0) sb.append(',')
            sb.append('"')
            for (ch in raw) {
                when (ch) {
                    '\\' -> sb.append("\\\\")
                    '"' -> sb.append("\\\"")
                    '\n' -> sb.append("\\n")
                    '\r' -> sb.append("\\r")
                    '\t' -> sb.append("\\t")
                    else -> {
                        if (ch.code < 0x20) {
                            sb.append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                        } else {
                            sb.append(ch)
                        }
                    }
                }
            }
            sb.append('"')
            count++
        }
        sb.append(']')
        return sb.toString()
    }

    /**
     * Parses a JSON string array produced by [serializeQueueUris]. Malformed or blank
     * inputs safely return an empty list instead of throwing.
     */
    fun parseQueueUris(raw: String?, maxItems: Int = DEFAULT_MAX_ITEMS): List<String> {
        val text = raw?.trim() ?: return emptyList()
        val cap = maxItems.coerceAtLeast(0)
        if (cap == 0 || !text.startsWith("[") || !text.endsWith("]")) return emptyList()

        val result = ArrayList<String>()
        var i = 1
        val end = text.length - 1
        while (i < end && result.size < cap) {
            while (i < end && (text[i] == ' ' || text[i] == '\t' || text[i] == '\n' || text[i] == '\r' || text[i] == ',')) {
                i++
            }
            if (i >= end) break
            if (text[i] != '"') return emptyList()
            i++
            val item = StringBuilder()
            var closed = false
            while (i < end) {
                val c = text[i++]
                when {
                    c == '"' -> {
                        closed = true
                        break
                    }
                    c == '\\' -> {
                        if (i >= end) return emptyList()
                        when (val esc = text[i++]) {
                            '"', '\\', '/' -> item.append(esc)
                            'n' -> item.append('\n')
                            'r' -> item.append('\r')
                            't' -> item.append('\t')
                            'b' -> item.append('\b')
                            'f' -> item.append('\u000C')
                            'u' -> {
                                if (i + 4 > end) return emptyList()
                                val hex = text.substring(i, i + 4)
                                val code = hex.toIntOrNull(16) ?: return emptyList()
                                item.append(code.toChar())
                                i += 4
                            }
                            else -> item.append(esc)
                        }
                    }
                    else -> item.append(c)
                }
            }
            if (!closed) return emptyList()
            val value = item.toString()
            if (value.isNotBlank()) result.add(value)
        }
        return result
    }

    /**
     * Resolves a saved URI order against the current library items, keeping exact saved order
     * (including intentional duplicates), silently dropping missing/deleted items, and
     * returning `(orderedQueue, activeIndex)` if [activeUri] is present in the resolved queue.
     *
     * Returns `null` when [savedUris] cannot reconstruct a valid queue containing [activeUri],
     * allowing the caller to fall back cleanly to expanding the full library.
     */
    fun <T> resolveSavedQueueByUri(
        savedUris: List<String>,
        libraryItems: List<T>,
        activeUri: String,
        uriOf: (T) -> String
    ): Pair<List<T>, Int>? {
        if (savedUris.isEmpty() || libraryItems.isEmpty() || activeUri.isBlank()) return null
        val byUri = LinkedHashMap<String, T>(libraryItems.size)
        for (item in libraryItems) {
            val key = uriOf(item)
            if (key.isNotBlank() && !byUri.containsKey(key)) {
                byUri[key] = item
            }
        }
        val resolved = ArrayList<T>(savedUris.size)
        var activeIdx = -1
        for (uri in savedUris) {
            val item = byUri[uri] ?: continue
            if (activeIdx < 0 && uri == activeUri) {
                activeIdx = resolved.size
            }
            resolved.add(item)
        }
        if (resolved.isEmpty() || activeIdx < 0) return null
        return resolved to activeIdx
    }

    fun resolveSavedQueue(
        savedUris: List<String>,
        libraryTracks: List<Track>,
        activeUri: String
    ): Pair<List<Track>, Int>? = resolveSavedQueueByUri(
        savedUris = savedUris,
        libraryItems = libraryTracks,
        activeUri = activeUri,
        uriOf = { it.uri.toString() }
    )
}
