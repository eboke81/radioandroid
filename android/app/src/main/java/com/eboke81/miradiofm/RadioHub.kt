package com.eboke81.miradiofm

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import java.lang.ref.WeakReference

/** Une la web (WebView) con el reproductor nativo (PlaybackService). */
object RadioHub {
    @Volatile var service: PlaybackService? = null
    @Volatile var currentId: String? = null
    @Volatile var playing: Boolean = false
    var web: WeakReference<WebView>? = null

    private var pending: Station? = null
    private val main = Handler(Looper.getMainLooper())

    fun webAlive(): Boolean = web?.get() != null

    fun attach(s: PlaybackService) {
        service = s
        pending?.let { pending = null; s.playStation(it, fromWeb = true) }
    }

    fun detach(s: PlaybackService) {
        if (service === s) service = null
        playing = false
    }

    /** La web pide una emisora. Si el servicio aún no existe, se arranca y se pone al conectarse. */
    fun requestPlay(c: Context, st: Station) {
        val s = service
        if (s != null) {
            s.playStation(st, fromWeb = true)
        } else {
            pending = st
            try { c.startService(Intent(c, PlaybackService::class.java)) } catch (e: Exception) { }
        }
    }

    fun toWeb(js: String) {
        main.post { web?.get()?.evaluateJavascript(js, null) }
    }

    fun state(s: String) {
        when (s) {
            "playing" -> playing = true
            "paused", "stopped", "error" -> playing = false
        }
        toWeb("window.onNativeRadio&&window.onNativeRadio('$s')")
    }
}
