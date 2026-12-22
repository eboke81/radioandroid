package com.eboke81.miradiofm

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Una emisora tal como la manda la web (con todas sus direcciones de reserva). */
data class Station(
    val id: String,
    val name: String,
    val genre: String,
    val logo: String,
    val urls: List<String>
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("name", name).put("genre", genre).put("logo", logo)
        .put("urls", JSONArray(urls))

    companion object {
        fun fromJson(o: JSONObject?): Station? {
            if (o == null) return null
            val arr = o.optJSONArray("urls") ?: return null
            val urls = (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() }
            val id = o.optString("id")
            if (urls.isEmpty() || id.isBlank()) return null
            return Station(id, o.optString("name", id), o.optString("genre"), o.optString("logo"), urls)
        }
    }
}

/** Una carpeta de emisoras (Musicales, Generalistas, Regionales). */
data class Folder(val id: String, val title: String, val stations: List<Station>)

/** Lo que Android recuerda aunque se cierre la app: última emisora, favoritas y volumen. */
object Store {
    private fun prefs(c: Context) = c.getSharedPreferences("radio", Context.MODE_PRIVATE)

    fun saveLast(c: Context, st: Station) {
        prefs(c).edit().putString("last", st.toJson().toString()).apply()
    }

    fun last(c: Context): Station? {
        val raw = prefs(c).getString("last", null) ?: return null
        return try { Station.fromJson(JSONObject(raw)) } catch (e: Exception) { null }
    }

    fun saveFavorites(c: Context, json: String) {
        prefs(c).edit().putString("favs", json).apply()
    }

    fun favorites(c: Context): List<Station> {
        return try {
            val a = JSONArray(prefs(c).getString("favs", "[]"))
            (0 until a.length()).mapNotNull { Station.fromJson(a.optJSONObject(it)) }
        } catch (e: Exception) { emptyList() }
    }

    // ---- Todas las emisoras por carpetas, para Android Auto: [{id, title, stations:[…]}] ----
    fun saveCatalog(c: Context, json: String) { prefs(c).edit().putString("catalog", json).apply() }
    fun catalog(c: Context): List<Folder> = try {
        val a = JSONArray(prefs(c).getString("catalog", "[]"))
        (0 until a.length()).mapNotNull { i ->
            val o = a.optJSONObject(i) ?: return@mapNotNull null
            val st = o.optJSONArray("stations") ?: JSONArray()
            Folder("cat:" + o.optString("id"), o.optString("title"),
                (0 until st.length()).mapNotNull { Station.fromJson(st.optJSONObject(it)) })
        }.filter { it.stations.isNotEmpty() }
    } catch (e: Exception) { emptyList() }

    fun saveVolume(c: Context, v: Float) {
        prefs(c).edit().putFloat("vol", v).apply()
    }

    fun volume(c: Context): Float = prefs(c).getFloat("vol", 1f)

    // ---- Qué sonó lo último: una emisora ("radio") o tus MP3 ("local") ----
    fun saveMode(c: Context, mode: String) { prefs(c).edit().putString("mode", mode).apply() }
    fun mode(c: Context): String = prefs(c).getString("mode", "radio") ?: "radio"

    fun saveLocalQueue(c: Context, queue: List<LocalTrack>) {
        val a = JSONArray(); queue.forEach { a.put(it.toJson()) }
        prefs(c).edit().putString("lq", a.toString()).apply()
    }
    fun localQueue(c: Context): List<LocalTrack> = try {
        val a = JSONArray(prefs(c).getString("lq", "[]"))
        (0 until a.length()).mapNotNull { LocalTrack.fromJson(a.optJSONObject(it)) }
    } catch (e: Exception) { emptyList() }

    fun saveLocalPos(c: Context, index: Int, posMs: Long) {
        prefs(c).edit().putInt("li", index).putLong("lp", posMs).apply()
    }
    fun localIndex(c: Context): Int = prefs(c).getInt("li", 0)
    fun localPos(c: Context): Long = prefs(c).getLong("lp", 0L)

    // Por dónde ibas en cada audio largo (podcasts…), aunque suene con la app cerrada
    private fun positions(c: Context) = c.getSharedPreferences("positions", Context.MODE_PRIVATE)
    fun savePosition(c: Context, key: String, seconds: Long) { positions(c).edit().putLong(key, seconds).apply() }
    fun positionsJson(c: Context): String {
        val o = JSONObject()
        positions(c).all.forEach { (k, v) -> if (v is Long) o.put(k, v) }
        return o.toString()
    }
    fun clearPositions(c: Context) { positions(c).edit().clear().apply() }

    fun saveSpeed(c: Context, v: Float) { prefs(c).edit().putFloat("speed", v).apply() }
    fun speed(c: Context): Float = prefs(c).getFloat("speed", 1f)

    // ---- Ecualizador de Mis MP3 (10 bandas, en dB) ----
    fun saveEq(c: Context, json: String) { prefs(c).edit().putString("eq", json).apply() }
    fun eq(c: Context): String? = prefs(c).getString("eq", null)
}
