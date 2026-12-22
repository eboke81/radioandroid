package com.eboke81.miradiofm

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import org.json.JSONArray
import org.json.JSONObject

/**
 * Tus MP3 en la app de Android.
 * Cuando eliges canciones, Android da permiso para leerlas. Aquí se apunta qué archivo es cada una
 * ("nombre|tamaño", lo mismo que ve la web) para que el reproductor nativo pueda tocarlas
 * aunque cierres la app.
 */
object LocalFiles {
    private const val MAX_PERSISTED = 400   // Android limita los permisos que se pueden guardar para siempre

    private fun prefs(c: Context) = c.getSharedPreferences("localfiles", Context.MODE_PRIVATE)

    fun key(name: String, size: Long) = "$name|$size"

    /** Apunta los archivos elegidos (se llama al volver del selector). */
    fun register(c: Context, uris: List<Uri>) {
        val cr = c.contentResolver
        val ed = prefs(c).edit()
        var persisted = try { cr.persistedUriPermissions.size } catch (e: Exception) { 0 }
        for (u in uris) {
            try {
                var name: String? = null
                var size = -1L
                cr.query(u, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cur ->
                    if (cur.moveToFirst()) {
                        name = cur.getString(0)
                        if (!cur.isNull(1)) size = cur.getLong(1)
                    }
                }
                val n = name ?: continue
                if (!isAudio(n, cr.getType(u))) continue
                ed.putString(key(n, size), u.toString())
                if (persisted < MAX_PERSISTED) {
                    try {
                        cr.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        persisted++
                    } catch (e: Exception) { }
                }
            } catch (e: Exception) { }
        }
        ed.apply()
    }

    /**
     * Carpeta de música elegida entera (un solo permiso que Android guarda para siempre).
     * Recorre subcarpetas y apunta todas las canciones. Devuelve cuántas.
     */
    fun registerTree(c: Context, tree: Uri): Int {
        val cr = c.contentResolver
        try { cr.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (e: Exception) { }
        val ed = prefs(c).edit()
        var n = 0
        val pending = ArrayDeque<String>()
        pending.add(DocumentsContract.getTreeDocumentId(tree))
        val cols = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE
        )
        while (pending.isNotEmpty()) {
            val parent = pending.removeLast()
            try {
                cr.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent), cols, null, null, null)?.use { cur ->
                    while (cur.moveToNext()) {
                        val id = cur.getString(0)
                        val name = cur.getString(1)
                        val mime = cur.getString(2)
                        val size = if (cur.isNull(3)) -1L else cur.getLong(3)
                        if (id != null && name != null) {
                            if (mime == DocumentsContract.Document.MIME_TYPE_DIR) pending.add(id)
                            else if (isAudio(name, mime)) {
                                ed.putString(key(name, size), DocumentsContract.buildDocumentUriUsingTree(tree, id).toString())
                                n++
                            }
                        }
                    }
                }
            } catch (e: Exception) { }
        }
        ed.apply()
        return n
    }

    fun uri(c: Context, key: String): Uri? = prefs(c).getString(key, null)?.let { Uri.parse(it) }

    /** ¿Se puede abrir todavía? (el permiso puede haberse perdido al reiniciar el móvil) */
    fun readable(c: Context, key: String): Boolean {
        val u = uri(c, key) ?: return false
        return try {
            c.contentResolver.openFileDescriptor(u, "r")?.use { true } ?: false
        } catch (e: Exception) { false }
    }

    /** De una lista de claves, las que no se pueden tocar. */
    fun missing(c: Context, keysJson: String): String {
        val out = JSONArray()
        try {
            val a = JSONArray(keysJson)
            val cache = HashMap<String, Boolean>()
            for (i in 0 until a.length()) {
                val k = a.optString(i)
                if (cache.getOrPut(k) { uri(c, k) != null } == false) out.put(k)
            }
            // La primera (la que va a sonar) se comprueba de verdad
            if (a.length() > 0) {
                val first = a.optString(0)
                if (cache[first] == true && !readable(c, first)) out.put(first)
            }
        } catch (e: Exception) { }
        return out.toString()
    }

    private fun isAudio(name: String, mime: String?): Boolean =
        (mime?.startsWith("audio/") == true) ||
            Regex("\\.(mp3|m4a|aac|ogg|oga|opus|flac|wav|wma)$", RegexOption.IGNORE_CASE).containsMatchIn(name)
}

/** Una canción de la cola tal como la manda la web. Con "url" es un episodio de podcast (de internet o descargado). */
data class LocalTrack(
    val key: String, val title: String, val artist: String, val album: String,
    val url: String = "", val art: String = ""
) {
    fun toJson(): JSONObject = JSONObject().put("key", key).put("title", title).put("artist", artist).put("album", album)
        .also { if (url.isNotBlank()) it.put("url", url) }
        .also { if (art.isNotBlank()) it.put("art", art) }

    /** De dónde sale el sonido: archivo del móvil, episodio descargado o internet. */
    fun source(c: Context): Uri? =
        if (url.startsWith("http")) Podcasts.localFile(c, key) ?: Uri.parse(url)
        else LocalFiles.uri(c, key)

    companion object {
        fun fromJson(o: JSONObject?): LocalTrack? {
            if (o == null) return null
            val k = o.optString("key")
            if (k.isBlank()) return null
            return LocalTrack(k, o.optString("title", k.substringBefore('|')), o.optString("artist"), o.optString("album"),
                o.optString("url"), o.optString("art"))
        }
    }
}
