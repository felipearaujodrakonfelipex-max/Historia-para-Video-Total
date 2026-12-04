package org.historiavideototal

import android.annotation.SuppressLint
import android.app.Activity
import android.os.Bundle
import android.content.Intent
import android.net.Uri
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.speech.tts.TextToSpeech
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import androidx.work.OneTimeWorkRequestBuilder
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
        web.settings.allowFileAccess = true
        web.settings.allowContentAccess = true
        web.webChromeClient = WebChromeClient()
        web.webViewClient = WebViewClient()
        web.addJavascriptInterface(NativeVideoBridge(this), "AndroidVideo")
        setContentView(web)
        web.loadUrl("file:///android_asset/www/index.html")
    }

    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else super.onBackPressed()
    }
}

class NativeVideoBridge(private val activity: Activity) {
    @JavascriptInterface
    fun startEpisode(payload: String): String {
        return try {
            val input = workDataOf(VideoRenderWorker.KEY_PAYLOAD to payload)
            val request = OneTimeWorkRequestBuilder<VideoRenderWorker>()
                .setInputData(input)
                .addTag(VideoRenderWorker.TAG)
                .build()
            WorkManager.getInstance(activity).enqueue(request)
            JSONObject().put("ok", true).put("workId", request.id.toString()).toString()
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.message ?: "Falha ao iniciar").toString()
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
                    engine?.voices?.filter { it.locale.language == "pt" }?.sortedWith(compareByDescending<android.speech.tts.Voice> { it.locale.country == "BR" }.thenBy { it.name })?.forEach { voice ->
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
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse(uriText), "video/mp4")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(intent)
        } catch (_: Exception) { }
    }

    @JavascriptInterface
    fun getStatus(workId: String): String {
        return try {
            val info = WorkManager.getInstance(activity).getWorkInfoById(UUID.fromString(workId)).get()
            if (info == null) JSONObject().put("state", "NOT_FOUND").toString()
            else JSONObject()
                .put("state", info.state.name)
                .put("percent", info.progress.getInt("percent", 0))
                .put("message", info.progress.getString("message") ?: "")
                .put("uri", info.outputData.getString("uri") ?: "")
                .put("error", info.outputData.getString("error") ?: "")
                .toString()
        } catch (e: Exception) {
            JSONObject().put("state", "ERROR").put("error", e.message ?: "Erro ao consultar").toString()
        }
    }
}
