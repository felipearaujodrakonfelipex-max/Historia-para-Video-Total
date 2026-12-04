#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
mkdir -p "$TMP/org/json"
cat > "$TMP/org/json/JsonStubs.kt" <<'KT'
package org.json
class JSONObject(private val values: Map<String, Any?> = emptyMap()) {
    fun optJSONArray(key: String): JSONArray? = values[key] as? JSONArray
    fun optLong(key: String, fallback: Long = 0L): Long = (values[key] as? Number)?.toLong() ?: fallback
    fun optString(key: String, fallback: String = ""): String = values[key] as? String ?: fallback
}
class JSONArray(private val values: List<Any?> = emptyList()) {
    fun length(): Int = values.size
    fun optJSONObject(index: Int): JSONObject? = values.getOrNull(index) as? JSONObject
}
KT
cat > "$TMP/TimelineSmoke.kt" <<'KT'
package org.historiavideototal
import org.json.JSONArray
import org.json.JSONObject
fun main() {
    val scene1 = JSONObject(mapOf(
        "dialogues" to JSONArray(listOf(
            JSONObject(mapOf("text" to "Olá, Felipe!", "startMs" to 500L)),
            JSONObject(mapOf("text" to "Olá, Naruto!", "startMs" to 3000L))
        )),
        "narration" to "A aventura começa agora."
    ))
    val scene2 = JSONObject(mapOf("narration" to "Eles seguem pela estrada."))
    val timeline = EpisodeTimeline.build(JSONArray(listOf(scene1, scene2)), 5)
    check(timeline.size == 2)
    check(timeline[0].startMs == 0L)
    check(timeline[0].durationMs >= 3000L)
    check(timeline[1].startMs == timeline[0].durationMs)
    check(EpisodeTimeline.totalDuration(timeline) == timeline[1].startMs + timeline[1].durationMs)
    println("PASS | EpisodeTimeline Kotlin: offsets contínuos e duração suficiente para diálogos/narração")
}
KT
kotlinc "$TMP/org/json/JsonStubs.kt" "$ROOT/android/app/src/main/java/org/historiavideototal/EpisodeTimeline.kt" "$TMP/TimelineSmoke.kt" -include-runtime -d "$TMP/timeline-test.jar"
java -jar "$TMP/timeline-test.jar"
