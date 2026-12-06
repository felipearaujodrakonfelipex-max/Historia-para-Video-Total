package org.historiavideototal

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaExtractor
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import androidx.work.ForegroundInfo
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.pm.ServiceInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import kotlin.math.min
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Native local renderer: draws every story scene into an AVC/H.264 MP4 using
 * MediaCodec's input Surface and muxes the encoded video with MediaMuxer.
 * The WorkManager request survives app process death and can be queried by ID.
 *
 * Audio is synthesized locally through AudioPipeline, encoded as AAC and muxed
 * with the H.264 video. Runtime validation checks for both tracks.
 */
class VideoRenderWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    companion object {
        const val KEY_PAYLOAD = "episode_payload" // Legacy compatibility.
        const val KEY_PAYLOAD_FILE = "episode_payload_file"
        const val TAG = "hvt-native-render"
        private const val CHANNEL = "hvt_render"
        private const val NOTIFICATION_ID = 2202
    }

    override suspend fun doWork() = withContext(Dispatchers.IO) {
        val inputFile = inputData.getString(KEY_PAYLOAD_FILE)?.let { File(it) }
        val raw = try {
            if (inputFile != null) {
                val allowedDirectory = File(applicationContext.filesDir, "episode-input").canonicalFile
                val resolvedFile = inputFile.canonicalFile
                require(resolvedFile.parentFile == allowedDirectory && resolvedFile.isFile) {
                    "Arquivo de roteiro temporário inválido."
                }
                resolvedFile.readText(Charsets.UTF_8)
            } else {
                inputData.getString(KEY_PAYLOAD)
            }
        } catch (e: Exception) {
            inputFile?.delete()
            return@withContext Result.failure(workDataOf("error" to (e.message ?: "Não foi possível ler o roteiro.")))
        } ?: run {
            inputFile?.delete()
            return@withContext Result.failure()
        }
        val payload = try { JSONObject(raw) } catch (_: Exception) {
            inputFile?.delete()
            return@withContext Result.failure(workDataOf("error" to "O arquivo do roteiro não contém JSON válido."))
        }
        val scenes = payload.optJSONArray("scenes") ?: JSONArray()
        if (scenes.length() == 0) {
            inputFile?.delete()
            return@withContext Result.failure(workDataOf("error" to "O episódio não contém cenas."))
        }
        val title = payload.optString("title", "historia-para-video").ifBlank { "historia-para-video" }
        val seconds = payload.optInt("secondsPerScene", 8).coerceIn(2, 30)
        val timings = EpisodeTimeline.build(scenes, seconds)
        val episodeDurationMs = EpisodeTimeline.totalDuration(timings)
        val quality = payload.optInt("height", 480)
        val height = if (quality >= 720) 720 else 480
        val width = if (height == 720) 1280 else 854
        val captions = payload.optBoolean("captions", true)
        val chars = payload.optJSONArray("characters") ?: JSONArray()
        val firstCharacter = if (chars.length() > 0) chars.optJSONObject(0) else null
        val characterName = firstCharacter?.optString("name", "H")?.take(1) ?: "H"
        val colorString = firstCharacter?.optString("color", "#9b8cff") ?: "#9b8cff"
        val characterColor = try { Color.parseColor(colorString) } catch (_: Exception) { Color.rgb(155,140,255) }

        // Keep validated phase outputs in filesDir so WorkManager can reuse them after process death.
        val workDir = File(applicationContext.filesDir, "episode-work/$id").apply { mkdirs() }
        val videoFile = File(workDir, "video-h264.mp4")
        val audioFile = File(workDir, "audio-aac.m4a")
        val outFile = File(workDir, "episode-final.mp4")
        val checkpointFile = File(workDir, "checkpoint.json")
        try {
            AudioPipeline(applicationContext).validateMemoryBudget(episodeDurationMs)
            setForeground(createForegroundInfo("Preparando vídeo H.264"))
            if (!containsTrack(videoFile, "video/")) {
                videoFile.delete()
                renderVideo(scenes, timings, chars, videoFile, width, height, captions, characterName, characterColor)
                if (!containsTrack(videoFile, "video/")) throw IllegalStateException("A etapa de vídeo não produziu uma faixa válida")
                writeCheckpoint(checkpointFile, "video-complete")
            } else setProgress(workDataOf("percent" to 72, "message" to "Vídeo H.264 recuperado do checkpoint"))

            setProgress(workDataOf("percent" to 72, "message" to "Gerando diálogos e narração com voz local"))
            if (!containsTrack(audioFile, "audio/")) {
                audioFile.delete()
                val videoStartUs = firstTrackSampleTimeUs(videoFile, "video/")
                AudioPipeline(applicationContext).render(payload, episodeDurationMs, audioFile, videoStartUs)
                if (!containsTrack(audioFile, "audio/")) throw IllegalStateException("A etapa de áudio não produziu uma faixa válida")
                writeCheckpoint(checkpointFile, "audio-complete")
            } else setProgress(workDataOf("percent" to 88, "message" to "Áudio AAC recuperado do checkpoint"))

            setProgress(workDataOf("percent" to 90, "message" to "Unindo faixas H.264 e AAC"))
            if (!hasAudioAndVideo(outFile)) {
                outFile.delete()
                AudioPipeline(applicationContext).muxAudioVideo(videoFile, audioFile, outFile)
            }
            validateMp4(outFile)
            writeCheckpoint(checkpointFile, "mux-complete")
            setProgress(workDataOf("percent" to 96, "message" to "Salvando na galeria"))
            val uri = publishToGallery(outFile, title)
            workDir.deleteRecursively()
            inputFile?.delete()
            setProgress(workDataOf("percent" to 100, "message" to "Concluído"))
            Result.success(workDataOf("uri" to uri.toString()))
        } catch (e: Exception) {
            // This request is terminal (Result.failure), so remove its private work files.
            // A process death without this catch is handled by WorkManager and can reuse checkpoints.
            inputFile?.delete()
            workDir.deleteRecursively()
            Result.failure(workDataOf("error" to (e.message ?: e.javaClass.simpleName)))
        }
    }

    private fun renderVideo(
        scenes: JSONArray, timings: List<EpisodeTimeline.SceneTiming>, characters: JSONArray, file: File, width: Int, height: Int,
        captions: Boolean, character: String, characterColor: Int
    ) {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, if (height == 720) 3_500_000 else 1_800_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 24)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
        }
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var inputSurface: android.view.Surface? = null
        var trackIndex = -1
        var outputEos = false
        var frameIndex = 0L
        val frameCounts = timings.map { ((it.durationMs * 24L + 999L) / 1000L).toInt().coerceAtLeast(1) }
        val totalFrames = frameCounts.sum().coerceAtLeast(1)
        try {
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = encoder.createInputSurface()
            inputSurface = surface
            encoder.start()
            muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val info = MediaCodec.BufferInfo()
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = width * .038f; typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.BOLD) }
            val small = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(183,243,240); textSize = width * .022f; typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.BOLD) }
            val body = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = width * .027f; typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL) }
            val shape = Paint(Paint.ANTI_ALIAS_FLAG)
            val palettes = arrayOf(
                intArrayOf(Color.rgb(22,38,65), Color.rgb(72,58,101), Color.rgb(19,42,64)),
                intArrayOf(Color.rgb(25,57,57), Color.rgb(46,88,94), Color.rgb(17,39,52)),
                intArrayOf(Color.rgb(66,38,49), Color.rgb(103,60,75), Color.rgb(35,29,55)),
                intArrayOf(Color.rgb(45,45,75), Color.rgb(77,74,115), Color.rgb(20,34,60))
            )
            val backgrounds: Array<android.graphics.Shader> = Array(palettes.size) { index ->
                android.graphics.LinearGradient(
                    0f, 0f, width.toFloat(), height.toFloat(), palettes[index], null,
                    android.graphics.Shader.TileMode.CLAMP
                )
            }
            val startNs = System.nanoTime()

            for (sceneIndex in 0 until scenes.length()) {
                val scene = scenes.optJSONObject(sceneIndex) ?: JSONObject()
                val text = scene.optString("text", "Cena ${sceneIndex + 1}")
                val sceneFrameCount = frameCounts.getOrElse(sceneIndex) { 1 }
                for (localFrame in 0 until sceneFrameCount) {
                    if (isStopped) throw InterruptedException("Renderização cancelada")
                    val sceneTimeMs = localFrame * 1000L / 24L
                    val caption = activeCaption(scene, sceneTimeMs)
                    val speakerName = activeSpeaker(scene, sceneTimeMs)
                    val frameCharacters = if (speakerName.isNullOrBlank()) characters else JSONArray().apply {
                        for (characterIndex in 0 until characters.length()) {
                            val candidate = characters.optJSONObject(characterIndex) ?: continue
                            if (candidate.optString("name").equals(speakerName, ignoreCase = true)) put(candidate)
                        }
                    }
                    val hasOrderedSegments = (scene.optJSONArray("segments")?.length() ?: 0) > 0
                    val hasLegacySpeech = (scene.optJSONArray("dialogues")?.length() ?: 0) > 0 || scene.optString("narration", "").isNotBlank()
                    val fallbackCaption = if (hasOrderedSegments || hasLegacySpeech) "" else text
                    val canvas: Canvas = surface.lockHardwareCanvas()
                    try {
                        drawFrame(canvas, width, height, sceneIndex, scenes.length(), localFrame, ((frameIndex + 1).toFloat() / totalFrames.toFloat()).coerceIn(0f, 1f), text, caption ?: fallbackCaption, backgrounds, frameCharacters, character, characterColor, captions, paint, small, body, shape)
                    } finally {
                        surface.unlockCanvasAndPost(canvas)
                    }
                    frameIndex++
                    drainEncoder(encoder, muxer, info, false) { index -> if (!muxerStarted) { trackIndex = muxer!!.addTrack(index); muxer!!.start(); muxerStarted = true } }
                    val pct = ((frameIndex * 94) / totalFrames).toInt().coerceIn(1, 94)
                    if (frameIndex % 24L == 0L) {
                        setProgressAsync(workDataOf("percent" to pct, "message" to "Cena ${sceneIndex + 1}/${scenes.length()}"))
                    }
                    // Real-time pacing avoids unbounded codec input queue pressure on mid-range devices.
                    val targetNs = startNs + frameIndex * 1_000_000_000L / 24L
                    val waitNs = targetNs - System.nanoTime()
                    if (waitNs > 0) Thread.sleep(waitNs / 1_000_000L, (waitNs % 1_000_000L).toInt())
                }
            }
            encoder.signalEndOfInputStream()
            while (!outputEos) {
                outputEos = drainEncoder(encoder, muxer, info, true) { index ->
                    if (!muxerStarted) { trackIndex = muxer!!.addTrack(index); muxer!!.start(); muxerStarted = true }
                }
            }
            if (!muxerStarted || trackIndex < 0 || file.length() < 1024) throw IllegalStateException("Arquivo MP4 não foi finalizado corretamente")
        } finally {
            try { encoder.stop() } catch (_: Exception) {}
            try { inputSurface?.release() } catch (_: Exception) {}
            try { encoder.release() } catch (_: Exception) {}
            try { if (muxerStarted) muxer?.stop() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
        }
    }

    private fun drainEncoder(
        encoder: MediaCodec, muxer: MediaMuxer?, info: MediaCodec.BufferInfo, end: Boolean,
        onFormat: (MediaFormat) -> Unit
    ): Boolean {
        var eos = false
        while (true) {
            val index = encoder.dequeueOutputBuffer(info, if (end) 10_000 else 0)
            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> return eos
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> onFormat(encoder.outputFormat)
                index >= 0 -> {
                    val buffer: ByteBuffer? = encoder.getOutputBuffer(index)
                    if (buffer != null && info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        buffer.position(info.offset); buffer.limit(info.offset + info.size)
                        muxer?.writeSampleData(0, buffer, info)
                    }
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) eos = true
                    encoder.releaseOutputBuffer(index, false)
                    if (eos) return true
                }
            }
        }
    }

    private fun activeCaption(scene: JSONObject, sceneTimeMs: Long): String? {
        val segments = scene.optJSONArray("segments")
        if (segments != null && segments.length() > 0) {
            var selectedText: String? = null
            var selectedStart = Long.MIN_VALUE
            for (i in 0 until segments.length()) {
                val segment = segments.optJSONObject(i) ?: continue
                val text = segment.optString("text", "").trim()
                if (text.isBlank()) continue
                val start = segment.optLong("startMs", 0L).coerceAtLeast(0L)
                val duration = segment.optLong("durationMs", EpisodeTimeline.estimateMs(text))
                    .coerceAtLeast(EpisodeTimeline.estimateMs(text))
                val end = if (Long.MAX_VALUE - start < duration) Long.MAX_VALUE else start + duration
                if (start <= sceneTimeMs && sceneTimeMs < end && start >= selectedStart) {
                    selectedText = text
                    selectedStart = start
                }
            }
            return selectedText
        }

        // Legacy project format: dialogue list followed by optional narration.
        val dialogues = scene.optJSONArray("dialogues") ?: JSONArray()
        var selected: JSONObject? = null
        var selectedStart = Long.MIN_VALUE
        var selectedEnd = Long.MIN_VALUE
        var lastDialogueEnd = 0L
        for (i in 0 until dialogues.length()) {
            val item = dialogues.optJSONObject(i) ?: continue
            val start = item.optLong("startMs", 0L).coerceAtLeast(0L)
            val duration = item.optLong("durationMs", EpisodeTimeline.estimateMs(item.optString("text")))
                .coerceAtLeast(EpisodeTimeline.estimateMs(item.optString("text")))
            val end = if (Long.MAX_VALUE - start < duration) Long.MAX_VALUE else start + duration
            lastDialogueEnd = maxOf(lastDialogueEnd, end)
            if (start <= sceneTimeMs && sceneTimeMs < end && start >= selectedStart) {
                selected = item
                selectedStart = start
                selectedEnd = end
            }
        }
        if (selected != null && sceneTimeMs < selectedEnd) {
            return selected.optString("text").takeIf { it.isNotBlank() }
        }
        val narration = scene.optString("narration", "").trim()
        if (narration.isNotBlank()) {
            val narrationStart = if (dialogues.length() > 0) lastDialogueEnd + 250L else 0L
            val narrationEnd = narrationStart + EpisodeTimeline.estimateMs(narration)
            if (sceneTimeMs in narrationStart until narrationEnd) return narration
        }
        if (dialogues.length() == 0 && narration.isBlank()) {
            val fallback = scene.optString("text", "").trim()
            if (fallback.isNotBlank() && sceneTimeMs < EpisodeTimeline.estimateMs(fallback)) return fallback
        }
        return null
    }

    private fun activeSpeaker(scene: JSONObject, sceneTimeMs: Long): String? {
        val segments = scene.optJSONArray("segments")
        if (segments != null && segments.length() > 0) {
            var selected: JSONObject? = null
            var selectedStart = Long.MIN_VALUE
            for (index in 0 until segments.length()) {
                val item = segments.optJSONObject(index) ?: continue
                if (item.optString("type") != "dialogue") continue
                val name = item.optString("character").trim()
                if (name.isBlank()) continue
                val start = item.optLong("startMs", 0L).coerceAtLeast(0L)
                val duration = item.optLong("durationMs", EpisodeTimeline.estimateMs(item.optString("text")))
                    .coerceAtLeast(EpisodeTimeline.estimateMs(item.optString("text")))
                val end = if (Long.MAX_VALUE - start < duration) Long.MAX_VALUE else start + duration
                if (start <= sceneTimeMs && sceneTimeMs < end && start >= selectedStart) {
                    selected = item
                    selectedStart = start
                }
            }
            return selected?.optString("character")?.takeIf { it.isNotBlank() }
        }
        val dialogues = scene.optJSONArray("dialogues") ?: return null
        var selected: JSONObject? = null
        var selectedStart = Long.MIN_VALUE
        for (index in 0 until dialogues.length()) {
            val item = dialogues.optJSONObject(index) ?: continue
            val name = item.optString("character").trim()
            if (name.isBlank()) continue
            val start = item.optLong("startMs", 0L).coerceAtLeast(0L)
            val duration = item.optLong("durationMs", EpisodeTimeline.estimateMs(item.optString("text")))
                .coerceAtLeast(EpisodeTimeline.estimateMs(item.optString("text")))
            val end = if (Long.MAX_VALUE - start < duration) Long.MAX_VALUE else start + duration
            if (start <= sceneTimeMs && sceneTimeMs < end && start >= selectedStart) {
                selected = item
                selectedStart = start
            }
        }
        return selected?.optString("character")?.takeIf { it.isNotBlank() }
    }

    /**
     * Cinematic 2D anime renderer for the offline Android engine.
     * This is procedural artwork (not a diffusion model): it adds layered
     * environments, lighting, expressive faces and character silhouettes
     * without downloading assets or requiring an API key.
     */
    private fun drawFrame(
        c: Canvas, w: Int, h: Int, sceneIndex: Int, total: Int, frame: Int, progressFraction: Float, text: String, captionText: String,
        backgrounds: Array<android.graphics.Shader>, characters: JSONArray, character: String, characterColor: Int, captions: Boolean,
        titlePaint: Paint, smallPaint: Paint, bodyPaint: Paint, p: Paint
    ) {
        val phase = frame / 24f
        c.save()
        c.translate((kotlin.math.sin(phase * .18f) * w * .008f).toFloat(), 0f)
        drawCinematicBackground(c, w, h, text, phase, sceneIndex, backgrounds, p)
        drawCinematicAtmosphere(c, w, h, phase, sceneIndex, p)

        val count = characters.length().coerceAtMost(3)
        if (count == 0) {
            drawAnimatedCharacter(c, p, character, characterColor, "", w * .24f, h * .78f, phase, w, h)
        } else {
            for (i in 0 until count) {
                val item = characters.optJSONObject(i) ?: JSONObject()
                val name = item.optString("name", "Personagem").take(1).ifBlank { "P" }
                val color = try { Color.parseColor(item.optString("color", "#9b8cff")) }
                    catch (_: Exception) { Color.rgb(155, 140, 255) }
                val description = item.optString("description", "")
                val x = w * (if (count == 1) .25f else .20f + i * .30f)
                val scale = if (count == 1) 1f else .78f
                drawAnimatedCharacter(c, p, name, color, description, x, h * .78f, phase + i * .75f, w, h, scale)
            }
        }
        c.restore()

        smallPaint.textAlign = Paint.Align.LEFT
        c.drawText("CENA " + (sceneIndex + 1) + " / " + total, w * .07f, h * .09f, smallPaint)
        titlePaint.textAlign = Paint.Align.LEFT
        drawWrapped(c, text, w * .07f, h * .16f, w * .86f, titlePaint, 2)
        if (captions && captionText.isNotBlank()) {
            p.shader = null
            p.style = Paint.Style.FILL
            p.color = Color.argb(218, 5, 10, 24)
            c.drawRoundRect(w * .055f, h * .82f, w * .945f, h * .955f, 18f, 18f, p)
            bodyPaint.textAlign = Paint.Align.LEFT
            drawWrapped(c, captionText, w * .10f, h * .865f, w * .80f, bodyPaint, 2)
        }
        p.shader = null
        p.style = Paint.Style.FILL
        p.color = Color.argb(190, 255, 255, 255)
        c.drawRect(0f, h - 5f, w * progressFraction, h.toFloat(), p)
    }

    private fun drawCinematicBackground(
        c: Canvas, w: Int, h: Int, sceneText: String, phase: Float, sceneIndex: Int,
        backgrounds: Array<android.graphics.Shader>, p: Paint
    ) {
        val description = sceneText.lowercase(java.util.Locale.ROOT)
        val beach = listOf("praia", "mar", "oceano", "areia", "litoral", "onda").any { description.contains(it) }
        val night = listOf("noite", "lua", "estrela", "escuro", "madrugada").any { description.contains(it) }
        val forest = listOf("floresta", "bosque", "árvore", "arvore", "selva", "grama").any { description.contains(it) }
        val city = listOf("cidade", "rua", "prédio", "predio", "avenida", "vila").any { description.contains(it) }
        val warm = listOf("sol", "amanhecer", "nascer do sol", "pôr do sol", "por do sol", "fogo").any { description.contains(it) }

        p.style = Paint.Style.FILL
        p.shader = if (night || forest || warm) backgrounds[if (night) 3 else if (forest) 1 else 2] else backgrounds[sceneIndex % backgrounds.size]
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)
        p.shader = null

        val horizon = h * if (beach) .57f else .68f
        if (night) {
            p.color = Color.argb(235, 244, 238, 211)
            c.drawCircle(w * .78f, h * .20f, h * .075f, p)
            p.color = Color.argb(45, 245, 242, 220)
            c.drawCircle(w * .78f, h * .20f, h * .13f, p)
            p.color = Color.argb(210, 255, 255, 255)
            for (i in 0 until 34) {
                val x = ((i * 173 + sceneIndex * 41) % w).toFloat()
                val y = ((i * 67 + 23) % (h * .53f).toInt().coerceAtLeast(1)).toFloat()
                val twinkle = .7f + .3f * kotlin.math.sin(phase * 2f + i)
                c.drawCircle(x, y, (1.2f + (i % 3) * .65f) * twinkle, p)
            }
        } else {
            p.color = if (warm) Color.rgb(255, 190, 123) else Color.rgb(255, 235, 184)
            c.drawCircle(w * .79f, h * .19f, h * .065f, p)
            p.color = Color.argb(38, 255, 225, 171)
            c.drawCircle(w * .79f, h * .19f, h * .15f, p)
            drawCloud(c, p, w * .20f, h * .27f, h * .045f)
            drawCloud(c, p, w * .55f, h * .34f, h * .035f)
            drawCloud(c, p, w * .91f, h * .29f, h * .05f)
        }

        if (beach) {
            p.color = Color.rgb(37, 153, 190)
            c.drawRect(0f, horizon, w.toFloat(), h.toFloat(), p)
            p.color = Color.rgb(238, 211, 158)
            c.drawRect(0f, h * .79f, w.toFloat(), h.toFloat(), p)
            p.color = Color.argb(120, 224, 251, 255)
            p.style = Paint.Style.STROKE
            p.strokeWidth = maxOf(1.5f, h * .004f)
            for (i in 0 until 9) {
                val y = horizon + h * (.035f + i * .025f)
                val drift = (kotlin.math.sin(phase * .7f + i) * w * .025f).toFloat()
                c.drawLine(w * .08f + drift, y, w * .52f + drift, y, p)
                c.drawLine(w * .62f - drift, y + h * .01f, w * .94f - drift, y + h * .01f, p)
            }
            p.style = Paint.Style.FILL
            p.color = Color.argb(80, 255, 255, 255)
            c.drawOval(w * .04f, h * .74f, w * .97f, h * .80f, p)
        } else if (forest) {
            p.color = Color.rgb(25, 65, 61)
            c.drawRect(0f, horizon, w.toFloat(), h.toFloat(), p)
            for (i in 0 until 11) {
                val x = (i * w / 10f)
                val top = h * (.35f + (i % 4) * .055f)
                p.color = if (i % 2 == 0) Color.rgb(22, 91, 76) else Color.rgb(31, 112, 82)
                c.drawCircle(x, top, h * (.12f + (i % 3) * .018f), p)
                p.color = Color.rgb(91, 68, 52)
                c.drawRect(x - w * .009f, top, x + w * .009f, h.toFloat(), p)
            }
        } else if (city) {
            p.color = Color.rgb(36, 49, 76)
            c.drawRect(0f, horizon, w.toFloat(), h.toFloat(), p)
            for (i in 0 until 9) {
                val x = i * w / 9f
                val buildingHeight = h * (.12f + (i * 7 % 5) * .035f)
                p.color = if (i % 2 == 0) Color.rgb(43, 57, 84) else Color.rgb(55, 61, 91)
                c.drawRect(x, horizon - buildingHeight, x + w * .105f, h.toFloat(), p)
                p.color = Color.argb(170, 255, 220, 139)
                for (row in 0 until 3) for (col in 0 until 2) {
                    c.drawRect(x + w * (.018f + col * .043f), horizon - buildingHeight + h * (.025f + row * .04f),
                        x + w * (.033f + col * .043f), horizon - buildingHeight + h * (.045f + row * .04f), p)
                }
            }
        } else {
            p.color = Color.argb(115, 28, 39, 68)
            val hill = android.graphics.Path().apply {
                moveTo(0f, horizon)
                cubicTo(w * .22f, h * .47f, w * .36f, h * .74f, w * .57f, h * .60f)
                cubicTo(w * .76f, h * .48f, w * .86f, h * .53f, w.toFloat(), h * .61f)
                lineTo(w.toFloat(), h.toFloat()); lineTo(0f, h.toFloat()); close()
            }
            c.drawPath(hill, p)
            p.color = Color.argb(45, 255, 255, 255)
            c.drawRect(0f, horizon, w.toFloat(), h.toFloat(), p)
        }
        p.color = Color.argb(34, 3, 8, 20)
        c.drawRect(0f, 0f, w.toFloat(), h * .035f, p)
    }

    /**
     * Adds depth cues that remain cheap on mid-range phones: layered light rays,
     * drifting dust/bokeh, horizon haze and a soft edge vignette. All positions
     * are deterministic per scene so frames do not flicker between redraws.
     */
    private fun drawCinematicAtmosphere(c: Canvas, w: Int, h: Int, phase: Float, sceneIndex: Int, p: Paint) {
        p.shader = null
        p.style = Paint.Style.FILL
        val lightX = w * (.78f + kotlin.math.sin(phase * .12f) * .025f).toFloat()
        val lightY = h * .17f
        for (i in 0 until 5) {
            val spread = w * (.10f + i * .045f)
            val drift = kotlin.math.sin(phase * .22f + i * .7f).toFloat() * w * .012f
            val ray = android.graphics.Path().apply {
                moveTo(lightX + drift, lightY)
                lineTo(lightX - spread + drift, h * (.72f + i * .025f))
                lineTo(lightX + spread * .28f + drift, h.toFloat())
                close()
            }
            p.color = Color.argb(7 + i * 2, 255, 236, 202)
            c.drawPath(ray, p)
        }

        // Floating particles and soft bokeh, distributed from a stable scene seed.
        for (i in 0 until 22) {
            val seedX = ((i * 97 + sceneIndex * 53) % 997) / 997f
            val seedY = ((i * 173 + sceneIndex * 29) % 991) / 991f
            val travel = (phase * (.012f + (i % 4) * .004f)).toFloat()
            val x = ((seedX + travel) % 1f) * w
            val y = h * (.12f + seedY * .72f) + kotlin.math.sin(phase * .55f + i).toFloat() * h * .008f
            val pulse = (.55f + .45f * kotlin.math.sin(phase * 1.4f + i * .8f)).toFloat().coerceIn(.1f, 1f)
            val radius = 1.4f + (i % 4) * 1.15f
            p.color = Color.argb((18f * pulse).toInt(), 255, 239, 207)
            c.drawCircle(x, y, radius * 2.4f, p)
            p.color = Color.argb((48f * pulse).toInt(), 255, 248, 226)
            c.drawCircle(x, y, radius * .55f, p)
        }

        // Gentle atmospheric haze near the horizon separates foreground and sky.
        p.color = Color.argb(22, 210, 225, 255)
        c.drawRect(0f, h * .54f, w.toFloat(), h * .72f, p)

        // Top/bottom cinematic shading; avoid per-frame bitmap or shader allocations.
        p.color = Color.argb(28, 4, 7, 18)
        c.drawRect(0f, 0f, w.toFloat(), h * .055f, p)
        c.drawRect(0f, h * .94f, w.toFloat(), h.toFloat(), p)
        p.color = Color.argb(13, 4, 7, 18)
        c.drawRect(0f, 0f, w * .035f, h.toFloat(), p)
        c.drawRect(w * .965f, 0f, w.toFloat(), h.toFloat(), p)
    }

    private fun drawCloud(c: Canvas, p: Paint, x: Float, y: Float, radius: Float) {
        p.style = Paint.Style.FILL
        p.color = Color.argb(205, 255, 255, 255)
        c.drawCircle(x, y, radius, p)
        c.drawCircle(x + radius * .9f, y - radius * .25f, radius * .78f, p)
        c.drawCircle(x + radius * 1.65f, y, radius * .65f, p)
        c.drawRoundRect(x - radius * .65f, y, x + radius * 2.2f, y + radius * .58f, radius, radius, p)
    }

    private fun drawAnimatedCharacter(
        c: Canvas, p: Paint, initial: String, color: Int, description: String,
        x: Float, baseY: Float, phase: Float, w: Int, h: Int, scale: Float = 1f
    ) {
        val unit = min(w, h) * .19f * scale
        val bob = kotlin.math.sin(phase * 2.1f) * unit * .025f
        val headX = x + kotlin.math.sin(phase * 1.05f) * unit * .035f
        val headY = baseY - unit * 1.62f + bob
        val hair = inferHairColor(description, color)
        val outfit = darkenColor(color, .58)
        val skin = Color.rgb(248, 218, 202)

        p.style = Paint.Style.FILL
        p.color = darkenColor(hair, .72)
        c.drawOval(headX - unit * .57f, headY - unit * .46f, headX + unit * .57f, headY + unit * .66f, p)
        p.color = skin
        c.drawRoundRect(headX - unit * .13f, headY + unit * .34f, headX + unit * .13f, headY + unit * .78f, unit * .08f, unit * .08f, p)

        val shoulders = android.graphics.Path().apply {
            moveTo(x - unit * .72f, baseY - unit * .12f + bob)
            quadTo(x - unit * .58f, baseY - unit * .72f + bob, x, baseY - unit * .62f + bob)
            quadTo(x + unit * .58f, baseY - unit * .72f + bob, x + unit * .72f, baseY - unit * .12f + bob)
            lineTo(x + unit * .58f, baseY + unit * .55f + bob)
            lineTo(x - unit * .58f, baseY + unit * .55f + bob)
            close()
        }
        p.color = outfit
        c.drawPath(shoulders, p)
        p.color = Color.argb(115, 255, 255, 255)
        c.drawLine(x - unit * .48f, baseY - unit * .10f + bob, x + unit * .48f, baseY - unit * .10f + bob, p)

        p.color = skin
        c.drawOval(headX - unit * .43f, headY - unit * .48f, headX + unit * .43f, headY + unit * .55f, p)
        c.drawCircle(headX - unit * .43f, headY + unit * .02f, unit * .10f, p)
        c.drawCircle(headX + unit * .43f, headY + unit * .02f, unit * .10f, p)

        for (side in -1..1 step 2) {
            val eyeX = headX + side * unit * .17f
            val eyeY = headY + unit * .10f
            p.color = Color.WHITE
            c.drawOval(eyeX - unit * .105f, eyeY - unit * .105f, eyeX + unit * .105f, eyeY + unit * .105f, p)
            p.color = darkenColor(hair, .55)
            c.drawOval(eyeX - unit * .052f, eyeY - unit * .075f, eyeX + unit * .052f, eyeY + unit * .075f, p)
            p.color = Color.rgb(28, 27, 43)
            c.drawCircle(eyeX, eyeY + unit * .015f, unit * .029f, p)
            p.color = Color.WHITE
            c.drawCircle(eyeX - unit * .018f, eyeY - unit * .028f, unit * .018f, p)
            p.style = Paint.Style.STROKE
            p.strokeWidth = unit * .018f
            p.color = darkenColor(hair, .65)
            c.drawArc(eyeX - unit * .12f, eyeY - unit * .12f, eyeX + unit * .12f, eyeY + unit * .11f, 185f, 170f, false, p)
            p.style = Paint.Style.FILL
        }

        p.color = Color.argb(55, 224, 91, 116)
        c.drawOval(headX - unit * .34f, headY + unit * .23f, headX - unit * .22f, headY + unit * .29f, p)
        c.drawOval(headX + unit * .22f, headY + unit * .23f, headX + unit * .34f, headY + unit * .29f, p)
        p.style = Paint.Style.STROKE
        p.strokeWidth = unit * .018f
        p.color = Color.rgb(143, 75, 89)
        c.drawArc(headX - unit * .055f, headY + unit * .23f, headX + unit * .055f, headY + unit * .31f, 5f, 170f, false, p)
        p.style = Paint.Style.FILL

        p.color = hair
        val fringe = android.graphics.Path().apply {
            moveTo(headX - unit * .45f, headY - unit * .18f)
            quadTo(headX - unit * .40f, headY - unit * .68f, headX + unit * .08f, headY - unit * .54f)
            quadTo(headX + unit * .48f, headY - unit * .48f, headX + unit * .43f, headY - unit * .08f)
            quadTo(headX + unit * .27f, headY - unit * .30f, headX + unit * .10f, headY - unit * .10f)
            quadTo(headX + unit * .02f, headY - unit * .34f, headX - unit * .12f, headY - unit * .08f)
            quadTo(headX - unit * .22f, headY - unit * .28f, headX - unit * .36f, headY + unit * .02f)
            close()
        }
        c.drawPath(fringe, p)
        p.color = darkenColor(hair, .78)
        p.strokeWidth = unit * .035f
        p.style = Paint.Style.STROKE
        c.drawLine(headX - unit * .40f, headY - unit * .03f, headX - unit * .50f, headY + unit * .52f + bob, p)
        c.drawLine(headX + unit * .38f, headY - unit * .02f, headX + unit * .50f, headY + unit * .48f + bob, p)
        p.style = Paint.Style.FILL
        p.color = Color.argb(75, 255, 255, 255)
        c.drawCircle(x - unit * .35f, baseY + unit * .32f + bob, unit * .025f, p)
    }

    private fun inferHairColor(description: String, fallback: Int): Int {
        val value = description.lowercase(java.util.Locale.ROOT)
        return when {
            value.contains("rosa") || value.contains("pink") -> Color.rgb(232, 117, 160)
            value.contains("azul") || value.contains("blue") -> Color.rgb(83, 153, 218)
            value.contains("loiro") || value.contains("loira") || value.contains("dourado") -> Color.rgb(235, 190, 94)
            value.contains("branco") || value.contains("branca") || value.contains("prateado") -> Color.rgb(224, 225, 237)
            value.contains("ruivo") || value.contains("ruiva") -> Color.rgb(194, 91, 62)
            value.contains("preto") || value.contains("preta") || value.contains("escuro") -> Color.rgb(48, 48, 67)
            else -> fallback
        }
    }

    private fun darkenColor(color: Int, factor: Double): Int {
        return Color.rgb(
            (Color.red(color) * factor).toInt().coerceIn(0, 255),
            (Color.green(color) * factor).toInt().coerceIn(0, 255),
            (Color.blue(color) * factor).toInt().coerceIn(0, 255)
        )
    }

    private fun drawWrapped(c: Canvas, text: String, x: Float, y: Float, maxWidth: Float, paint: Paint, maxLines: Int) {
        val words = text.split(Regex("\\s+")); var line = ""; var lineNo = 0
        for (word in words) {
            val test = if (line.isEmpty()) word else "$line $word"
            if (paint.measureText(test) > maxWidth && line.isNotEmpty()) {
                c.drawText(line,x,y+lineNo*paint.textSize*1.2f,paint); line=word; lineNo++
                if (lineNo >= maxLines-1) break
            } else line=test
        }
        if (lineNo < maxLines) c.drawText(line + if (words.size > 12 && lineNo == maxLines-1) "…" else "",x,y+lineNo*paint.textSize*1.2f,paint)
    }


    private fun writeCheckpoint(file: File, stage: String) {
        val temp = File(file.parentFile, file.name + ".tmp")
        temp.writeText(JSONObject().put("workId", id.toString()).put("stage", stage)
            .put("updatedAt", System.currentTimeMillis()).toString())
        if (!temp.renameTo(file)) { file.delete(); temp.renameTo(file) }
    }

    private fun firstTrackSampleTimeUs(file: File, prefix: String): Long {
        if (!file.exists()) return 0L
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            for (index in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(index)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith(prefix)) {
                    extractor.selectTrack(index)
                    return extractor.sampleTime.coerceAtLeast(0L)
                }
            }
            0L
        } catch (_: Exception) {
            0L
        } finally {
            extractor.release()
        }
    }

    private fun containsTrack(file: File, prefix: String): Boolean {
        if (!file.exists() || file.length() < 512L) return false
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            val matchingTrack = (0 until extractor.trackCount).firstOrNull { index ->
                (extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME) ?: "").startsWith(prefix)
            } ?: return false
            extractor.selectTrack(matchingTrack)
            val sample = ByteBuffer.allocate(4 * 1024 * 1024)
            extractor.readSampleData(sample, 0) > 0
        } catch (_: Exception) {
            false
        } finally {
            extractor.release()
        }
    }

    private fun hasAudioAndVideo(file: File): Boolean = containsTrack(file, "video/") && containsTrack(file, "audio/")

    private fun validateMp4(file: File) {
        if (!file.exists() || file.length() < 2048L) throw IllegalStateException("MP4 vazio ou pequeno demais")
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            var videoTrack = -1
            var audioTrack = -1
            var videoDurationUs = -1L
            var audioDurationUs = -1L
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                when (format.getString(MediaFormat.KEY_MIME)) {
                    MediaFormat.MIMETYPE_VIDEO_AVC -> {
                        videoTrack = i
                        if (format.containsKey(MediaFormat.KEY_DURATION)) videoDurationUs = format.getLong(MediaFormat.KEY_DURATION)
                    }
                    "audio/mp4a-latm" -> {
                        audioTrack = i
                        if (format.containsKey(MediaFormat.KEY_DURATION)) audioDurationUs = format.getLong(MediaFormat.KEY_DURATION)
                    }
                }
            }
            if (videoTrack < 0) throw IllegalStateException("MP4 sem faixa H.264 (video/avc)")
            if (audioTrack < 0) throw IllegalStateException("MP4 sem faixa AAC-LC (audio/mp4a-latm)")

            // Confirm each declared track contains at least one readable encoded sample.
            for (track in intArrayOf(videoTrack, audioTrack)) {
                extractor.selectTrack(track)
                val sample = ByteBuffer.allocate(4 * 1024 * 1024)
                if (extractor.readSampleData(sample, 0) <= 0) {
                    throw IllegalStateException("Uma das faixas do MP4 não contém amostras reproduzíveis")
                }
                extractor.unselectTrack(track)
                extractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            }

            // AAC encoders may add a small priming/padding interval. A large mismatch
            // indicates a broken timeline or a truncated audio/video stage.
            if (videoDurationUs > 0L && audioDurationUs > 0L) {
                val differenceMs = kotlin.math.abs(videoDurationUs - audioDurationUs) / 1000L
                if (differenceMs > 1000L) {
                    throw IllegalStateException("Duração de áudio e vídeo diverge em ${differenceMs} ms")
                }
            }
        } finally {
            extractor.release()
        }
    }

    private fun publishToGallery(file: File, title: String): Uri {
        val resolver = applicationContext.contentResolver
        val safeTitle = title.replace(Regex("[^\\p{L}\\p{N}_-]"), "-").trim('-').take(60)
            .ifBlank { "historia-para-video" }
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "$safeTitle.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= 29) {
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/HistoriaParaVideoTotal")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Não foi possível criar arquivo na galeria")
        try {
            resolver.openOutputStream(uri, "w")?.use { output ->
                FileInputStream(file).use { input -> input.copyTo(output) }
                output.flush()
            } ?: throw IllegalStateException("Não foi possível gravar o vídeo")
            if (Build.VERSION.SDK_INT >= 29) {
                val published = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                if (resolver.update(uri, published, null, null) <= 0) {
                    throw IllegalStateException("Não foi possível publicar o vídeo na galeria")
                }
            }
            return uri
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
    }

    private fun createForegroundInfo(message: String): ForegroundInfo {
        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(NotificationChannel(CHANNEL,"Renderização de vídeo",NotificationManager.IMPORTANCE_LOW))
        val notification: Notification = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(applicationContext, CHANNEL).setContentTitle("História para Vídeo Total").setContentText(message)
                .setSmallIcon(android.R.drawable.presence_video_online).setOngoing(true).build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(applicationContext).setContentTitle("História para Vídeo Total").setContentText(message)
                .setSmallIcon(android.R.drawable.presence_video_online).setOngoing(true).build()
        }
        return if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else ForegroundInfo(NOTIFICATION_ID, notification)
    }
}
