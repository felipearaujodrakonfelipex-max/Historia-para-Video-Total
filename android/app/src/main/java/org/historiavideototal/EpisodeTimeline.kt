package org.historiavideototal

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.ceil

/** Shared absolute timeline for scene rendering, TTS and captions. */
internal object EpisodeTimeline {
    data class SceneTiming(val index: Int, val startMs: Long, val durationMs: Long)

    fun build(scenes: JSONArray, minimumSeconds: Int): List<SceneTiming> {
        val minimumMs = minimumSeconds.coerceIn(2, 30) * 1000L
        val result = ArrayList<SceneTiming>(scenes.length())
        var cursor = 0L
        for (i in 0 until scenes.length()) {
            val scene = scenes.optJSONObject(i) ?: JSONObject()
            val segments = scene.optJSONArray("segments")
            var speechEnd = 0L

            if (segments != null && segments.length() > 0) {
                for (j in 0 until segments.length()) {
                    val segment = segments.optJSONObject(j) ?: continue
                    val start = segment.optLong("startMs", 0L).coerceAtLeast(0L)
                    val text = segment.optString("text", "")
                    val duration = segment.optLong("durationMs", estimateMs(text))
                        .coerceAtLeast(estimateMs(text))
                    speechEnd = maxOf(speechEnd, safeAdd(start, duration))
                }
            } else {
                val dialogues = scene.optJSONArray("dialogues") ?: JSONArray()
                for (j in 0 until dialogues.length()) {
                    val dialogue = dialogues.optJSONObject(j) ?: continue
                    val start = dialogue.optLong("startMs", 0L).coerceAtLeast(0L)
                    speechEnd = maxOf(speechEnd, safeAdd(start, estimateMs(dialogue.optString("text"))))
                }
                val narration = scene.optString("narration", "").trim()
                if (narration.isNotBlank()) {
                    val narrationStart = if (dialogues.length() > 0) safeAdd(speechEnd, 250L) else 0L
                    speechEnd = maxOf(speechEnd, safeAdd(narrationStart, estimateMs(narration)))
                } else if (dialogues.length() == 0) {
                    val fallback = scene.optString("text", "").trim()
                    if (fallback.isNotBlank()) speechEnd = estimateMs(fallback)
                }
            }

            val explicit = scene.optLong("durationMs", 0L).coerceAtLeast(0L)
            val duration = maxOf(minimumMs, speechEnd, explicit)
            result += SceneTiming(i, cursor, duration)
            cursor = safeAdd(cursor, duration)
        }
        return result
    }

    fun totalDuration(timings: List<SceneTiming>): Long =
        timings.lastOrNull()?.let { safeAdd(it.startMs, it.durationMs) } ?: 0L

    fun splitSpeechText(text: String, maxChars: Int = 3500): List<String> {
        val limit = maxChars.coerceAtLeast(1)
        val result = mutableListOf<String>()
        var current = StringBuilder()
        for (word in text.trim().split(Regex("\\s+")).filter { it.isNotBlank() }) {
            if (word.length > limit) {
                if (current.isNotEmpty()) {
                    result += current.toString()
                    current = StringBuilder()
                }
                var offset = 0
                while (offset < word.length) {
                    val end = minOf(offset + limit, word.length)
                    result += word.substring(offset, end)
                    offset = end
                }
            } else if (current.isEmpty()) {
                current.append(word)
            } else if (current.length + 1 + word.length <= limit) {
                current.append(' ').append(word)
            } else {
                result += current.toString()
                current = StringBuilder(word)
            }
        }
        if (current.isNotEmpty()) result += current.toString()
        return result
    }

    fun estimateMs(text: String): Long {
        val clean = text.trim()
        val words = clean.split(Regex("\\s+")).count { it.isNotBlank() }
        val chunks = splitSpeechText(clean).size.coerceAtLeast(1)
        return maxOf(900L, ceil(words / 1.8 * 1000.0).toLong() + chunks * 900L)
    }

    private fun safeAdd(a: Long, b: Long): Long =
        if (Long.MAX_VALUE - a < b) Long.MAX_VALUE else a + b
}
