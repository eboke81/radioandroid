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

    fun saveVolume(c: Context, v: Float) {
        prefs(c).edit().putFloat("vol", v).apply()
    }

    fun volume(c: Context): Float = prefs(c).getFloat("vol", 1f)
}
