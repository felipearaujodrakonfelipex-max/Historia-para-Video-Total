package org.historiavideototal

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.os.Bundle
import android.os.Build
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.speech.tts.TextToSpeech
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import androidx.work.Constraints
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.ExistingWorkPolicy
import androidx.work.WorkManager
import androidx.work.workDataOf
import org.json.JSONObject
import java.util.UUID

class MainActivity : Activity() {
    private lateinit var web: WebView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.allowFileAccess = true // Required for the bundled android_asset entry point.
        web.settings.allowFileAccessFromFileURLs = false
        web.settings.allowUniversalAccessFromFileURLs = false
        web.settings.allowContentAccess = false
        web.webChromeClient = WebChromeClient()
        web.webViewClient = object : WebViewClient() {
            @Suppress("DEPRECATION")
            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                // Keep the JavaScript bridge confined to the bundled application pages.
                return url?.startsWith(LOCAL_ASSET_BASE) != true
            }
        }
        web.addJavascriptInterface(NativeVideoBridge(this), "AndroidVideo")
        setContentView(web)
        web.loadUrl(LOCAL_ASSET_BASE + "index.html")
    }

    override fun onDestroy() {
        if (::web.isInitialized) {
            web.removeJavascriptInterface("AndroidVideo")
            web.stopLoading()
            web.loadUrl("about:blank")
            web.destroy()
        }
        super.onDestroy()
    }

    override fun onBackPressed() {
        if (::web.isInitialized && web.canGoBack()) web.goBack() else super.onBackPressed()
    }

    companion object {
        private const val LOCAL_ASSET_BASE = "file:///android_asset/www/"
    }
}

class NativeVideoBridge(private val activity: Activity) {
    companion object {
        private const val MAX_PAYLOAD_BYTES = 24 * 1024 * 1024
        private const val INPUT_DIRECTORY = "episode-input"
        private const val REQUEST_STORAGE_PERMISSION = 4201
    }

    @JavascriptInterface
    fun startEpisode(payload: String): String {
        var inputFile: File? = null
        if (Build.VERSION.SDK_INT <= 28 &&
            activity.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            activity.runOnUiThread {
                activity.requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), REQUEST_STORAGE_PERMISSION)
            }
            return JSONObject()
                .put("ok", false)
                .put("error", "Autorize o armazenamento e toque em Renderizar novamente.")
                .toString()
        }
        return try {
            val bytes = payload.toByteArray(Charsets.UTF_8)
            require(bytes.isNotEmpty() && bytes.size <= MAX_PAYLOAD_BYTES) {
                "O roteiro excede o limite seguro de 24 MB."
            }
            val parsed = JSONObject(payload)
            require((parsed.optJSONArray("scenes")?.length() ?: 0) > 0) {
                "O episódio não contém cenas para renderizar."
            }

            val directory = File(activity.applicationContext.filesDir, INPUT_DIRECTORY)
            if (!directory.exists() && !directory.mkdirs()) {
                throw IllegalStateException("Não foi possível preparar o armazenamento temporário do episódio.")
            }
            val id = UUID.randomUUID().toString()
            val target = File(directory, "$id.json")
            val temporary = File(directory, "$id.json.tmp")
            try {
                FileOutputStream(temporary).use { stream ->
                    stream.write(bytes)
                    stream.fd.sync()
                }
                if (!temporary.renameTo(target)) {
                    throw IllegalStateException("Não foi possível salvar o roteiro temporário.")
                }
                inputFile = target
            } finally {
                if (temporary.exists()) temporary.delete()
            }

            // WorkManager Data is deliberately kept small: only a private file path is passed.
            val input = workDataOf(VideoRenderWorker.KEY_PAYLOAD_FILE to target.absolutePath)
            val request = OneTimeWorkRequestBuilder<VideoRenderWorker>()
                .setInputData(input)
                .addTag(VideoRenderWorker.TAG)
                .build()
            WorkManager.getInstance(activity.applicationContext).enqueue(request)
            JSONObject().put("ok", true).put("workId", request.id.toString()).toString()
        } catch (e: Exception) {
            inputFile?.delete()
            JSONObject().put("ok", false).put("error", e.message ?: "Falha ao iniciar").toString()
        }
    }


    private fun modelDirectory(): File = File(activity.applicationContext.filesDir, "models")

    @JavascriptInterface
    fun startModelDownload(modelId: String): String {
        return try {
            val spec = ModelDownloadWorker.modelSpec(modelId)
                ?: throw IllegalArgumentException("Modelo não reconhecido.")
            val target = File(modelDirectory(), spec.fileName)
            if (target.isFile && target.length() > 0L) {
                return JSONObject().put("ok", false).put("error", "Este arquivo já está instalado.").toString()
            }
            // Downloads of multi-GB models must use unmetered Wi-Fi only.
            // WorkManager pauses the request when the device leaves an unmetered network.
            val wifiOnly = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.UNMETERED)
                .build()
            val request = OneTimeWorkRequestBuilder<ModelDownloadWorker>()
                .setConstraints(wifiOnly)
                .setInputData(workDataOf(ModelDownloadWorker.KEY_MODEL_ID to modelId))
                .addTag(ModelDownloadWorker.TAG)
                .build()
            WorkManager.getInstance(activity.applicationContext).enqueueUniqueWork(
                ModelDownloadWorker.uniqueName(modelId), ExistingWorkPolicy.KEEP, request
            )
            JSONObject().put("ok", true).put("workId", request.id.toString()).toString()
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.message ?: "Não foi possível iniciar a instalação.").toString()
        }
    }

    @JavascriptInterface
    fun getModelStatus(modelId: String): String {
        return try {
            if (ModelDownloadWorker.modelSpec(modelId) == null) return JSONObject().put("state", "NOT_FOUND").toString()
            val infos = WorkManager.getInstance(activity.applicationContext)
                .getWorkInfosForUniqueWork(ModelDownloadWorker.uniqueName(modelId)).get(3, TimeUnit.SECONDS)
            val info = infos.firstOrNull()
            if (info == null) JSONObject().put("state", "NOT_FOUND").toString()
            else JSONObject().put("state", info.state.name)
                .put("percent", info.progress.getInt("percent", if (info.state.isFinished) 100 else 0))
                .put("message", info.progress.getString("message") ?: "")
                .put("error", info.outputData.getString("error") ?: "")
                .toString()
        } catch (e: Exception) {
            JSONObject().put("state", "ERROR").put("error", e.message ?: "Falha ao consultar download").toString()
        }
    }

    @JavascriptInterface
    fun getInstalledModels(): String {
        val result = JSONObject()
        for (id in ModelDownloadWorker.allModelIds()) {
            val spec = ModelDownloadWorker.modelSpec(id) ?: continue
            val file = File(modelDirectory(), spec.fileName)
            result.put(id, file.isFile && file.length() > 0L)
        }
        return result.toString()
    }

    @JavascriptInterface
    fun deleteModel(modelId: String): String {
        return try {
            val spec = ModelDownloadWorker.modelSpec(modelId)
                ?: throw IllegalArgumentException("Modelo não reconhecido.")
            WorkManager.getInstance(activity.applicationContext)
                .cancelUniqueWork(ModelDownloadWorker.uniqueName(modelId))
            val file = File(modelDirectory(), spec.fileName)
            val partial = File(modelDirectory(), spec.fileName + ".part")
            val deleted = (!file.exists() || file.delete()) && (!partial.exists() || partial.delete())
            if (!deleted) throw IllegalStateException("Não foi possível remover o arquivo.")
            JSONObject().put("ok", true).toString()
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.message ?: "Falha ao remover arquivo").toString()
        }
    }

    @JavascriptInterface
    fun getVoices(): String {
        val latch = CountDownLatch(1)
        var engine: TextToSpeech? = null
        var result = "[]"
        engine = TextToSpeech(activity) { status ->
            if (status == TextToSpeech.SUCCESS) {
                try {
                    val list = org.json.JSONArray()
                    engine?.voices
                        ?.filter { it.locale.language == "pt" && !it.isNetworkConnectionRequired }
                        ?.sortedWith(compareByDescending<android.speech.tts.Voice> { it.locale.country == "BR" }.thenBy { it.name })
                        ?.forEach { voice ->
                            list.put(JSONObject().put("name", voice.name).put("locale", voice.locale.toLanguageTag()).put("quality", voice.quality))
                        }
                    result = list.toString()
                } catch (_: Exception) { }
            }
            latch.countDown()
        }
        latch.await(8, TimeUnit.SECONDS)
        try { engine?.shutdown() } catch (_: Exception) { }
        return result
    }

    @JavascriptInterface
    fun openVideo(uriText: String) {
        try {
            val uri = Uri.parse(uriText)
            if (uri.scheme != "content" || uri.authority != "media") return
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "video/mp4")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(intent)
        } catch (_: Exception) { }
    }

    @JavascriptInterface
    fun getStatus(workId: String): String {
        return try {
            val info = WorkManager.getInstance(activity.applicationContext)
                .getWorkInfoById(UUID.fromString(workId))
                .get(3, TimeUnit.SECONDS)
            if (info == null) JSONObject().put("state", "NOT_FOUND").toString()
            else JSONObject()
                .put("state", info.state.name)
                .put("percent", info.progress.getInt("percent", 0))
                .put("message", info.progress.getString("message") ?: "")
                .put("uri", info.outputData.getString("uri") ?: "")
                .put("error", info.outputData.getString("error") ?: "")
                .toString()
        } catch (_: java.util.concurrent.TimeoutException) {
            // A slow first WorkManager database query is not a render failure.
            JSONObject().put("state", "RUNNING").put("message", "Aguardando atualização do progresso").toString()
        } catch (e: Exception) {
            JSONObject().put("state", "ERROR").put("error", e.message ?: "Não foi possível consultar o progresso").toString()
        }
    }
}
