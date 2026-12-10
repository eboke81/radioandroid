package com.eboke81.miradiofm

import android.app.PendingIntent
import android.content.Intent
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
import org.json.JSONObject

/**
 * Reproductor nativo de la radio.
 * - Sigue sonando aunque se cierre la app (notificación con controles).
 * - Botón play del auricular con la app cerrada: vuelve la última emisora (onPlaybackResumption).
 * - Android Auto: muestra tus favoritas.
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

    override fun onCreate() {
        super.onCreate()
        val http = DefaultHttpDataSource.Factory()
            .setUserAgent("Mozilla/5.0 (Linux; Android) MiRadioFM/1.0")
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(12_000)
            .setReadTimeoutMs(20_000)
        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(this).setDataSourceFactory(http))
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
                when (state) {
                    Player.STATE_BUFFERING -> if (!holding) RadioHub.state("loading")
                    Player.STATE_READY -> if (player.playWhenReady) { retries = 0; RadioHub.state("playing") }
                    Player.STATE_ENDED -> reconnect()      // una emisora en directo no "termina": se ha cortado
                    else -> {}
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) RadioHub.state("playing")
                else if (!player.playWhenReady && player.mediaItemCount > 0 && !holding) RadioHub.state("paused")
            }

            override fun onPlayerError(error: PlaybackException) {
                reconnect()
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
    fun setRate(r: Float) { player.setPlaybackSpeed(r) }
    fun setVolume(v: Float) { player.volume = v; Store.saveVolume(this, v) }

    /** La web manda la canción que suena: se actualiza la notificación sin cortar el sonido. */
    fun setNowPlaying(song: String, stationName: String, art: String) {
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
        Store.last(this)?.let { playStation(it, fromWeb = false) }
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

        override fun seekToNext() = step(1)
        override fun seekToNextMediaItem() = step(1)
        override fun seekToPrevious() = step(-1)
        override fun seekToPreviousMediaItem() = step(-1)

        override fun play() {
            if (mediaItemCount == 0) { resumeLast(); return }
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
            userPausedAt = SystemClock.elapsedRealtime()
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
    }
}
