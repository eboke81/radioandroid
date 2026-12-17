package com.eboke81.miradiofm

import android.app.PendingIntent
import android.content.Intent
import android.media.audiofx.Equalizer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import org.json.JSONArray
import org.json.JSONObject

/**
 * Reproductor nativo de la radio.
 * - Sigue sonando aunque se cierre la app (notificación con controles).
 * - Botón play del auricular con la app cerrada: vuelve la última emisora (onPlaybackResumption).
 * - Android Auto: muestra tus favoritas.
 * - Mis MP3: también suenan aquí, con su cola, para que sigan con la app cerrada.
 */
@OptIn(UnstableApi::class)
class PlaybackService : MediaLibraryService() {

    private lateinit var player: ExoPlayer
    private var session: MediaLibrarySession? = null
    private val main = Handler(Looper.getMainLooper())

    private var current: Station? = null
    private var urlIndex = 0
    private var retries = 0
    private var userPausedAt = 0L
    private var holding = false          // pausa del "modo fútbol"

    // Mis MP3
    @Volatile var localMode = false
        private set
    private var localQueue: List<LocalTrack> = emptyList()
    private var localSpeed = 1f
    private var lastPosSave = 0L
    private var eq: Equalizer? = null
    private var eqSession = C.AUDIO_SESSION_ID_UNSET
    private val ticker = object : Runnable {
        override fun run() {
            if (!localMode || !player.isPlaying) return
            localEvent("tick")
            if (SystemClock.elapsedRealtime() - lastPosSave > 5000) saveLocalPos()
            main.postDelayed(this, 1000)
        }
    }

    override fun onCreate() {
        super.onCreate()
        val http = DefaultHttpDataSource.Factory()
            .setUserAgent("Mozilla/5.0 (Linux; Android) MiRadioFM/1.0")
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(12_000)
            .setReadTimeoutMs(20_000)
        player = ExoPlayer.Builder(this)
            // DefaultDataSource: internet (radio) y también archivos del móvil (content://, Mis MP3)
            .setMediaSourceFactory(DefaultMediaSourceFactory(this).setDataSourceFactory(DefaultDataSource.Factory(this, http)))
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                true
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        player.volume = Store.volume(this)
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (localMode) {
                    when (state) {
                        Player.STATE_BUFFERING -> localEvent("loading")
                        Player.STATE_READY -> localEvent(if (player.isPlaying) "playing" else "ready")
                        Player.STATE_ENDED -> { localEvent("ended"); saveLocalPos() }
                        else -> {}
                    }
                    return
                }
                when (state) {
                    Player.STATE_BUFFERING -> if (!holding) RadioHub.state("loading")
                    Player.STATE_READY -> if (player.playWhenReady) { retries = 0; RadioHub.state("playing") }
                    Player.STATE_ENDED -> reconnect()      // una emisora en directo no "termina": se ha cortado
                    else -> {}
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (localMode) {
                    main.removeCallbacks(ticker)
                    if (isPlaying) { localEvent("playing"); main.post(ticker) }
                    else if (player.playbackState == Player.STATE_ENDED) { }
                    else if (player.playWhenReady) localEvent("loading")      // cargando o saltando, no es una pausa
                    else { localEvent("paused"); saveLocalPos() }
                    return
                }
                if (isPlaying) RadioHub.state("playing")
                else if (!player.playWhenReady && player.mediaItemCount > 0 && !holding) RadioHub.state("paused")
            }

            override fun onPlayerError(error: PlaybackException) {
                if (localMode) {
                    // Un archivo que no se puede abrir: se avisa y se pasa al siguiente
                    localEvent("error")
                    if (player.hasNextMediaItem()) {
                        player.seekToNextMediaItem(); player.prepare(); player.play()
                    }
                    return
                }
                reconnect()
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                if (localMode && mediaItem != null) { localEvent("track"); saveLocalPos() }
            }
        })

        val launch = packageManager.getLaunchIntentForPackage(packageName) ?: Intent(this, MainActivity::class.java)
        val pi = PendingIntent.getActivity(
            this, 0, launch, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        session = MediaLibrarySession.Builder(this, RadioPlayer(player), LibraryCallback())
            .setSessionActivity(pi)
            .build()
        RadioHub.attach(this)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Si se quita la app de recientes mientras suena, la radio sigue. Si no suena, se cierra todo.
        if (!player.playWhenReady || player.mediaItemCount == 0) stopSelf()
    }

    override fun onDestroy() {
        main.removeCallbacks(ticker)
        if (localMode) saveLocalPos()
        try { eq?.release() } catch (e: Exception) { }
        eq = null
        RadioHub.detach(this)
        session?.release()
        session = null
        player.release()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ Emisoras

    private fun findStation(id: String): Station? =
        Store.favorites(this).firstOrNull { it.id == id }
            ?: Store.last(this)?.takeIf { it.id == id }
            ?: current?.takeIf { it.id == id }

    private fun buildItem(
        st: Station, url: String, title: String? = null, artist: String? = null, art: String? = null
    ): MediaItem {
        val md = MediaMetadata.Builder()
            .setTitle(title ?: st.name)
            .setArtist(artist ?: st.genre.ifBlank { "En directo" })
            .setAlbumTitle("Mi Radio FM")
            .setIsPlayable(true)
            .setIsBrowsable(false)
            .setMediaType(MediaMetadata.MEDIA_TYPE_RADIO_STATION)
        val logo = art ?: st.logo
        if (logo.startsWith("http")) md.setArtworkUri(Uri.parse(logo))
        val b = MediaItem.Builder().setMediaId(st.id).setUri(url).setMediaMetadata(md.build())
        if (url.contains(".m3u8", ignoreCase = true)) b.setMimeType(MimeTypes.APPLICATION_M3U8)
        return b.build()
    }

    private fun browseItem(st: Station): MediaItem {
        val md = MediaMetadata.Builder()
            .setTitle(st.name)
            .setArtist(st.genre)
            .setIsPlayable(true)
            .setIsBrowsable(false)
            .setMediaType(MediaMetadata.MEDIA_TYPE_RADIO_STATION)
        if (st.logo.startsWith("http")) md.setArtworkUri(Uri.parse(st.logo))
        return MediaItem.Builder().setMediaId(st.id).setMediaMetadata(md.build()).build()
    }

    private fun folder(id: String, title: String): MediaItem = MediaItem.Builder()
        .setMediaId(id)
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(title)
                .setIsBrowsable(true)
                .setIsPlayable(false)
                .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS)
                .build()
        )
        .build()

    private fun select(st: Station, fromWeb: Boolean) {
        if (localMode) { saveLocalPos(); main.removeCallbacks(ticker) }
        localMode = false
        applyEq(false)
        Store.saveMode(this, "radio")
        current = st
        urlIndex = 0
        retries = 0
        holding = false
        userPausedAt = 0
        RadioHub.currentId = st.id
        Store.saveLast(this, st)
        if (!fromWeb) RadioHub.toWeb("window.onNativeStation&&window.onNativeStation(" + JSONObject.quote(st.id) + ")")
    }

    fun playStation(st: Station, fromWeb: Boolean) {
        select(st, fromWeb)
        startUrl()
    }

    private fun startUrl() {
        val st = current ?: return
        if (urlIndex >= st.urls.size) {
            player.stop()
            RadioHub.state("error")
            return
        }
        player.setPlaybackSpeed(1f)
        player.setMediaItem(buildItem(st, st.urls[urlIndex]))
        player.prepare()
        player.play()
        RadioHub.state("loading")
    }

    /** Se ha cortado o no arranca: reintentar la misma dirección un par de veces y luego pasar a la siguiente. */
    private fun reconnect() {
        main.post {
            if (current == null || player.mediaItemCount == 0) return@post
            retries++
            if (retries > 2) { retries = 0; urlIndex++ }
            main.postDelayed({ startUrl() }, if (retries == 0) 0L else 1500L)
        }
    }

    fun stopRadio() {
        holding = false
        player.stop()
        player.clearMediaItems()
        RadioHub.state("stopped")
    }

    fun holdPause() { holding = true; player.pause() }
    fun holdResume() { holding = false; player.play() }
    fun setRate(r: Float) {
        player.setPlaybackSpeed(r)
        if (localMode) { localSpeed = r; Store.saveSpeed(this, r) }
    }
    fun setVolume(v: Float) { player.volume = v; Store.saveVolume(this, v) }

    /** La web manda la canción que suena: se actualiza la notificación sin cortar el sonido. */
    fun setNowPlaying(song: String, stationName: String, art: String) {
        if (localMode) return
        val st = current ?: return
        if (player.mediaItemCount == 0) return
        val url = st.urls.getOrNull(urlIndex) ?: return
        val hasSong = song.isNotBlank()
        player.replaceMediaItem(
            0,
            buildItem(
                st, url,
                if (hasSong) song else st.name,
                if (hasSong) stationName.ifBlank { st.name } else st.genre.ifBlank { "En directo" },
                art.ifBlank { null }
            )
        )
    }

    private fun resumeLast() {
        if (Store.mode(this) == "local") {
            val r = restoreLocal()
            if (r != null) {
                player.setMediaItems(r.mediaItems, r.startIndex, r.startPositionMs)
                player.prepare()
                player.play()
                return
            }
        }
        Store.last(this)?.let { playStation(it, fromWeb = false) }
    }

    // ------------------------------------------------------------------ Mis MP3

    private fun localItem(t: LocalTrack, uri: Uri): MediaItem = MediaItem.Builder()
        .setMediaId("local:" + t.key)
        .setUri(uri)
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(t.title)
                .setArtist(t.artist.ifBlank { null })
                .setAlbumTitle(t.album.ifBlank { null })
                .setIsPlayable(true)
                .setIsBrowsable(false)
                .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                .build()
        )
        .build()

    /** La web manda la cola de canciones: {queue:[{key,title,artist,album}], index, pos (segundos)} */
    fun playLocal(json: String) {
        val o = try { JSONObject(json) } catch (e: Exception) { return }
        val arr = o.optJSONArray("queue") ?: return
        val tracks = (0 until arr.length()).mapNotNull { LocalTrack.fromJson(arr.optJSONObject(it)) }
        val items = mutableListOf<MediaItem>()
        val kept = mutableListOf<LocalTrack>()
        var index = o.optInt("index", 0)
        tracks.forEachIndexed { i, t ->
            val u = LocalFiles.uri(this, t.key)
            if (u != null) { items.add(localItem(t, u)); kept.add(t) }
            else if (i < o.optInt("index", 0)) index--
        }
        if (items.isEmpty()) { localEvent("error"); return }
        index = index.coerceIn(0, items.size - 1)
        main.removeCallbacks(ticker)
        holding = false
        userPausedAt = 0
        current = null
        RadioHub.currentId = null
        RadioHub.playing = false
        localMode = true
        localQueue = kept
        Store.saveMode(this, "local")
        Store.saveLocalQueue(this, kept)
        localSpeed = o.optDouble("speed", 1.0).toFloat().coerceIn(0.25f, 2f)
        Store.saveSpeed(this, localSpeed)
        player.setPlaybackSpeed(localSpeed)
        player.setMediaItems(items, index, (o.optDouble("pos", 0.0) * 1000).toLong().coerceAtLeast(0))
        player.prepare()
        player.play()
        applyEq(true)
        saveLocalPos()
    }

    /** Rehace la última cola guardada (para el auricular o el coche con la app cerrada). */
    private fun restoreLocal(): MediaSession.MediaItemsWithStartPosition? {
        val tracks = Store.localQueue(this)
        if (tracks.isEmpty()) return null
        val wanted = Store.localIndex(this)
        val items = mutableListOf<MediaItem>()
        val kept = mutableListOf<LocalTrack>()
        var index = wanted
        tracks.forEachIndexed { i, t ->
            val u = LocalFiles.uri(this, t.key)
            if (u != null) { items.add(localItem(t, u)); kept.add(t) } else if (i < wanted) index--
        }
        if (items.isEmpty()) return null
        localMode = true
        localQueue = kept
        current = null
        RadioHub.currentId = null
        localSpeed = Store.speed(this)
        player.setPlaybackSpeed(localSpeed)
        applyEq(true)
        val pos = if (index == wanted) Store.localPos(this) else 0L
        return MediaSession.MediaItemsWithStartPosition(items, index.coerceIn(0, items.size - 1), pos)
    }

    fun localPause() { if (localMode) player.pause() }

    fun localResume() {
        if (!localMode || player.mediaItemCount == 0) return
        if (player.playbackState == Player.STATE_ENDED) player.seekTo(0, 0)
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
        player.play()
    }

    fun localSeek(ms: Long) { if (localMode) { player.seekTo(ms.coerceAtLeast(0)); localEvent("tick") } }

    fun localGo(i: Int) {
        if (!localMode || i !in 0 until player.mediaItemCount) return
        player.seekTo(i, 0)
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
        player.play()
    }

    /** Se llama desde la web (otro hilo): devuelve la última foto tomada en el hilo principal. */
    @Volatile private var localSnapshot = "{\"active\":false}"
    fun localState(): String = if (localMode) localSnapshot else "{\"active\":false}"

    private fun localEvent(ev: String) {
        val dur = player.duration
        val o = JSONObject()
            .put("ev", ev)
            .put("index", player.currentMediaItemIndex)
            .put("pos", player.currentPosition / 1000.0)
            .put("dur", if (dur == C.TIME_UNSET) -1.0 else dur / 1000.0)
        localSnapshot = JSONObject(o.toString()).put("active", player.mediaItemCount > 0)
            .put("playing", player.isPlaying || (player.playWhenReady && ev != "paused" && ev != "ended")).toString()
        RadioHub.local(o.toString())
    }

    private fun saveLocalPos() {
        if (!localMode || player.mediaItemCount == 0) return
        lastPosSave = SystemClock.elapsedRealtime()
        Store.saveLocalPos(this, player.currentMediaItemIndex, player.currentPosition)
    }

    // ---- Ecualizador (el de Android), solo para Mis MP3 ----
    fun setEq(json: String) {
        Store.saveEq(this, json)
        applyEq(localMode)
    }

    private fun applyEq(on: Boolean) {
        try {
            val sid = player.audioSessionId
            if (sid == C.AUDIO_SESSION_ID_UNSET || sid == 0) return
            val cfg = Store.eq(this)?.let { JSONObject(it) }
            val enabled = on && cfg != null && cfg.optBoolean("on")
            if (!enabled) { eq?.enabled = false; return }
            if (eq == null || eqSession != sid) {
                try { eq?.release() } catch (e: Exception) { }
                eq = Equalizer(0, sid)
                eqSession = sid
            }
            val e = eq ?: return
            val g = cfg!!.optJSONArray("gains") ?: JSONArray()
            val gains = DoubleArray(EQ_FREQS.size) { g.optDouble(it, 0.0) }
            val range = e.bandLevelRange
            for (b in 0 until e.numberOfBands) {
                val fc = e.getCenterFreq(b.toShort()) / 1000.0           // mHz -> Hz
                val db = gainAt(fc, gains)
                val mb = (db * 100).toInt().coerceIn(range[0].toInt(), range[1].toInt())
                e.setBandLevel(b.toShort(), mb.toShort())
            }
            e.enabled = true
        } catch (e: Exception) { }
    }

    /** Ganancia en una frecuencia a partir de las 10 bandas de la web (interpolando en escala logarítmica). */
    private fun gainAt(f: Double, gains: DoubleArray): Double {
        if (f <= EQ_FREQS.first()) return gains.first()
        if (f >= EQ_FREQS.last()) return gains.last()
        for (i in 0 until EQ_FREQS.size - 1) {
            val a = EQ_FREQS[i]; val b = EQ_FREQS[i + 1]
            if (f in a..b) {
                val t = (Math.log(f) - Math.log(a)) / (Math.log(b) - Math.log(a))
                return gains[i] + t * (gains[i + 1] - gains[i])
            }
        }
        return 0.0
    }

    /** Siguiente / anterior: si la app está abierta lo decide la web; si no, recorre tus favoritas. */
    private fun step(dir: Int) {
        if (RadioHub.webAlive()) {
            RadioHub.toWeb("window.onNativeCommand&&window.onNativeCommand('" + (if (dir > 0) "next" else "prev") + "')")
            return
        }
        val favs = Store.favorites(this)
        if (favs.isEmpty()) return
        val i = favs.indexOfFirst { it.id == current?.id }
        val n = if (i < 0) 0 else ((i + dir) % favs.size + favs.size) % favs.size
        playStation(favs[n], fromWeb = false)
    }

    // ------------------------------------------------------------------ Controles (notificación, auricular, coche)

    inner class RadioPlayer(p: Player) : ForwardingPlayer(p) {
        override fun getAvailableCommands(): Player.Commands =
            super.getAvailableCommands().buildUpon()
                .add(Player.COMMAND_SEEK_TO_NEXT)
                .add(Player.COMMAND_SEEK_TO_PREVIOUS)
                .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                .build()

        override fun isCommandAvailable(command: Int): Boolean = availableCommands.contains(command)

        override fun seekToNext() { if (localMode) super.seekToNext() else step(1) }
        override fun seekToNextMediaItem() { if (localMode) super.seekToNextMediaItem() else step(1) }
        override fun seekToPrevious() { if (localMode) super.seekToPrevious() else step(-1) }
        override fun seekToPreviousMediaItem() { if (localMode) super.seekToPreviousMediaItem() else step(-1) }

        override fun play() {
            if (mediaItemCount == 0) { resumeLast(); return }
            if (localMode) {
                if (playbackState == Player.STATE_ENDED) seekTo(0, 0)
                if (playbackState == Player.STATE_IDLE) prepare()
                super.play()
                return
            }
            // Tras una pausa larga, volver al directo en vez de seguir donde se quedó
            if (userPausedAt > 0 && SystemClock.elapsedRealtime() - userPausedAt > 30_000) {
                userPausedAt = 0
                retries = 0
                startUrl()
                return
            }
            userPausedAt = 0
            if (playbackState == Player.STATE_IDLE) prepare()
            super.play()
        }

        override fun pause() {
            if (!localMode) userPausedAt = SystemClock.elapsedRealtime()
            super.pause()
        }
    }

    // ------------------------------------------------------------------ Biblioteca (Android Auto) y reanudación

    inner class LibraryCallback : MediaLibrarySession.Callback {

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<MediaItem>> =
            Futures.immediateFuture(LibraryResult.ofItem(folder(ROOT, "Mi Radio FM"), params))

        override fun onGetItem(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            mediaId: String
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val st = findStation(mediaId)
                ?: return Futures.immediateFuture(LibraryResult.ofError<MediaItem>(LibraryResult.RESULT_ERROR_BAD_VALUE))
            return Futures.immediateFuture(LibraryResult.ofItem(browseItem(st), null))
        }

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val items: List<MediaItem> = when (parentId) {
                ROOT -> {
                    val list = mutableListOf(folder(FAVS, "Favoritas"))
                    Store.last(this@PlaybackService)?.let { list.add(browseItem(it)) }
                    list
                }
                FAVS -> Store.favorites(this@PlaybackService).map { browseItem(it) }
                else -> emptyList()
            }
            return Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.copyOf(items), params))
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>
        ): ListenableFuture<MutableList<MediaItem>> {
            val out = mutableListOf<MediaItem>()
            for (mi in mediaItems) {
                val st = findStation(mi.mediaId)
                if (st != null) {
                    select(st, fromWeb = false)
                    out.add(buildItem(st, st.urls[0]))
                } else if (mi.localConfiguration != null) {
                    out.add(mi)
                }
            }
            return Futures.immediateFuture(out)
        }

        /** Botón play del auricular (o del coche) con la app cerrada: la última emisora. */
        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            if (Store.mode(this@PlaybackService) == "local") {
                restoreLocal()?.let { return Futures.immediateFuture(it) }
            }
            val st = Store.last(this@PlaybackService)
                ?: return Futures.immediateFailedFuture<MediaSession.MediaItemsWithStartPosition>(UnsupportedOperationException("Sin emisora"))
            select(st, fromWeb = false)
            return Futures.immediateFuture(
                MediaSession.MediaItemsWithStartPosition(listOf(buildItem(st, st.urls[0])), 0, C.TIME_UNSET)
            )
        }
    }

    companion object {
        private const val ROOT = "root"
        private const val FAVS = "favoritas"
        private val EQ_FREQS = doubleArrayOf(32.0, 64.0, 125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0, 8000.0, 16000.0)
    }
}
