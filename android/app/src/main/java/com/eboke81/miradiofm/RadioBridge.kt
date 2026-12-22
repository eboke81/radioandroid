package com.eboke81.miradiofm

import android.content.ContentValues
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.webkit.JavascriptInterface
import org.json.JSONObject
import java.io.File

/** Lo que la web puede pedir a Android (window.AndroidRadio). */
class RadioBridge(private val act: MainActivity) {
    private val main = Handler(Looper.getMainLooper())

    @JavascriptInterface
    fun play(json: String) {
        val st = try { Station.fromJson(JSONObject(json)) } catch (e: Exception) { null } ?: return
        main.post { RadioHub.requestPlay(act.applicationContext, st) }
    }

    @JavascriptInterface
    fun stop() { main.post { RadioHub.service?.stopRadio() } }

    @JavascriptInterface
    fun pause() { main.post { RadioHub.service?.holdPause() } }

    @JavascriptInterface
    fun resume() { main.post { RadioHub.service?.holdResume() } }

    @JavascriptInterface
    fun setRate(rate: Double) { main.post { RadioHub.service?.setRate(rate.toFloat()) } }

    /** Velocidad de Mis MP3 y podcasts (setRate es solo para la radio). */
    @JavascriptInterface
    fun setLocalSpeed(rate: Double) {
        Store.saveSpeed(act.applicationContext, rate.toFloat().coerceIn(0.25f, 2f))
        main.post { RadioHub.service?.setLocalSpeed(rate.toFloat()) }
    }

    /** Temporizador de apagado en segundos (0 = quitar). Lo lleva Android: funciona con la app cerrada. */
    @JavascriptInterface
    fun setSleep(seconds: Int) { main.post { RadioHub.service?.setSleep(seconds) } }

    @JavascriptInterface
    fun sleepLeft(): Int = RadioHub.service?.sleepLeft() ?: 0

    /** Todas las emisoras por carpetas, para Android Auto. */
    @JavascriptInterface
    fun setCatalog(json: String) {
        Store.saveCatalog(act.applicationContext, json)
        main.post { RadioHub.service?.catalogChanged() }
    }

    // ---- Podcasts (base) ----
    @JavascriptInterface
    fun fetchText(id: String, url: String) { Podcasts.fetch(id, url) }

    @JavascriptInterface
    fun takeText(id: String): String? = Podcasts.take(id)

    @JavascriptInterface
    fun download(key: String, url: String, title: String): Boolean =
        Podcasts.download(act.applicationContext, key, url, title)

    @JavascriptInterface
    fun downloads(): String = Podcasts.status(act.applicationContext)

    @JavascriptInterface
    fun deleteDownload(key: String) { Podcasts.remove(act.applicationContext, key) }

    /** Por dónde ibas en cada audio largo mientras sonaba con la app cerrada (se entrega una vez). */
    @JavascriptInterface
    fun takePositions(): String {
        val c = act.applicationContext
        val s = Store.positionsJson(c)
        Store.clearPositions(c)
        return s
    }

    @JavascriptInterface
    fun setVolume(v: Double) {
        Store.saveVolume(act.applicationContext, v.toFloat())
        main.post { RadioHub.service?.setVolume(v.toFloat()) }
    }

    @JavascriptInterface
    fun setNowPlaying(song: String?, station: String?, art: String?) {
        main.post { RadioHub.service?.setNowPlaying(song ?: "", station ?: "", art ?: "") }
    }

    // ---- Mis MP3 (suenan en el reproductor nativo) ----
    @JavascriptInterface
    fun playLocal(json: String) {
        val c = act.applicationContext
        main.post { RadioHub.withService(c) { it.playLocal(json) } }
    }

    /** Elegir la carpeta de música (una sola vez): así el reproductor nativo encuentra tus MP3. */
    @JavascriptInterface
    fun pickMusicFolder() { main.post { act.pickMusicFolder() } }

    @JavascriptInterface
    fun localPause() { main.post { RadioHub.service?.localPause() } }

    @JavascriptInterface
    fun localResume() {
        val c = act.applicationContext
        main.post { RadioHub.withService(c) { it.localResume() } }
    }

    @JavascriptInterface
    fun localSeek(seconds: Double) { main.post { RadioHub.service?.localSeek((seconds * 1000).toLong()) } }

    @JavascriptInterface
    fun localGo(index: Int) { main.post { RadioHub.service?.localGo(index) } }

    /** Estado de Mis MP3 en el reproductor nativo (para reengancharse al abrir la app). */
    @JavascriptInterface
    fun localState(): String = RadioHub.service?.localState() ?: "{\"active\":false}"

    /** Lo último que sonó de Mis MP3 y por dónde iba (aunque el reproductor ya esté cerrado). */
    @JavascriptInterface
    fun localSaved(): String {
        val c = act.applicationContext
        if (Store.mode(c) != "local") return "null"
        val q = Store.localQueue(c)
        val i = Store.localIndex(c)
        val t = q.getOrNull(i) ?: return "null"
        return JSONObject().put("key", t.key).put("index", i).put("pos", Store.localPos(c) / 1000.0).toString()
    }

    /** De una lista de canciones ("nombre|tamaño"), cuáles no se pueden tocar sin volver a elegirlas. */
    @JavascriptInterface
    fun missingLocal(keysJson: String): String = LocalFiles.missing(act.applicationContext, keysJson)

    @JavascriptInterface
    fun setEq(json: String) {
        Store.saveEq(act.applicationContext, json)
        main.post { RadioHub.service?.setEq(json) }
    }

    @JavascriptInterface
    fun setFavorites(json: String) { Store.saveFavorites(act.applicationContext, json) }

    @JavascriptInterface
    fun appVersion(): String = try {
        act.packageManager.getPackageInfo(act.packageName, 0).versionName ?: ""
    } catch (e: Exception) { "" }

    @JavascriptInterface
    fun current(): String = JSONObject()
        .put("id", RadioHub.currentId ?: JSONObject.NULL)
        .put("playing", RadioHub.service != null && RadioHub.playing)
        .toString()

    @JavascriptInterface
    fun share(title: String?, text: String?, url: String?) {
        val body = listOf(text ?: "", url ?: "").filter { it.isNotBlank() }.joinToString(" ")
        val send = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, title ?: "")
            .putExtra(Intent.EXTRA_TEXT, body)
        main.post { try { act.startActivity(Intent.createChooser(send, title)) } catch (e: Exception) { } }
    }

    @JavascriptInterface
    fun openExternal(url: String) { main.post { act.openExternal(url) } }

    /** Copia de seguridad y listas .m3u: se guardan en Descargas. */
    @JavascriptInterface
    fun saveFile(name: String, mime: String, text: String): Boolean {
        return try {
            val bytes = text.toByteArray(Charsets.UTF_8)
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.MIME_TYPE, mime)
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
                val uri = act.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return false
                act.contentResolver.openOutputStream(uri)?.use { it.write(bytes) } ?: return false
            } else {
                val dir = act.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: return false
                File(dir, name).writeBytes(bytes)
            }
            true
        } catch (e: Exception) {
            false
        }
    }
}
