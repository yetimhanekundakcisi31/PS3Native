package net.rpcs3.nebula3

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.MutableContextWrapper
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.WebViewAssetLoader
import net.rpcs3.FirmwareRepository
import net.rpcs3.Game
import net.rpcs3.GameFlag
import net.rpcs3.GameProgressType
import net.rpcs3.GameRepository
import net.rpcs3.RPCS3
import net.rpcs3.RPCS3Activity
import net.rpcs3.gameTitleId
import net.rpcs3.utils.FolderGames
import net.rpcs3.utils.GameDetailsReader
import org.json.JSONObject

/**
 * Nebula3 arayüzü (WebView) ile RPCS3 çekirdeğini birbirine bağlar.
 *
 * Nebula3'ün web tarafı zaten `window.PS3Native.launch(json)` köprüsünü bekliyor
 * (bkz. nebula3-web/src/lib/core.ts). Burada o nesneyi yerel olarak sağlıyoruz:
 * launch() çağrısı gelince oyunu çekirdeğin kütüphanesinde bulup RPCS3Activity ile başlatırız.
 */
object Nebula3State {
    /** true: Nebula3 arayüzü, false: PS3Native (çekirdek) arayüzü gösterilir. */
    val showNebula = mutableStateOf(true)
}

object Nebula3Web {
    private const val HOST = "appassets.androidplatform.net"
    private const val START_URL = "https://$HOST/assets/nebula3.html"
    private const val BRIDGE_NAME = "__nebula3Bridge"

    // Köprü nesnesini sayfaya `window.PS3Native` olarak sarar (core.ts bunu arıyor).
    private const val SHIM = """
        (function () {
          var b = window.$BRIDGE_NAME;
          if (!b || (window.PS3Native && window.PS3Native.__native)) return;
          window.PS3Native = {
            __native: true,
            name: 'RPCS3 (PS3Native)',
            launch: function (p) { b.launch(typeof p === 'string' ? p : JSON.stringify(p)); },
            openCore: function () { b.openCore(); },
            ready: function () { return b.isReady(); }
          };
        })();
    """

    private var view: WebView? = null

    @SuppressLint("SetJavaScriptEnabled")
    fun obtain(context: Context): WebView {
        view?.let { existing ->
            (existing.context as? MutableContextWrapper)?.baseContext = context
            return existing
        }

        val appContext = context.applicationContext
        val wrapper = MutableContextWrapper(context)
        val wv = WebView(wrapper)

        val loader = WebViewAssetLoader.Builder()
            .setDomain(HOST)
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(appContext))
            .build()

        wv.setBackgroundColor(AndroidColor.parseColor("#05070d"))
        with(wv.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true // IndexedDB (kütüphane veritabanı) için gerekli
            allowFileAccess = false
            allowContentAccess = false
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }

        wv.addJavascriptInterface(Bridge(appContext), BRIDGE_NAME)

        wv.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                v: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? = loader.shouldInterceptRequest(request.url)

            override fun shouldOverrideUrlLoading(v: WebView, request: WebResourceRequest): Boolean {
                val uri = request.url
                if (uri.host == HOST) return false
                // Dış bağlantılar tarayıcıda açılır; uygulama içindeki sayfa değişmez.
                if (uri.scheme == "http" || uri.scheme == "https") {
                    runCatching {
                        v.context.startActivity(
                            Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                }
                return true
            }

            override fun onPageStarted(v: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                v.evaluateJavascript(SHIM, null)
            }

            override fun onPageFinished(v: WebView, url: String?) {
                v.evaluateJavascript(SHIM, null)
            }
        }

        view = wv
        wv.loadUrl(START_URL)
        return wv
    }

    fun release() {
        view?.let { wv ->
            (wv.parent as? ViewGroup)?.removeView(wv)
            wv.destroy()
        }
        view = null
    }

    private class Bridge(private val appContext: Context) {
        private val main = Handler(Looper.getMainLooper())

        @JavascriptInterface
        fun launch(payload: String) {
            Nebula3Launcher.launch(appContext, main, payload)
        }

        @JavascriptInterface
        fun openCore() {
            main.post { Nebula3State.showNebula.value = false }
        }

        @JavascriptInterface
        fun isReady(): Boolean = RPCS3.initialized.value
    }
}

private object Nebula3Launcher {
    private fun toast(ctx: Context, main: Handler, text: String) {
        main.post { Toast.makeText(ctx, text, Toast.LENGTH_LONG).show() }
    }

    private fun openCore(main: Handler) {
        main.post { Nebula3State.showNebula.value = false }
    }

    /** Nebula3'ün gönderdiği oyunu çekirdek kütüphanesinde bulur (titleId, sonra ad). */
    private fun resolve(titleId: String, title: String): Game? {
        val games = GameRepository.list().toList().filter { it.info.path != "$" }

        if (titleId.isNotBlank()) {
            games.firstOrNull { gameTitleId(it.info.path).equals(titleId, ignoreCase = true) }
                ?.let { return it }
            games.firstOrNull {
                GameDetailsReader.read(it.info.path).titleId.equals(titleId, ignoreCase = true)
            }?.let { return it }
        }

        if (title.isNotBlank()) {
            games.firstOrNull { (it.info.name.value ?: "").equals(title, ignoreCase = true) }
                ?.let { return it }
        }

        return null
    }

    fun launch(ctx: Context, main: Handler, payload: String) {
        val game = runCatching { JSONObject(payload).optJSONObject("game") }.getOrNull()
        val titleId = game?.optString("titleId").orEmpty()
        val title = game?.optString("title").orEmpty()

        if (!RPCS3.initialized.value) {
            toast(ctx, main, "Çekirdek hazırlanıyor, birkaç saniye sonra tekrar dene.")
            return
        }

        if (FirmwareRepository.version.value == null) {
            toast(ctx, main, "PS3 yazılımı (firmware) kurulu değil. Çekirdek ekranından kur.")
            openCore(main)
            return
        }

        if (FirmwareRepository.progressChannel.value != null) {
            toast(ctx, main, "Firmware kuruluyor, bitince tekrar dene.")
            return
        }

        val entry = resolve(titleId, title)
        if (entry == null) {
            toast(
                ctx, main,
                "Bu oyun çekirdek kütüphanesinde yok. Çekirdek ekranından oyunu ekle (ISO / PKG / klasör)."
            )
            openCore(main)
            return
        }

        if (entry.findProgress(arrayOf(GameProgressType.Install, GameProgressType.Remove)) != null) {
            toast(ctx, main, "Oyunun kurulumu sürüyor.")
            return
        }

        if (entry.findProgress(GameProgressType.Compile) != null) {
            toast(ctx, main, "Shader'lar derleniyor, bitince tekrar dene.")
            return
        }

        if (entry.hasFlag(GameFlag.Locked)) {
            toast(ctx, main, "Bu oyun için lisans (RAP) gerekli. Çekirdek ekranından ekle.")
            openCore(main)
            return
        }

        main.post {
            GameRepository.onBoot(entry)
            val intent = Intent(ctx, RPCS3Activity::class.java)
                .putExtra("path", entry.info.path)
                .putExtra("bootPath", FolderGames.bootPath(entry.info.path))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
        }
    }
}

@Composable
fun Nebula3Screen() {
    val context = LocalContext.current
    var pendingChooser by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }

    val chooserLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uris = WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
        pendingChooser?.onReceiveValue(uris)
        pendingChooser = null
    }

    // WebView geçmişi varsa geri git; yoksa uygulamadan çık.
    BackHandler {
        val wv = Nebula3Web.obtain(context)
        if (wv.canGoBack()) wv.goBack() else (context as? Activity)?.finish()
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF05070D))
            .safeDrawingPadding()
    ) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                Nebula3Web.obtain(ctx).also { wv -> (wv.parent as? ViewGroup)?.removeView(wv) }
            },
            update = { wv ->
                wv.webChromeClient = object : WebChromeClient() {
                    override fun onShowFileChooser(
                        webView: WebView,
                        filePathCallback: ValueCallback<Array<Uri>>,
                        fileChooserParams: WebChromeClient.FileChooserParams
                    ): Boolean {
                        pendingChooser?.onReceiveValue(null)
                        pendingChooser = filePathCallback
                        return try {
                            chooserLauncher.launch(fileChooserParams.createIntent())
                            true
                        } catch (_: Exception) {
                            pendingChooser = null
                            filePathCallback.onReceiveValue(null)
                            false
                        }
                    }
                }
            }
        )

        SmallFloatingActionButton(
            onClick = { Nebula3State.showNebula.value = false },
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(12.dp)
                .alpha(0.85f)
        ) {
            Icon(Icons.Filled.Settings, contentDescription = "PS3 çekirdeği (firmware, oyunlar, ayarlar)")
        }
    }
}
