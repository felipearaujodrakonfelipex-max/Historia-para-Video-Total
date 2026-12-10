package org.historiavideototal

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaExtractor
import android.graphics.Canvas
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.graphics.RectF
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
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.cancelAndJoin
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.atomic.AtomicLong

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
        const val KEY_MODEL_DOWNLOAD_WORK_ID = "model_download_work_id"
        const val TAG = "hvt-native-render"
        private const val CHANNEL = "hvt_render"
        private const val NOTIFICATION_ID = 2202
    }

    override suspend fun doWork() = withContext(Dispatchers.IO) {
        // Promote immediately, before parsing files or entering the native model loader.
        // Android 12+ can reject promotion if WorkManager starts after the app leaves
        // an allowed user-visible state; never continue a multi-minute render silently.
        try {
            setForeground(createForegroundInfo("Preparando a renderização do episódio"))
        } catch (e: Exception) {
            Log.e(TAG, "Android não permitiu iniciar o serviço de renderização em primeiro plano", e)
            return@withContext Result.failure(workDataOf(
                "error" to "O Android bloqueou o início do serviço de renderização. Abra o aplicativo, mantenha-o na tela e toque em Renderizar vídeo novamente. Detalhe: ${e.javaClass.simpleName}: ${e.message ?: "sem mensagem"}"
            ))
        }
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
            return@withContext Result.failure(
                workDataOf("error" to "O motor Android não recebeu o arquivo do roteiro. Volte ao editor e tente renderizar novamente.")
            )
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
        val timings = try {
            EpisodeTimeline.build(scenes, seconds)
        } catch (e: Exception) {
            inputFile?.delete()
            return@withContext Result.failure(
                workDataOf("error" to ("Não foi possível preparar a duração das cenas: " + (e.message ?: e.javaClass.simpleName)))
            )
        }
        val episodeDurationMs = try {
            EpisodeTimeline.totalDuration(timings)
        } catch (e: Exception) {
            inputFile?.delete()
            return@withContext Result.failure(
                workDataOf("error" to ("Não foi possível calcular a duração do episódio: " + (e.message ?: e.javaClass.simpleName)))
            )
        }
        val quality = payload.optInt("height", 480)
        val height = if (quality >= 720) 720 else 480
        val width = if (height == 720) 1280 else 854
        val captions = payload.optBoolean("captions", true)
        val visualModelId = payload.optString("visualModelId", "anime_cetus_v2")
        val chars = payload.optJSONArray("characters") ?: JSONArray()
        // Keep validated phase outputs in filesDir so WorkManager can reuse them after process death.
        val workDir = File(applicationContext.filesDir, "episode-work/$id").apply { mkdirs() }
        val videoFile = File(workDir, "video-h264.mp4")
        val audioFile = File(workDir, "audio-aac.m4a")
        val outFile = File(workDir, "episode-final.mp4")
        val checkpointFile = File(workDir, "checkpoint.json")
        var currentStage = "validando memória e arquivos do episódio"
        try {
            AudioPipeline(applicationContext).validateMemoryBudget(episodeDurationMs)
            currentStage = "preparando o modelo visual e gerando imagens das cenas"
            setProgress(workDataOf("percent" to 3, "stage" to currentStage, "message" to "Preparando o motor de imagens"))
            setForeground(createForegroundInfo("Gerando imagens reais das cenas com IA"))
            val sceneImages = prepareSceneImages(scenes, chars, visualModelId, workDir)
            currentStage = "renderizando vídeo H.264"
            if (!containsTrack(videoFile, "video/")) {
                videoFile.delete()
                renderVideo(scenes, timings, sceneImages, videoFile, width, height, captions)
                if (!containsTrack(videoFile, "video/")) throw IllegalStateException("A etapa de vídeo não produziu uma faixa válida")
                writeCheckpoint(checkpointFile, "video-complete")
            } else setProgress(workDataOf("percent" to 72, "message" to "Vídeo H.264 recuperado do checkpoint"))

            currentStage = "gerando voz local Piper e áudio AAC"
            setProgress(workDataOf("percent" to 72, "stage" to currentStage, "message" to "Gerando diálogos e narração com voz local"))
            if (!containsTrack(audioFile, "audio/")) {
                audioFile.delete()
                val videoStartUs = firstTrackSampleTimeUs(videoFile, "video/")
                AudioPipeline(applicationContext).render(payload, episodeDurationMs, audioFile, videoStartUs)
                if (!containsTrack(audioFile, "audio/")) throw IllegalStateException("A etapa de áudio não produziu uma faixa válida")
                writeCheckpoint(checkpointFile, "audio-complete")
            } else setProgress(workDataOf("percent" to 88, "message" to "Áudio AAC recuperado do checkpoint"))

            currentStage = "unindo vídeo H.264 e áudio AAC"
            setProgress(workDataOf("percent" to 90, "stage" to currentStage, "message" to "Unindo vídeo H.264 e áudio AAC"))
            if (!hasAudioAndVideo(outFile)) {
                outFile.delete()
                AudioPipeline(applicationContext).muxAudioVideo(videoFile, audioFile, outFile)
            }
            validateMp4(outFile)
            writeCheckpoint(checkpointFile, "mux-complete")
            currentStage = "salvando o MP4 na galeria"
            setProgress(workDataOf("percent" to 96, "stage" to currentStage, "message" to "Salvando na galeria"))
            val uri = publishToGallery(outFile, title)
            workDir.deleteRecursively()
            inputFile?.delete()
            setProgress(workDataOf("percent" to 100, "message" to "Concluído"))
            Result.success(workDataOf("uri" to uri.toString()))
        } catch (e: Exception) {
            // Keep diagnostic logs and completed scene images/checkpoints for investigation and recovery.
            Log.e(TAG, "Falha durante ${currentStage} (workId=${id})", e)
            setProgress(workDataOf(
                "percent" to 0,
                "stage" to currentStage,
                "message" to "Falha durante ${currentStage}"
            ))
            Result.failure(workDataOf(
                "error" to "Etapa: ${currentStage}. ${e.javaClass.simpleName}: ${e.message ?: "sem mensagem"}"
            ))
        }
    }

    private suspend fun prepareSceneImages(
        scenes: JSONArray,
        characters: JSONArray,
        modelId: String,
        workDir: File
    ): List<File> {
        val modelFileName = when (modelId) {
            "anime_cetus_v2" -> "Cetus-Mix-v2-fp16.safetensors"
            "realistic_majicmix_v5" -> "majicmixRealistic_v5.safetensors"
            "dreamcore_dreamlike_v1" -> "dreamlike-diffusion-1.0.safetensors"
            else -> throw IllegalArgumentException("Estilo visual não reconhecido.")
        }
        if (!ModelDownloadWorker.isInstalled(applicationContext, modelId)) {
            throw IllegalStateException("O modelo visual escolhido ainda não está instalado. Abra Modelos e instale o estilo selecionado.")
        }
        val modelFile = ModelDownloadWorker.modelFile(applicationContext, modelId, modelFileName)
            ?: throw IllegalStateException("O arquivo do modelo visual não foi encontrado.")
        val stylePrompt = when (modelId) {
            "anime_cetus_v2" -> "anime illustration, high quality Japanese animation, expressive character design, detailed anime background, cinematic composition"
            "realistic_majicmix_v5" -> "photorealistic cinematic photography, natural lighting, realistic materials, detailed environment, professional film still"
            else -> "dreamcore surreal fantasy, ethereal atmosphere, liminal dreamlike environment, poetic cinematic composition, intricate details"
        }
        val castPrompt = buildString {
            for (index in 0 until characters.length()) {
                val item = characters.optJSONObject(index) ?: continue
                val name = item.optString("name").trim()
                val description = item.optString("description").trim()
                if (name.isNotBlank() && description.isNotBlank()) append("$name: $description. ")
            }
        }.take(900)
        val output = ArrayList<File>(scenes.length())
        try {
            for (index in 0 until scenes.length()) {
                if (isStopped) throw InterruptedException("Geração de imagens cancelada")
                val target = File(workDir, "scene-image-%04d.png".format(index + 1))
                var cached = false
                if (target.isFile && target.length() > 8_000L) {
                    val existing = BitmapFactory.decodeFile(target.absolutePath)
                    if (existing != null && existing.width >= 256 && existing.height >= 256) {
                        existing.recycle()
                        cached = true
                    } else {
                        existing?.recycle()
                        target.delete()
                    }
                }
                if (!cached) {
                    val scene = scenes.optJSONObject(index) ?: JSONObject()
                    val description = scene.optString("text", scene.optString("description", "Cena ${index + 1}")).trim()
                    val prompt = "$stylePrompt. Scene: $description. Characters and appearance: $castPrompt. coherent visual storytelling, rich detailed environment, balanced framing, no text, no watermark"
                        .take(1800)
                    val sceneCount = scenes.length().coerceAtLeast(1)
                    val basePercent = 3 + (index * 24 / sceneCount)
                    val sceneSpan = maxOf(1, ((index + 1) * 24 / sceneCount) - (index * 24 / sceneCount))
                    setProgress(workDataOf(
                        "percent" to basePercent,
                        "stage" to "inicializando o modelo de imagens",
                        "indeterminate" to true,
                        "message" to "Preparando o carregamento do modelo IA · cena ${index + 1}/${scenes.length()}"
                    ))
                    val bitmap = coroutineScope {
                        val loadStartedAt = SystemClock.elapsedRealtime()
                        val lastNativeUpdate = AtomicLong(loadStartedAt)
                        val progressLock = Any()
                        val heartbeat = launch(Dispatchers.IO) {
                            while (isActive) {
                                delay(10_000)
                                synchronized(progressLock) {
                                    val now = SystemClock.elapsedRealtime()
                                    val elapsedSinceNative = now - lastNativeUpdate.get()
                                    if (elapsedSinceNative >= 10_000L) {
                                        val elapsedSeconds = ((now - loadStartedAt) / 1000L)
                                        // This is deliberately indeterminate: model creation has no byte counter.
                                        setProgressAsync(workDataOf(
                                            "percent" to basePercent,
                                            "stage" to "carregando os pesos do modelo visual",
                                            "indeterminate" to true,
                                            "message" to "Carregando o modelo IA · cena ${index + 1}/${scenes.length()} · ${elapsedSeconds}s · aguardando atividade do motor"
                                        ))
                                    }
                                }
                            }
                        }
                        try {
                            withContext(Dispatchers.IO) {
                                ImageGenerationEngine.generateBitmap(
                                    modelFile, prompt, 42000L + index.toLong(),
                                    onProgress = { stage, completed, total, detail, bytesProcessed, elapsedSeconds ->
                                        synchronized(progressLock) {
                                            lastNativeUpdate.set(SystemClock.elapsedRealtime())
                                            val stageName = stage.lowercase()
                                            val fraction = if (stageName == "loading") {
                                                if (modelFile.length() > 0L && bytesProcessed > 0L)
                                                    (bytesProcessed.toDouble() / modelFile.length().toDouble()).coerceIn(0.0, 1.0)
                                                else 0.0
                                            } else if (total > 0) {
                                                (completed.toDouble() / total.toDouble()).coerceIn(0.0, 1.0)
                                            } else 0.0
                                            val stageProgress = when (stageName) {
                                                "loading" -> 0.55 * fraction
                                                "conditioning" -> 0.60
                                                "sampling" -> 0.60 + 0.30 * fraction
                                                "vae_decode" -> 0.93
                                                "encoding" -> 0.98
                                                else -> 0.0
                                            }
                                            val percent = (basePercent + (sceneSpan * stageProgress).toInt())
                                                .coerceIn(basePercent, basePercent + sceneSpan)
                                            val indeterminate = stageName == "loading" && bytesProcessed <= 0L
                                            val stageLabel = when (stageName) {
                                                "loading" -> if (bytesProcessed > 0L) {
                                                    "Carregando pesos · ${bytesProcessed / (1024L * 1024L)}/${modelFile.length() / (1024L * 1024L)} MB · ${elapsedSeconds.toInt()}s"
                                                } else {
                                                    "Carregando pesos do modelo · ${detail.take(110)} · ${elapsedSeconds.toInt()}s"
                                                }
                                                "conditioning" -> "Preparando descrição da cena"
                                                "sampling" -> "Gerando imagem · etapa ${completed.coerceAtLeast(0)}/${total.coerceAtLeast(0)}"
                                                "vae_decode" -> "Finalizando imagem"
                                                "encoding" -> "Codificando imagem"
                                                else -> detail.ifBlank { "Processando imagem com IA" }
                                            }
                                            setProgressAsync(workDataOf(
                                                "percent" to percent,
                                                "stage" to stageLabel,
                                                "indeterminate" to indeterminate,
                                                "message" to "${stageLabel} · cena ${index + 1}/${scenes.length()}"
                                            ))
                                        }
                                    }
                                )
                            }
                        } finally {
                            heartbeat.cancelAndJoin()
                        }
                    }
                    val temp = File(workDir, target.name + ".tmp")
                    try {
                        FileOutputStream(temp).use { stream ->
                            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)) {
                                throw IllegalStateException("Não foi possível salvar a imagem gerada da cena ${index + 1}.")
                            }
                            stream.fd.sync()
                        }
                    } finally {
                        bitmap.recycle()
                    }
                    if (target.exists() && !target.delete()) throw IllegalStateException("Não foi possível substituir a imagem temporária.")
                    if (!temp.renameTo(target)) throw IllegalStateException("Não foi possível finalizar a imagem da cena ${index + 1}.")
                }
                output.add(target)
            }
            return output
        } finally {
            // Libera os pesos FP16 antes da codificação H.264 e da síntese de áudio.
            ImageGenerationEngine.release()
        }
    }

    private fun renderVideo(
        scenes: JSONArray, timings: List<EpisodeTimeline.SceneTiming>, sceneImages: List<File>, file: File, width: Int, height: Int,
        captions: Boolean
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
            val startNs = System.nanoTime()

            for (sceneIndex in 0 until scenes.length()) {
                val scene = scenes.optJSONObject(sceneIndex) ?: JSONObject()
                val text = scene.optString("text", "Cena ${sceneIndex + 1}")
                val sceneFrameCount = frameCounts.getOrElse(sceneIndex) { 1 }
                val sceneBitmap = BitmapFactory.decodeFile(sceneImages[sceneIndex].absolutePath)
                    ?: throw IllegalStateException("Não foi possível abrir a imagem gerada para a cena ${sceneIndex + 1}.")
                for (localFrame in 0 until sceneFrameCount) {
                    if (isStopped) throw InterruptedException("Renderização cancelada")
                    val sceneTimeMs = localFrame * 1000L / 24L
                    val caption = activeCaption(scene, sceneTimeMs)
                    val hasOrderedSegments = (scene.optJSONArray("segments")?.length() ?: 0) > 0
                    val hasLegacySpeech = (scene.optJSONArray("dialogues")?.length() ?: 0) > 0 || scene.optString("narration", "").isNotBlank()
                    val fallbackCaption = if (hasOrderedSegments || hasLegacySpeech) "" else text
                    val canvas: Canvas = surface.lockHardwareCanvas()
                    try {
                        drawFrame(canvas, width, height, sceneIndex, scenes.length(), ((frameIndex + 1).toFloat() / totalFrames.toFloat()).coerceIn(0f, 1f), text, caption ?: fallbackCaption, sceneBitmap, captions, paint, small, body, shape)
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
                sceneBitmap.recycle()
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
        c: Canvas, w: Int, h: Int, sceneIndex: Int, total: Int, progressFraction: Float, text: String, captionText: String,
        sceneImage: Bitmap, captions: Boolean, titlePaint: Paint, smallPaint: Paint, bodyPaint: Paint, p: Paint
    ) {
        // A imagem gerada pelo checkpoint é o cenário e contém os personagens da cena.
        // O recorte central preserva a proporção do vídeo sem desenhar bonecos artificiais.
        val imageRatio = sceneImage.width.toFloat() / sceneImage.height.toFloat()
        val targetRatio = w.toFloat() / h.toFloat()
        val sourceRect = if (imageRatio > targetRatio) {
            val cropWidth = (sceneImage.height * targetRatio).toInt().coerceAtLeast(1)
            val left = (sceneImage.width - cropWidth) / 2
            Rect(left, 0, left + cropWidth, sceneImage.height)
        } else {
            val cropHeight = (sceneImage.width / targetRatio).toInt().coerceAtLeast(1)
            val top = (sceneImage.height - cropHeight) / 2
            Rect(0, top, sceneImage.width, top + cropHeight)
        }
        p.style = Paint.Style.FILL
        p.shader = null
        p.alpha = 255
        p.isFilterBitmap = true
        c.drawBitmap(sceneImage, sourceRect, RectF(0f, 0f, w.toFloat(), h.toFloat()), p)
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
        return when {
            Build.VERSION.SDK_INT >= 35 -> ForegroundInfo(
                NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
            )
            Build.VERSION.SDK_INT >= 29 -> ForegroundInfo(
                NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
            else -> ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }
}
