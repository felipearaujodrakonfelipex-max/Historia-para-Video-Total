package org.historiavideototal

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.ceil

/** Shared timing model used by video frames, TTS placement and burned-in captions. */
internal object EpisodeTimeline {
    data class SceneTiming(val index: Int, val startMs: Long, val durationMs: Long)

    fun build(scenes: JSONArray, minimumSeconds: Int): List<SceneTiming> {
        val minimumMs = minimumSeconds.coerceIn(2, 30) * 1000L
        val result = ArrayList<SceneTiming>(scenes.length())
        var cursor = 0L
        for (i in 0 until scenes.length()) {
            val scene = scenes.optJSONObject(i) ?: JSONObject()
            val dialogues = scene.optJSONArray("dialogues") ?: JSONArray()
            var speechEnd = 0L
            for (j in 0 until dialogues.length()) {
                val d = dialogues.optJSONObject(j) ?: continue
                val start = d.optLong("startMs", 0L).coerceAtLeast(0L)
                speechEnd = maxOf(speechEnd, start + estimateMs(d.optString("text")))
            }
            val narration = scene.optString("narration", "").trim()
            val narrationEnd = if (narration.isNotBlank()) speechEnd + 250L + estimateMs(narration) else 0L
            val explicit = scene.optLong("durationMs", 0L).coerceAtLeast(0L)
            val duration = maxOf(minimumMs, speechEnd + 250L, narrationEnd, explicit)
            result += SceneTiming(i, cursor, duration)
            cursor += duration
        }
        return result
    }

    fun totalDuration(timings: List<SceneTiming>): Long = timings.lastOrNull()?.let { it.startMs + it.durationMs } ?: 0L

    fun estimateMs(text: String): Long {
        val words = text.trim().split(Regex("\\s+")).count { it.isNotBlank() }
        return maxOf(900L, ceil(words / 1.8 * 1000.0).toLong() + 900L)
    }
}
