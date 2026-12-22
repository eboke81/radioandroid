package com.eboke81.miradiofm

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import java.lang.ref.WeakReference

class MainActivity : ComponentActivity() {

    private lateinit var web: WebView
    private var webDead = false
    private var visible = false
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var controllerFuture: ListenableFuture<MediaController>? = null

    private val filePicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        var uris: Array<Uri>? = null
        val data = res.data
        if (res.resultCode == RESULT_OK && data != null) {
            val clip = data.clipData
            uris = if (clip != null) Array(clip.itemCount) { clip.getItemAt(it).uri }
            else data.data?.let { arrayOf(it) }
        }
        fileCallback?.onReceiveValue(uris)
        fileCallback = null
        // Apuntar las canciones para que el reproductor nativo pueda tocarlas con la app cerrada
        uris?.toList()?.let { list ->
            val c = applicationContext
            Thread {
                LocalFiles.register(c, list)
                RadioHub.toWeb("window.onNativeFilesRegistered&&window.onNativeFilesRegistered()")
            }.start()
        }
    }

    // Carpeta de música (Mis MP3): se elige una vez y Android la recuerda
    private val folderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree: Uri? ->
        if (tree == null) { RadioHub.toWeb("window.onNativeFolder&&window.onNativeFolder(-1)"); return@registerForActivityResult }
        val c = applicationContext
        RadioHub.toWeb("window.onNativeFolder&&window.onNativeFolder(null)")   // buscando…
        Thread {
            val n = LocalFiles.registerTree(c, tree)
            RadioHub.toWeb("window.onNativeFolder&&window.onNativeFolder($n)")
        }.start()
    }

    fun pickMusicFolder() {
        try { folderPicker.launch(null) } catch (e: Exception) {
            RadioHub.toWeb("window.onNativeFolder&&window.onNativeFolder(-1)")
        }
    }

    /** Crea la parte web. Se puede volver a llamar si Android la cierra por falta de memoria. */
    @SuppressLint("SetJavaScriptEnabled")
    private fun createWeb() {
        web = WebView(this)
        web.setBackgroundColor(0xFF070B14.toInt())
        setContentView(web)
        // Deja sitio a la barra de estado, la "muesca" de la cámara y la barra de navegación.
        // Algunas capas (MIUI/HyperOS de Xiaomi y POCO, por ejemplo) pintan la app por debajo.
        ViewCompat.setOnApplyWindowInsetsListener(web) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            WindowInsetsCompat.CONSUMED
        }

        with(web.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            setSupportMultipleWindows(false)     // los enlaces "target=_blank" pasan por shouldOverrideUrlLoading
            cacheMode = WebSettings.LOAD_DEFAULT
            userAgentString = "$userAgentString MiRadioFMApp/1.0"
        }
        web.addJavascriptInterface(RadioBridge(this), "AndroidRadio")

        web.webViewClient = object : WebViewClient() {
            // Sin esto, si Android cierra la parte web para liberar memoria se caería la app entera (y la radio)
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                if (view !== web) return true
                RadioHub.web = null
                webDead = true
                fileCallback = null
                (view.parent as? ViewGroup)?.removeView(view)
                view.destroy()
                if (visible) { createWeb(); web.loadUrl(START_URL) }     // si no, al volver a la app
                return true
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url
                if (u.host == HOST) return false
                openExternal(u.toString())
                return true
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView, callback: ValueCallback<Array<Uri>>, params: WebChromeClient.FileChooserParams
            ): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = callback
                val mimes = params.acceptTypes.filter { it.contains('/') }
                // OPEN_DOCUMENT (y no GET_CONTENT): el permiso de lectura dura y se puede guardar
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                    type = if (mimes.size == 1) mimes[0] else "*/*"
                    if (mimes.size > 1) putExtra(Intent.EXTRA_MIME_TYPES, mimes.toTypedArray())
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, params.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE)
                }
                return try {
                    filePicker.launch(intent); true
                } catch (e: Exception) {
                    fileCallback = null; false
                }
            }
        }
        RadioHub.web = WeakReference(web)
        webDead = false
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        createWeb()

        // Atrás: primero cierra ventanas de la web; si no hay, la app va al fondo (la radio sigue)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webDead) { moveTaskToBack(true); return }
                web.evaluateJavascript("(window.nativeBack&&window.nativeBack())?1:0") { r ->
                    if (r != "1") { if (web.canGoBack()) web.goBack() else moveTaskToBack(true) }
                }
            }
        })

        if (savedInstanceState != null) web.restoreState(savedInstanceState)
        else web.loadUrl(intent?.data?.toString()?.takeIf { it.contains(HOST) } ?: START_URL)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.data?.toString()?.takeIf { it.contains(HOST) }?.let { web.loadUrl(it) }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (!webDead) web.saveState(outState)
    }

    override fun onStart() {
        super.onStart()
        visible = true
        if (webDead) { createWeb(); web.loadUrl(START_URL) }
        // Conectarse al reproductor (lo crea si no existe)
        controllerFuture = MediaController.Builder(
            this, SessionToken(this, ComponentName(this, PlaybackService::class.java))
        ).buildAsync()
    }

    override fun onStop() {
        visible = false
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        super.onStop()
    }

    override fun onDestroy() {
        if (RadioHub.web?.get() === web) RadioHub.web = null
        if (!webDead) web.destroy()
        super.onDestroy()
    }

    fun openExternal(url: String) {
        try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (e: Exception) { }
    }

    companion object {
        const val HOST = "eboke81.github.io"
        const val START_URL = "https://eboke81.github.io/radioandroid/"
    }
}
