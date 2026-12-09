package org.historiavideototal

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.StatFs
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import android.util.Log

/** Baixa os arquivos de cada modelo em sequência, com retomada e armazenamento privado. */
class ModelDownloadWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    data class ModelFileSpec(val fileName: String, val url: String, val minimumBytes: Long = 1024L, val sha256: String? = null)
    data class ModelSpec(val id: String, val label: String, val files: List<ModelFileSpec>)

    companion object {
        const val KEY_MODEL_ID = "model_id"
        const val TAG = "hvt-model-download"
        const val AUDIO_MODEL_ID = "audio_piper_miro_high"
        private const val CHANNEL = "hvt_models"
        private const val NOTIFICATION_ID = 2301
        private const val MIN_RESERVE_BYTES = 180L * 1024L * 1024L

        private val specs = listOf(
            ModelSpec("anime_cetus_v2", "Anime · CetusMix V2 FP16", listOf(
                ModelFileSpec("Cetus-Mix-v2-fp16.safetensors", "https://huggingface.co/getdiffus/SDjdl-Cetus-Mix/resolve/main/sd_models/Cetus.Version2-fp16/SDKiM9lWXx-Cetus.Version2-fp16.safetensors", 3_500_000_000L)
            )),
            ModelSpec("realistic_majicmix_v5", "Realista · MajicMIX Realistic V5", listOf(
                ModelFileSpec("majicmixRealistic_v5.safetensors", "https://huggingface.co/hanafuusen2001/MajicMix/resolve/main/majicmixRealistic_v5.safetensors", 2_200_000_000L, "33c9f6dfcbd3b86e76ffdfc58253ee73f6c1b513238481dcd5d6a27b7ad3df0f")
            )),
            ModelSpec("dreamcore_dreamlike_v1", "Dreamcore · Dreamlike Diffusion 1.0", listOf(
                ModelFileSpec("dreamlike-diffusion-1.0.safetensors", "https://huggingface.co/dreamlike-art/dreamlike-diffusion-1.0/resolve/main/dreamlike-diffusion-1.0.safetensors", 2_000_000_000L, "c86a1a99b8c2a2891d9fac4990a8b90cee598d3e16c682fae76c0ab31212983d")
            )),
            ModelSpec(AUDIO_MODEL_ID, "Voz · Piper Miro High (pt-BR)", listOf(
                ModelFileSpec("pt_BR-miro-high.onnx", "https://huggingface.co/csukuangfj/vits-piper-pt_BR-miro-high/resolve/main/pt_BR-miro-high.onnx",
                    60L * 1024L * 1024L, "8e5d0cc2b9f7b90256aeab20205771a42811f23bcba6bd2c7270a65c681996fa"),
                ModelFileSpec("pt_BR-miro-high.onnx.json", "https://huggingface.co/csukuangfj/vits-piper-pt_BR-miro-high/resolve/main/pt_BR-miro-high.onnx.json", 1024L)
            ))
        )

        fun modelSpec(id: String): ModelSpec? = specs.firstOrNull { it.id == id }
        fun allModelIds(): List<String> = specs.map { it.id }
        fun uniqueName(id: String) = "hvt-model-" + id
        fun modelDirectory(context: Context) = File(context.applicationContext.filesDir, "models")
        fun modelFile(context: Context, id: String, fileName: String): File? {
            val spec = modelSpec(id) ?: return null
            if (spec.files.none { it.fileName == fileName }) return null
            return File(modelDirectory(context), fileName)
        }
        fun isInstalled(context: Context, id: String): Boolean {
            val spec = modelSpec(id) ?: return false
            val directory = modelDirectory(context)
            return spec.files.all { file ->
                val target = File(directory, file.fileName)
                target.isFile && target.length() >= file.minimumBytes
            }
        }
    }

    override suspend fun doWork() = withContext(Dispatchers.IO) {
        val id = inputData.getString(KEY_MODEL_ID)
            ?: return@withContext Result.failure(workDataOf("error" to "Modelo não informado."))
        val spec = modelSpec(id)
            ?: return@withContext Result.failure(workDataOf("error" to "Modelo não reconhecido."))
        val directory = modelDirectory(applicationContext)
        if (!directory.exists() && !directory.mkdirs()) {
            return@withContext Result.failure(workDataOf("error" to "Não foi possível criar a pasta privada de modelos."))
        }
        try {
            for ((index, fileSpec) in spec.files.withIndex()) {
                val target = File(directory, fileSpec.fileName)
                if (target.isFile && target.length() >= fileSpec.minimumBytes &&
                    (fileSpec.sha256 == null || sha256(target).equals(fileSpec.sha256, true))) continue
                downloadFile(spec, fileSpec, index, directory)
            }
            setProgress(workDataOf("percent" to 100, "message" to "Instalado: " + spec.label))
            Result.success(workDataOf("files" to spec.files.size))
        } catch (e: InterruptedException) {
            Result.failure(workDataOf("error" to (e.message ?: "Download interrompido.")))
        } catch (e: Exception) {
            Result.failure(workDataOf("error" to (e.message ?: "Falha ao baixar o modelo.")))
        }
    }

    private suspend fun downloadFile(spec: ModelSpec, fileSpec: ModelFileSpec, fileIndex: Int, directory: File) {
        val target = File(directory, fileSpec.fileName)
        val partial = File(directory, fileSpec.fileName + ".part")
        var retryWithoutResume = false

        while (true) {
            var connection: HttpURLConnection? = null
            try {
                setForegroundIfAllowed(createForegroundInfo("Conectando: " + spec.label))
                val existing = if (partial.isFile) partial.length() else 0L
                connection = (URL(fileSpec.url).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 30000
                    readTimeout = 60000
                    requestMethod = "GET"
                    setRequestProperty("User-Agent", "Historia-para-Video-Total/2.0")
                    // Evita que compressão HTTP altere a contagem dos bytes de um arquivo binário.
                    setRequestProperty("Accept-Encoding", "identity")
                    if (existing > 0L) setRequestProperty("Range", "bytes=" + existing + "-")
                }

                val code = connection.responseCode
                if (code == 416 && existing > 0L && !retryWithoutResume) {
                    partial.delete()
                    retryWithoutResume = true
                    continue
                }
                require(code == HttpURLConnection.HTTP_OK || code == HttpURLConnection.HTTP_PARTIAL) {
                    "O servidor recusou o download (HTTP " + code + ")."
                }

                val finalHost = connection.url.host.lowercase()
                require(finalHost == "huggingface.co" || finalHost.endsWith(".huggingface.co") ||
                    finalHost == "xethub.hf.co" || finalHost.endsWith(".xethub.hf.co") ||
                    finalHost == "hf.co" || finalHost.endsWith(".hf.co")) {
                    "O redirecionamento do download levou a um domínio não permitido."
                }

                var append = false
                var expectedTotalBytes: Long? = null
                var expectedResponseBytes: Long? = null

                if (code == HttpURLConnection.HTTP_PARTIAL) {
                    val contentRange = connection.getHeaderField("Content-Range")
                    val match = contentRange?.let {
                        Regex("^bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)$", RegexOption.IGNORE_CASE).matchEntire(it.trim())
                    }
                    val rangeStart = match?.groupValues?.get(1)?.toLongOrNull()
                    val rangeEnd = match?.groupValues?.get(2)?.toLongOrNull()
                    val rangeTotalText = match?.groupValues?.get(3)
                    val validRange = rangeStart != null && rangeEnd != null &&
                        rangeEnd >= rangeStart && rangeStart == existing

                    if (!validRange) {
                        if (!retryWithoutResume) {
                            partial.delete()
                            retryWithoutResume = true
                            continue
                        }
                        throw IllegalStateException("O servidor enviou uma faixa de download inválida.")
                    }

                    append = true
                    expectedResponseBytes = rangeEnd!! - rangeStart!! + 1L
                    expectedTotalBytes = rangeTotalText?.takeIf { it != "*" }?.toLongOrNull()
                    if (expectedTotalBytes != null) {
                        require(expectedTotalBytes!! > rangeEnd!!) {
                            "O servidor informou um intervalo de bytes inconsistente."
                        }
                    }
                }

                // HTTP 200 significa resposta completa: nunca anexar ao arquivo parcial antigo.
                if (code == HttpURLConnection.HTTP_OK) {
                    append = false
                    expectedTotalBytes = connection.contentLengthLong.takeIf { it > 0L }
                    expectedResponseBytes = expectedTotalBytes
                }

                val startBytes = if (append) existing else 0L
                val remainingMinimum = (fileSpec.minimumBytes - startBytes).coerceAtLeast(0L)
                val available = StatFs(applicationContext.filesDir.absolutePath).availableBytes
                val required = remainingMinimum + MIN_RESERVE_BYTES
                require(available >= required) {
                    "Espaço insuficiente para " + fileSpec.fileName + ". Libere espaço antes de continuar."
                }

                var responseBytes = 0L
                connection.inputStream.use { input ->
                    FileOutputStream(partial, append).use { output ->
                        val buffer = ByteArray(256 * 1024)
                        var downloaded = startBytes
                        var lastProgress = 0L
                        while (true) {
                            if (isStopped) throw InterruptedException("Download interrompido.")
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            responseBytes += count
                            downloaded += count
                            if (downloaded - lastProgress >= 1024L * 1024L) {
                                lastProgress = downloaded
                                val percent = expectedTotalBytes?.let {
                                    ((downloaded * 100L) / it).toInt().coerceIn(0, 99)
                                } ?: 0
                                val overall = ((fileIndex * 100 + percent) / spec.files.size).coerceIn(0, 99)
                                val message = "Baixando " + spec.label + " · arquivo " + (fileIndex + 1) + "/" + spec.files.size +
                                    " · " + formatBytes(downloaded)
                                setProgress(workDataOf("percent" to overall, "message" to message))
                                setForegroundIfAllowed(createForegroundInfo(message))
                            }
                        }
                        output.fd.sync()
                    }
                }

                // Para respostas 206, o Content-Range é a referência do intervalo;
                // Content-Length não é usado como tamanho final do arquivo.
                if (expectedResponseBytes != null && responseBytes != expectedResponseBytes) {
                    if (responseBytes <= 0L || partial.length() <= startBytes) {
                        throw IllegalStateException("O servidor não enviou novos bytes. Verifique a conexão Wi-Fi e tente novamente.")
                    }
                    // Preserve the verified prefix. The next request resumes from
                    // the actual file length instead of rejecting a short CDN range.
                    continue
                }
                if (expectedTotalBytes != null && partial.length() < expectedTotalBytes) {
                    // Some Hugging Face/Xet endpoints cap a 206 response to a
                    // smaller range. Fetch the next range until the whole file exists.
                    if (partial.length() <= startBytes) {
                        throw IllegalStateException("O servidor não avançou o download. Tente novamente.")
                    }
                    continue
                }
                if (expectedTotalBytes != null && partial.length() > expectedTotalBytes) {
                    partial.delete()
                    if (!retryWithoutResume) {
                        retryWithoutResume = true
                        continue
                    }
                    throw IllegalStateException("O tamanho recebido ultrapassou o tamanho total informado pelo servidor.")
                }
                require(partial.length() >= fileSpec.minimumBytes) {
                    "O arquivo recebido está vazio ou incompleto."
                }
                if (fileSpec.sha256 != null && !sha256(partial).equals(fileSpec.sha256, true)) {
                    partial.delete()
                    throw IllegalStateException("A verificação SHA-256 falhou para " + fileSpec.fileName + ". O arquivo foi rejeitado.")
                }
                if (target.exists() && !target.delete()) {
                    throw IllegalStateException("Não foi possível substituir o arquivo antigo.")
                }
                if (!partial.renameTo(target)) {
                    throw IllegalStateException("Não foi possível finalizar a instalação do arquivo.")
                }
                return
            } finally {
                connection?.disconnect()
            }
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }


    private var foregroundPromotionBlocked = false

    private suspend fun setForegroundIfAllowed(info: ForegroundInfo) {
        if (foregroundPromotionBlocked) return
        try {
            setForeground(info)
        } catch (e: Exception) {
            if (Build.VERSION.SDK_INT >= 31 &&
                e.javaClass.name == "android.app.ForegroundServiceStartNotAllowedException") {
                foregroundPromotionBlocked = true
                Log.w("HVT-Download", "Foreground promotion blocked by Android; continuing as regular WorkManager work", e)
            } else {
                throw e
            }
        }
    }

    private fun createForegroundInfo(message: String): ForegroundInfo {
        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "Instalação de modelos", NotificationManager.IMPORTANCE_LOW))
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(applicationContext, CHANNEL)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(applicationContext)
        }
        val notification = builder.setContentTitle("História para Vídeo Total")
            .setContentText(message)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    private fun formatBytes(bytes: Long): String {
        val gb = bytes / (1024.0 * 1024.0 * 1024.0)
        return if (gb >= 1.0) String.format(java.util.Locale.US, "%.2f GB", gb)
        else String.format(java.util.Locale.US, "%.0f MB", bytes / (1024.0 * 1024.0))
    }
}