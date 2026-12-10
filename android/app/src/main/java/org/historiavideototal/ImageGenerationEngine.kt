package org.historiavideototal

import android.graphics.Bitmap
import java.io.File

/** Ponte JNI para o stable-diffusion.cpp. O contexto nativo mantém o modelo carregado entre cenas. */
internal object ImageGenerationEngine {
    @Volatile private var progressListener: ((String, Int, Int, String, Long, Float) -> Unit)? = null

    @JvmStatic
    fun onNativeProgress(stage: String?, completed: Int, total: Int, detail: String?,
        bytesProcessed: Long, elapsedSeconds: Float) {
        val extra = if (bytesProcessed > 0L) " · " + (bytesProcessed / (1024.0 * 1024.0)).toInt() + " MB lidos" else ""
        val timed = if (elapsedSeconds > 0f) " · " + elapsedSeconds.toInt() + "s" else ""
        val message = (detail ?: "") + extra + timed
        try { progressListener?.invoke(stage ?: "processing", completed, total, message.ifBlank { detail ?: "" }, bytesProcessed, elapsedSeconds) } catch (_: Exception) { }
    }
    init {
        System.loadLibrary("hvt_image_engine")
    }

    @JvmStatic
    private external fun nativeGenerate(
        modelPath: String,
        prompt: String,
        width: Int,
        height: Int,
        steps: Int,
        seed: Long
    ): ByteArray

    @JvmStatic
    private external fun nativeRelease()

    @Synchronized
    fun generateBitmap(modelFile: File, prompt: String, seed: Long, width: Int = 512, height: Int = 512,
        onProgress: ((String, Int, Int, String, Long, Float) -> Unit)? = null): Bitmap {
        require(modelFile.isFile && modelFile.length() > 1_000_000L) {
            "O arquivo do modelo visual não está instalado corretamente."
        }
        progressListener = onProgress
        val rgb = try { nativeGenerate(modelFile.absolutePath, prompt, width, height, 12, seed) }
            finally { progressListener = null }
        val expected = width * height * 3
        check(rgb.size == expected) { "O motor retornou uma imagem incompleta." }
        val argb = IntArray(width * height)
        var source = 0
        for (index in argb.indices) {
            val red = rgb[source++].toInt() and 0xff
            val green = rgb[source++].toInt() and 0xff
            val blue = rgb[source++].toInt() and 0xff
            argb[index] = (0xff shl 24) or (red shl 16) or (green shl 8) or blue
        }
        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
            setPixels(argb, 0, width, 0, 0, width, height)
        }
    }

    @Synchronized
    fun release() {
        nativeRelease()
    }
}
