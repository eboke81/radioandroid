package com.eboke81.miradiofm

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.Charset
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Base para los podcasts.
 * - Leer el canal (RSS) de un podcast: desde la web muchos servidores no lo permiten; desde Android sí.
 * - Descargar episodios con el gestor de descargas de Android (sigue aunque se cierre la app).
 */
object Podcasts {
    private const val MAX_BYTES = 20 * 1024 * 1024
    private val pool = Executors.newFixedThreadPool(3)
    private val results = ConcurrentHashMap<String, String>()

    // ---- Leer texto de internet ----

    fun fetch(id: String, url: String) {
        pool.execute {
            val text = try { read(url) } catch (e: Exception) { null }
            if (text != null) results[id] = text
            RadioHub.toWeb("window.onNativeFetch&&window.onNativeFetch(" + JSONObject.quote(id) + "," + (text != null) + ")")
        }
    }

    /** La web recoge el resultado (una sola vez). */
    fun take(id: String): String? = results.remove(id)

    private fun read(first: String): String {
        var url = URL(first)
        for (hop in 0..6) {
            if (url.protocol != "http" && url.protocol != "https") throw IllegalArgumentException("protocolo")
            val c = url.openConnection() as HttpURLConnection
            try {
                c.instanceFollowRedirects = false       // a mano: HttpURLConnection no salta de http a https
                c.connectTimeout = 12_000
                c.readTimeout = 20_000
                c.setRequestProperty("User-Agent", "MiRadioFM/1.0 (Android)")
                c.setRequestProperty("Accept", "application/rss+xml, application/xml, text/xml, application/json, */*")
                val code = c.responseCode
                if (code in 300..399) {
                    url = URL(url, c.getHeaderField("Location") ?: throw IllegalStateException("sin destino"))
                    continue
                }
                if (code !in 200..299) throw IllegalStateException("HTTP $code")
                val out = ByteArrayOutputStream()
                c.inputStream.use { input ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        if (out.size() > MAX_BYTES) throw IllegalStateException("demasiado grande")
                    }
                }
                val bytes = out.toByteArray()
                return String(bytes, charsetOf(c.contentType, bytes))
            } finally {
                c.disconnect()
            }
        }
        throw IllegalStateException("demasiadas redirecciones")
    }

    private fun charsetOf(contentType: String?, bytes: ByteArray): Charset {
        val head = String(bytes, 0, minOf(bytes.size, 200), Charsets.ISO_8859_1)
        val name = Regex("charset=[\"']?([\\w-]+)", RegexOption.IGNORE_CASE).find(contentType ?: "")?.groupValues?.get(1)
            ?: Regex("encoding=[\"']([\\w-]+)", RegexOption.IGNORE_CASE).find(head)?.groupValues?.get(1)
        return try { if (name != null) Charset.forName(name) else Charsets.UTF_8 } catch (e: Exception) { Charsets.UTF_8 }
    }

    // ---- Descargas: clave del episodio -> número de descarga de Android ----

    private fun prefs(c: Context) = c.getSharedPreferences("podcast_dl", Context.MODE_PRIVATE)
    private fun manager(c: Context) = c.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager

    private fun fileName(key: String) = "ep_" + key.fold(1125899906842597L) { h, ch -> 31 * h + ch.code }.toString(16).replace("-", "n") + ".audio"
    private fun file(c: Context, key: String): File? =
        c.getExternalFilesDir(Environment.DIRECTORY_PODCASTS)?.let { File(it, fileName(key)) }

    fun download(c: Context, key: String, url: String, title: String): Boolean {
        return try {
            if (!url.startsWith("http")) return false
            remove(c, key)
            val req = DownloadManager.Request(Uri.parse(url))
                .setTitle(title)
                .setDescription("Mi Radio FM")
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
                .setDestinationInExternalFilesDir(c, Environment.DIRECTORY_PODCASTS, fileName(key))
            prefs(c).edit().putLong(key, manager(c).enqueue(req)).apply()
            true
        } catch (e: Exception) { false }
    }

    fun remove(c: Context, key: String) {
        val id = prefs(c).getLong(key, -1L)
        try { if (id >= 0) manager(c).remove(id) } catch (e: Exception) { }
        try { file(c, key)?.delete() } catch (e: Exception) { }
        prefs(c).edit().remove(key).apply()
    }

    /** { clave: {state: "done"|"running"|"error", done, total} } */
    fun status(c: Context): String {
        val out = JSONObject()
        for ((key, v) in prefs(c).all) {
            val id = v as? Long ?: continue
            val o = JSONObject()
            try {
                manager(c).query(DownloadManager.Query().setFilterById(id)).use { cur ->
                    if (cur.moveToFirst()) {
                        val st = cur.getInt(cur.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                        o.put("state", when (st) {
                            DownloadManager.STATUS_SUCCESSFUL -> "done"
                            DownloadManager.STATUS_FAILED -> "error"
                            else -> "running"
                        })
                        o.put("done", cur.getLong(cur.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)))
                        o.put("total", cur.getLong(cur.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)))
                    } else o.put("state", "error")      // borrada desde los ajustes del móvil
                }
            } catch (e: Exception) { o.put("state", "error") }
            out.put(key, o)
        }
        return out.toString()
    }

    /** El archivo descargado, si está completo. */
    fun localFile(c: Context, key: String): Uri? {
        val id = prefs(c).getLong(key, -1L)
        if (id < 0) return null
        return try {
            val ok = manager(c).query(DownloadManager.Query().setFilterById(id)).use { cur ->
                cur.moveToFirst() &&
                    cur.getInt(cur.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)) == DownloadManager.STATUS_SUCCESSFUL
            }
            if (ok) file(c, key)?.takeIf { it.exists() }?.let { Uri.fromFile(it) } else null
        } catch (e: Exception) { null }
    }
}
