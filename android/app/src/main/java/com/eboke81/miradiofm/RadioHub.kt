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

    private val pending = mutableListOf<(PlaybackService) -> Unit>()
    private val main = Handler(Looper.getMainLooper())

    fun webAlive(): Boolean = web?.get() != null

    fun attach(s: PlaybackService) {
        service = s
        val ops = pending.toList()
        pending.clear()
        ops.forEach { it(s) }
    }

    fun detach(s: PlaybackService) {
        if (service === s) service = null
        playing = false
    }

    /** Ejecuta algo en el reproductor; si aún no existe, lo arranca y lo hace al conectarse. */
    fun withService(c: Context, op: (PlaybackService) -> Unit) {
        val s = service
        if (s != null) { op(s); return }
        pending.add(op)
        try { c.startService(Intent(c, PlaybackService::class.java)) } catch (e: Exception) { }
    }

    /** La web pide una emisora. */
    fun requestPlay(c: Context, st: Station) = withService(c) { it.playStation(st, fromWeb = true) }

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

    /** Avisos de Mis MP3 a la web: {ev, index, pos, dur} */
    fun local(json: String) {
        toWeb("window.onNativeLocal&&window.onNativeLocal($json)")
    }
}
