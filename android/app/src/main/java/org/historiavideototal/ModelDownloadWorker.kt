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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Downloads model files to app-private storage. Model weights are never copied into RAM as a whole. */
class ModelDownloadWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    data class ModelSpec(val id: String, val fileName: String, val url: String, val label: String)

    companion object {
        const val KEY_MODEL_ID = "model_id"
        const val TAG = "hvt-model-download"
        private const val CHANNEL = "hvt_models"
        private const val NOTIFICATION_ID = 2301
        private const val MIN_RESERVE_BYTES = 180L * 1024L * 1024L

        private val specs = listOf(
            ModelSpec("anime_cetus_v2", "Cetus-Mix-v2-fp16.safetensors",
                "https://huggingface.co/swl-models/Cetus-Mix-v2/resolve/main/Cetus-Mix-v2-fp16.safetensors", "CetusMix V2 FP16"),
            ModelSpec("realistic_majicmix_v5", "majicmixRealistic_v5.safetensors",
                "https://huggingface.co/hanafuusen2001/MajicMix/resolve/main/majicmixRealistic_v5.safetensors", "MajicMIX Realistic V5"),
            ModelSpec("dreamcore_dreamlike_v1", "dreamlike-diffusion-1.0.safetensors",
                "https://huggingface.co/dreamlike-art/dreamlike-diffusion-1.0/resolve/main/dreamlike-diffusion-1.0.safetensors", "Dreamlike Diffusion 1.0"),
            ModelSpec("audio_kokoro_g5", "kokoro_fp16_Google_Tensor_G5.litertlm",
                "https://huggingface.co/litert-community/Kokoro-82M/resolve/main/kokoro_fp16_Google_Tensor_G5.litertlm", "Kokoro-82M Tensor G5")
        )

        fun modelSpec(id: String): ModelSpec? = specs.firstOrNull { it.id == id }
        fun allModelIds(): List<String> = specs.map { it.id }
        fun uniqueName(id: String) = "hvt-model-$id"
    }

    override suspend fun doWork() = withContext(Dispatchers.IO) {
        val id = inputData.getString(KEY_MODEL_ID)
            ?: return@withContext Result.failure(workDataOf("error" to "Modelo não informado."))
        val spec = modelSpec(id)
            ?: return@withContext Result.failure(workDataOf("error" to "Modelo não reconhecido."))
        val directory = File(applicationContext.filesDir, "models")
        if (!directory.exists() && !directory.mkdirs()) {
            return@withContext Result.failure(workDataOf("error" to "Não foi possível criar a pasta privada de modelos."))
        }
        val target = File(directory, spec.fileName)
        val partial = File(directory, spec.fileName + ".part")
        if (target.isFile && target.length() > 0L) {
            return@withContext Result.success(workDataOf("message" to "Arquivo já instalado."))
        }

        var connection: HttpURLConnection? = null
        try {
            setForeground(createForegroundInfo("Conectando para baixar " + spec.label))
            val existing = if (partial.isFile) partial.length() else 0L
            connection = (URL(spec.url).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 30000
                readTimeout = 60000
                requestMethod = "GET"
                setRequestProperty("User-Agent", "Historia-para-Video-Total/2.0")
                if (existing > 0L) setRequestProperty("Range", "bytes=" + existing + "-")
            }
            val code = connection.responseCode
            require(code == HttpURLConnection.HTTP_OK || code == HttpURLConnection.HTTP_PARTIAL) {
                "O servidor recusou o download (HTTP " + code + ")."
            }
            val finalHost = connection.url.host.lowercase()
            require(finalHost == "huggingface.co" || finalHost.endsWith(".huggingface.co") ||
                finalHost == "xethub.hf.co" || finalHost.endsWith(".xethub.hf.co")) {
                "O redirecionamento do download levou a um domínio não permitido."
            }
            val append = existing > 0L && code == HttpURLConnection.HTTP_PARTIAL
            if (existing > 0L && !append) partial.delete()
            val startBytes = if (append) existing else 0L
            val responseLength = connection.contentLengthLong
            val totalBytes = if (responseLength > 0L) startBytes + responseLength else -1L
            val available = StatFs(applicationContext.filesDir.absolutePath).availableBytes
            val required = if (totalBytes > 0L) totalBytes - startBytes + MIN_RESERVE_BYTES else 700L * 1024L * 1024L
            require(available >= required) {
                "Espaço insuficiente. Libere espaço no aparelho antes de instalar este arquivo."
            }
            setProgress(workDataOf("percent" to if (totalBytes > 0L) ((startBytes * 100L) / totalBytes).toInt() else 0,
                "message" to ("Baixando " + spec.label)))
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
                        downloaded += count
                        if (downloaded - lastProgress >= 1024L * 1024L) {
                            lastProgress = downloaded
                            val percent = if (totalBytes > 0L) ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 99) else 0
                            setProgress(workDataOf("percent" to percent,
                                "message" to ("Baixando " + spec.label + " · " + formatBytes(downloaded))))
                            setForeground(createForegroundInfo("Baixando " + spec.label + " · " + percent + "%"))
                        }
                    }
                    output.fd.sync()
                }
            }
            if (totalBytes > 0L && partial.length() != totalBytes) {
                throw IllegalStateException("Download incompleto: tamanho recebido diferente do esperado. Tente novamente.")
            }
            require(partial.length() > 1024L * 1024L) { "O arquivo baixado está vazio ou incompleto." }
            if (target.exists() && !target.delete()) throw IllegalStateException("Não foi possível substituir o arquivo antigo.")
            if (!partial.renameTo(target)) throw IllegalStateException("Não foi possível finalizar a instalação do arquivo.")
            setProgress(workDataOf("percent" to 100, "message" to ("Instalado: " + spec.label)))
            Result.success(workDataOf("fileName" to spec.fileName, "bytes" to target.length()))
        } catch (e: InterruptedException) {
            Result.failure(workDataOf("error" to (e.message ?: "Download interrompido.")))
        } catch (e: Exception) {
            Result.failure(workDataOf("error" to (e.message ?: "Falha ao baixar o modelo.")))
        } finally {
            connection?.disconnect()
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
