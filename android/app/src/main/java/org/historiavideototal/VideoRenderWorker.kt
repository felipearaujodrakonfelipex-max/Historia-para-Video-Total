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

    private fun drawFrame(
        c: Canvas, w: Int, h: Int, sceneIndex: Int, total: Int, frame: Int, progressFraction: Float, text: String, captionText: String,
        backgrounds: Array<android.graphics.Shader>, characters: JSONArray, character: String, characterColor: Int, captions: Boolean,
        titlePaint: Paint, smallPaint: Paint, bodyPaint: Paint, p: Paint
    ) {
        val phase = frame / 24f
        // The hardware Canvas requires a complete frame; the expanded background
        // also covers the edges while the camera drifts horizontally.
        c.save()
        c.translate((kotlin.math.sin(phase * .18f) * w * .012f).toFloat(), 0f)
        p.alpha = 255
        p.shader = backgrounds[sceneIndex % backgrounds.size]
        c.drawRect(-w * .02f, 0f, w * 1.02f, h.toFloat(), p)
        p.shader = null
        p.color = Color.argb(60, 180, 145, 255)
        c.drawCircle(w*.78f,h*.28f,min(w,h)*(.19f + .012f*kotlin.math.sin(phase*2)),p)
        val count = characters.length().coerceAtMost(3)
        if (count == 0) {
            drawAnimatedCharacter(c, p, character, characterColor, w*.24f, h*.56f, phase, w, h)
        } else {
            for (i in 0 until count) {
                val item = characters.optJSONObject(i) ?: JSONObject()
                val name = item.optString("name", "P").take(1).ifBlank { "P" }
                val color = try { Color.parseColor(item.optString("color", "#9b8cff")) } catch (_: Exception) { Color.rgb(155,140,255) }
                val x = w * (if (count == 1) .24f else .19f + i * .19f)
                drawAnimatedCharacter(c, p, name, color, x, h*.56f, phase + i*.8f, w, h)
            }
        }
        c.restore()
        c.drawText("CENA ${sceneIndex+1} / $total",w*.42f,h*.28f,smallPaint)
        drawWrapped(c, text, w*.42f,h*.40f,w*.51f,titlePaint,3)
        if (captions) {
            p.color = Color.argb(205,4,8,18)
            c.drawRoundRect(w*.07f,h*.79f,w*.93f,h*.94f,14f,14f,p)
            drawWrapped(c,captionText,w*.11f,h*.835f,w*.78f,bodyPaint,2)
        }
        p.color = Color.argb(170,255,255,255)
        c.drawRect(0f,h-5f,w*progressFraction,h.toFloat(),p)
    }

    private fun drawAnimatedCharacter(c: Canvas, p: Paint, initial: String, color: Int, x: Float, baseY: Float, phase: Float, w: Int, h: Int) {
        val unit = min(w, h) * .105f
        val bob = kotlin.math.sin(phase * 2.2f) * unit * .10f
        val headX = x + kotlin.math.sin(phase * 1.1f) * unit * .12f
        val headY = baseY - unit * 1.05f + bob
        p.style = Paint.Style.STROKE; p.strokeWidth = unit * .17f; p.strokeCap = Paint.Cap.ROUND; p.color = color
        c.drawLine(x, baseY - unit*.42f, x - unit*.48f, baseY + unit*.45f + bob, p)
        c.drawLine(x, baseY - unit*.42f, x + unit*.48f, baseY + unit*.45f + bob, p)
        c.drawLine(x, baseY + unit*.35f, x - unit*.30f, baseY + unit*1.08f + bob, p)
        c.drawLine(x, baseY + unit*.35f, x + unit*.30f, baseY + unit*1.08f + bob, p)
        p.style = Paint.Style.FILL; p.color = color
        c.drawRoundRect(x-unit*.40f,baseY-unit*.55f+bob,x+unit*.40f,baseY+unit*.48f+bob,unit*.22f,unit*.22f,p)
        p.color = Color.rgb(241,218,198); c.drawCircle(headX,headY,unit*.48f,p)
        p.color = Color.rgb(35,27,39); c.drawCircle(headX-unit*.16f,headY-unit*.04f,unit*.045f,p); c.drawCircle(headX+unit*.16f,headY-unit*.04f,unit*.045f,p)
        p.style = Paint.Style.STROKE; p.strokeWidth = unit*.035f; p.color = Color.rgb(110,55,65)
        c.drawArc(headX-unit*.12f,headY+unit*.06f,headX+unit*.12f,headY+unit*.22f,0f,180f,false,p)
        p.style = Paint.Style.FILL; p.color = Color.WHITE; p.textAlign = Paint.Align.CENTER; p.textSize = unit*.34f
        c.drawText(initial,headX,headY-unit*.62f,p); p.textAlign = Paint.Align.LEFT
        p.style = Paint.Style.FILL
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
