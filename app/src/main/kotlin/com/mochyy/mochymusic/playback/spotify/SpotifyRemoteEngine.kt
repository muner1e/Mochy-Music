// SpotifyRemoteEngine.kt
// Uses the official Spotify Android app (via Spotify App Remote SDK) as the underlying audio engine
// while Mochy Music acts as the UI, library, queue, and lyrics layer on top.

package com.mochyy.mochymusic.playback.spotify

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.edit
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import com.mochyy.mochymusic.BuildConfig
import com.mochyy.mochymusic.backend.ServiceIntegrationBackend
import com.mochyy.mochymusic.backend.ServiceLinkResolver
import com.mochyy.mochymusic.db.MusicDatabase
import com.mochyy.mochymusic.di.ApplicationScope
import com.mochyy.mochymusic.extensions.metadata
import com.mochyy.mochymusic.importer.ImportSource
import com.mochyy.mochymusic.link.LinkPlayer
import com.mochyy.mochymusic.models.MediaMetadata
import com.mochyy.mochymusic.module.IntegrationTrack
import com.mochyy.mochymusic.module.ServiceIds
import com.mochyy.mochymusic.module.spotify.SpotifyModule
import com.mochyy.mochymusic.playback.queues.ListQueue
import com.mochyy.mochymusic.playback.queues.Queue
import com.mochyy.mochymusic.ui.component.TopToaster
import com.spotify.android.appremote.api.ConnectionParams
import com.spotify.android.appremote.api.Connector
import com.spotify.android.appremote.api.SpotifyAppRemote
import com.spotify.android.appremote.api.error.UserNotAuthorizedException
import com.spotify.protocol.client.CallResult
import com.spotify.protocol.client.Subscription
import com.spotify.protocol.types.PlayerState
import com.spotify.protocol.types.Repeat
import com.spotify.protocol.types.Track
import com.spotify.sdk.android.auth.AuthorizationClient
import com.spotify.sdk.android.auth.AuthorizationRequest
import com.spotify.sdk.android.auth.AuthorizationResponse
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import timber.log.Timber
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

@EntryPoint
@InstallIn(SingletonComponent::class)
interface SpotifyRemoteEntryPoint {
    fun spotifyRemoteEngine(): SpotifyRemoteEngine
}

sealed interface SpotifyConnectionState {
    data object Disconnected : SpotifyConnectionState
    data object Connecting : SpotifyConnectionState
    data object Connected : SpotifyConnectionState
    data class Error(val message: String) : SpotifyConnectionState
}

data class SpotifyPlaybackSnapshot(
    val trackUri: String? = null,
    val song: MediaMetadata? = null,
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val playbackSpeed: Float = 1f,
    val readAtMs: Long = System.currentTimeMillis(),
    val shuffle: Boolean = false,
    val repeatMode: Int = Player.REPEAT_MODE_OFF,
    val canSkipNext: Boolean = true,
    val canSkipPrev: Boolean = true,
    val queueTitle: String? = "Spotify",
    val upNext: List<MediaMetadata> = emptyList(),
) {
    fun positionAt(nowMs: Long): Long {
        if (!isPlaying) return positionMs.coerceAtLeast(0L)
        val elapsed = ((nowMs - readAtMs).coerceAtLeast(0L) * playbackSpeed.coerceAtLeast(0.5f)).toLong()
        val raw = (positionMs + elapsed).coerceAtLeast(0L)
        return if (durationMs > 0L) raw.coerceAtMost(durationMs) else raw
    }
}

@Singleton
class SpotifyRemoteEngine @Inject constructor(
    @ApplicationContext private val context: Context,
    private val database: MusicDatabase,
    @ApplicationScope private val scope: CoroutineScope,
) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _enabled = MutableStateFlow(prefs.getBoolean(KEY_ENABLED, true))
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    @Volatile
    private var oauthAccessToken: String? = prefs.getString(KEY_OAUTH_TOKEN, null)?.takeIf { it.isNotBlank() }
    @Volatile
    private var oauthExpiryMs: Long = prefs.getLong(KEY_OAUTH_EXPIRY_MS, 0L)

    private val _clientId = MutableStateFlow(
        prefs.getString(KEY_CLIENT_ID, null)?.takeIf { it.isNotBlank() }
            ?: BuildConfig.SPOTIFY_CLIENT_ID
    )
    val clientId: StateFlow<String> = _clientId.asStateFlow()

    private val _redirectUri = MutableStateFlow(
        prefs.getString(KEY_REDIRECT_URI, null)?.takeIf { it.isNotBlank() }
            ?: BuildConfig.SPOTIFY_REDIRECT_URI
    )
    val redirectUri: StateFlow<String> = _redirectUri.asStateFlow()

    private val _connectionState = MutableStateFlow<SpotifyConnectionState>(SpotifyConnectionState.Disconnected)
    val connectionState: StateFlow<SpotifyConnectionState> = _connectionState.asStateFlow()

    private val _snapshot = MutableStateFlow<SpotifyPlaybackSnapshot?>(null)
    val snapshot: StateFlow<SpotifyPlaybackSnapshot?> = _snapshot.asStateFlow()

    /** True when Spotify base mode is enabled AND App Remote is connected. */
    val isActive: StateFlow<Boolean> = combine(_enabled, _connectionState) { on, state ->
        on && state is SpotifyConnectionState.Connected
    }.stateIn(scope, SharingStarted.Eagerly, false)

    @Volatile
    private var appRemote: SpotifyAppRemote? = null
    private var playerStateSub: Subscription<PlayerState>? = null
    private var pendingConnect: CompletableDeferred<SpotifyAppRemote?>? = null
    private var queueJob: Job? = null

    // Maps spotify:track:<id> -> original Mochy MediaMetadata so Room DB, likes & lyrics stay matched
    private val uriToLocalMetadata = ConcurrentHashMap<String, MediaMetadata>()
    // Maps Mochy song id -> spotify:track:<id>
    private val songIdToSpotifyUri = ConcurrentHashMap<String, String>()

    // Prevents stale Spotify PlayerState callbacks from snapping the seekbar back right after a user seek
    @Volatile
    private var seekLockUntilMs: Long = 0L
    @Volatile
    private var pendingSeekTargetMs: Long = -1L

    // Tracks queued from Mochy so the Queue sheet can display upcoming items
    @Volatile
    private var pendingUpNext: List<MediaMetadata> = emptyList()
    @Volatile
    private var currentQueueTitle: String? = "Spotify"

    init {
        // Restore official Spotify OAuth token into the built-in SpotifyModule if still valid
        val savedTok = oauthAccessToken
        if (!savedTok.isNullOrBlank() && System.currentTimeMillis() < oauthExpiryMs) {
            scope.launch(Dispatchers.IO) {
                syncTokenToSpotifyModule(savedTok, ((oauthExpiryMs - System.currentTimeMillis()) / 1000L).toInt().coerceAtLeast(300))
            }
        }
        // Silently re-attach to the official Spotify app on startup if Spotify base mode is enabled
        if (_enabled.value && _clientId.value.isNotBlank() && isSpotifyInstalled()) {
            connect(showAuthView = false)
        }
    }

    @Volatile
    private var autoSyncTriggered = false

    private suspend fun syncTokenToSpotifyModule(token: String, expiresInSec: Int) {
        // Wait briefly for ModuleRegistry to publish built-in SpotifyModule on cold start
        var mod = ServiceIntegrationBackend.module(ServiceIds.SPOTIFY) as? SpotifyModule
        if (mod == null) {
            kotlinx.coroutines.delay(1_200L)
            mod = ServiceIntegrationBackend.module(ServiceIds.SPOTIFY) as? SpotifyModule
        }
        if (mod != null) {
            mod.setOfficialOAuthToken(token, expiresInSec)
            runCatching { mod.verifyAccount() }
            ServiceIntegrationBackend.notifyAccountChanged()
            if (!autoSyncTriggered) {
                autoSyncTriggered = true
                com.mochyy.mochymusic.importer.ServiceSyncEngine.from(context)?.syncNow(ServiceIds.SPOTIFY)
            }
        }
    }

    fun isSpotifyInstalled(): Boolean = runCatching {
        SpotifyAppRemote.isSpotifyInstalled(context)
    }.getOrDefault(false)

    fun setEnabled(on: Boolean, hostActivity: Activity? = null) {
        prefs.edit { putBoolean(KEY_ENABLED, on) }
        _enabled.value = on
        if (on) {
            if (_clientId.value.isNotBlank()) {
                connect(showAuthView = true, hostActivity = hostActivity)
            }
        } else {
            disconnect()
        }
    }

    /** Builds the official Spotify SDK login intent to request explicit user authorization for App Remote. */
    fun createAuthorizationIntent(activity: Activity, forceDialog: Boolean = false): Intent? {
        val id = _clientId.value.trim()
        if (id.isBlank()) {
            _connectionState.value = SpotifyConnectionState.Error(
                "Falta el Spotify Client ID. Configúralo en Ajustes > Spotify."
            )
            return null
        }
        val redirect = _redirectUri.value.trim().ifBlank { DEFAULT_REDIRECT_URI }
        val request = AuthorizationRequest.Builder(id, AuthorizationResponse.Type.TOKEN, redirect)
            .setScopes(
                arrayOf(
                    "app-remote-control",
                    "user-read-playback-state",
                    "user-modify-playback-state",
                    "user-library-read",
                    "user-library-modify",
                    "playlist-read-private",
                    "playlist-read-collaborative",
                    "playlist-modify-public",
                    "playlist-modify-private",
                    "user-top-read",
                    "user-read-recently-played",
                    "user-read-private",
                )
            )
            .setShowDialog(forceDialog)
            .build()
        return AuthorizationClient.createLoginActivityIntent(activity, request)
    }

    /** Processes the result from Spotify's LoginActivity, shares the OAuth token with SpotifyModule, and connects App Remote. */
    fun handleAuthorizationResult(resultCode: Int, data: Intent?, hostActivity: Activity? = null) {
        val response = AuthorizationClient.getResponse(resultCode, data)
        when (response.type) {
            AuthorizationResponse.Type.TOKEN,
            AuthorizationResponse.Type.CODE -> {
                val tok = response.accessToken?.takeIf { it.isNotBlank() }
                val expiresSec = response.expiresIn.takeIf { it > 0 } ?: 3600
                if (tok != null) {
                    oauthAccessToken = tok
                    oauthExpiryMs = System.currentTimeMillis() + expiresSec * 1000L
                    prefs.edit {
                        putString(KEY_OAUTH_TOKEN, tok)
                        putLong(KEY_OAUTH_EXPIRY_MS, oauthExpiryMs)
                    }
                    scope.launch(Dispatchers.IO) {
                        syncTokenToSpotifyModule(tok, expiresSec)
                    }
                }
                Timber.tag(TAG).i("Spotify explicit authorization succeeded; connecting App Remote")
                connect(showAuthView = true, hostActivity = hostActivity)
            }
            AuthorizationResponse.Type.ERROR -> {
                val msg = response.error?.takeIf { it.isNotBlank() } ?: "Error desconocido al autorizar Spotify"
                Timber.tag(TAG).e("Spotify explicit authorization failed: %s", msg)
                _connectionState.value = SpotifyConnectionState.Error("Autorización rechazada: $msg")
            }
            else -> {
                _connectionState.value = SpotifyConnectionState.Error(
                    "Autorización cancelada. Revisa que tu Redirect URI (mochyspotify://callback), Package Name y SHA-1 estén guardados en Spotify Developers."
                )
            }
        }
    }

    fun setClientId(value: String) {
        val cleaned = value.trim()
        prefs.edit { putString(KEY_CLIENT_ID, cleaned) }
        _clientId.value = cleaned
    }

    fun setRedirectUri(value: String) {
        val cleaned = value.trim().ifBlank { DEFAULT_REDIRECT_URI }
        prefs.edit { putString(KEY_REDIRECT_URI, cleaned) }
        _redirectUri.value = cleaned
    }

    fun connect(showAuthView: Boolean = true, hostActivity: Activity? = null) {
        scope.launch {
            connectAndAwait(showAuthView, hostActivity)
        }
    }

    suspend fun connectAndAwait(showAuthView: Boolean = true, hostActivity: Activity? = null): SpotifyAppRemote? {
        appRemote?.takeIf { it.isConnected }?.let { return it }

        val id = _clientId.value.trim()
        if (id.isBlank()) {
            _connectionState.value = SpotifyConnectionState.Error(
                "Falta el Spotify Client ID. Configúralo en Ajustes > Spotify."
            )
            return null
        }
        if (!isSpotifyInstalled()) {
            _connectionState.value = SpotifyConnectionState.Error(
                "La app oficial de Spotify no está instalada en este celular."
            )
            return null
        }

        pendingConnect?.takeIf { !it.isCompleted }?.let { existing ->
            return withTimeoutOrNull(CONNECT_TIMEOUT_MS) { existing.await() }
        }

        val deferred = CompletableDeferred<SpotifyAppRemote?>()
        pendingConnect = deferred
        _connectionState.value = SpotifyConnectionState.Connecting

        val params = ConnectionParams.Builder(id)
            .setRedirectUri(_redirectUri.value.trim().ifBlank { DEFAULT_REDIRECT_URI })
            .showAuthView(showAuthView)
            .build()

        val connectContext: Context = hostActivity ?: context

        mainHandler.post {
            try {
                SpotifyAppRemote.connect(connectContext, params, object : Connector.ConnectionListener {
                    override fun onConnected(remote: SpotifyAppRemote) {
                        Timber.tag(TAG).i("Connected to Spotify App Remote")
                        appRemote = remote
                        _connectionState.value = SpotifyConnectionState.Connected
                        subscribeToPlayerState(remote)
                        if (!deferred.isCompleted) deferred.complete(remote)
                    }

                    override fun onFailure(throwable: Throwable) {
                        Timber.tag(TAG).e(throwable, "Spotify App Remote connection failed")
                        appRemote = null
                        val reason = when (throwable) {
                            is UserNotAuthorizedException ->
                                "Se requiere autorización explícita. Toca 'Autorizar y conectar' y verifica que el SHA-1 actual esté guardado en Spotify Developers."
                            else -> throwable.message?.takeIf { it.isNotBlank() }
                                ?: throwable.javaClass.simpleName
                        }
                        _connectionState.value = SpotifyConnectionState.Error(reason)
                        if (!deferred.isCompleted) deferred.complete(null)
                    }
                })
            } catch (e: Throwable) {
                Timber.tag(TAG).e(e, "Exception while calling SpotifyAppRemote.connect")
                _connectionState.value = SpotifyConnectionState.Error(e.message ?: "Error al conectar")
                if (!deferred.isCompleted) deferred.complete(null)
            }
        }

        val connected = withTimeoutOrNull(CONNECT_TIMEOUT_MS) { deferred.await() }
        if (connected == null && _connectionState.value is SpotifyConnectionState.Connecting) {
            _connectionState.value = SpotifyConnectionState.Error("Tiempo de espera agotado al conectar con Spotify.")
        }
        return connected
    }

    fun disconnect() {
        queueJob?.cancel()
        queueJob = null
        mainHandler.post {
            runCatching { playerStateSub?.cancel() }
            playerStateSub = null
            appRemote?.let { remote ->
                runCatching { SpotifyAppRemote.disconnect(remote) }
            }
            appRemote = null
            _snapshot.value = null
            _connectionState.value = SpotifyConnectionState.Disconnected
        }
    }

    private fun subscribeToPlayerState(remote: SpotifyAppRemote) {
        runCatching { playerStateSub?.cancel() }
        val subscription = remote.playerApi.subscribeToPlayerState()
        subscription.setEventCallback { state ->
            onPlayerState(state)
        }
        subscription.setErrorCallback { error ->
            Timber.tag(TAG).w(error, "Spotify player state subscription error")
        }
        playerStateSub = subscription
    }

    private fun onPlayerState(state: PlayerState) {
        val track = state.track
        val now = System.currentTimeMillis()
        val metadata = track?.let(::mapTrackToMetadata)

        // Advance local upNext preview when the track transitions to one of our queued songs
        val remaining = if (metadata != null && pendingUpNext.isNotEmpty()) {
            val idx = pendingUpNext.indexOfFirst {
                it.id == metadata.id || it.title.equals(metadata.title, ignoreCase = true)
            }
            if (idx >= 0) pendingUpNext.drop(idx + 1).also { pendingUpNext = it } else pendingUpNext
        } else {
            pendingUpNext
        }

        val media3Repeat = when (state.playbackOptions?.repeatMode) {
            Repeat.ONE -> Player.REPEAT_MODE_ONE
            Repeat.ALL -> Player.REPEAT_MODE_ALL
            else -> Player.REPEAT_MODE_OFF
        }

        val incomingPos = state.playbackPosition.coerceAtLeast(0L)
        val effectivePos = if (now < seekLockUntilMs && pendingSeekTargetMs >= 0L) {
            if (kotlin.math.abs(incomingPos - pendingSeekTargetMs) <= 2_500L) {
                seekLockUntilMs = 0L
                pendingSeekTargetMs = -1L
                incomingPos
            } else {
                _snapshot.value?.positionAt(now) ?: pendingSeekTargetMs
            }
        } else {
            incomingPos
        }

        _snapshot.value = SpotifyPlaybackSnapshot(
            trackUri = track?.uri,
            song = metadata,
            isPlaying = !state.isPaused,
            positionMs = effectivePos,
            durationMs = (track?.duration ?: 0L).coerceAtLeast(0L),
            playbackSpeed = state.playbackSpeed.takeIf { it > 0f } ?: 1f,
            readAtMs = now,
            shuffle = state.playbackOptions?.isShuffling == true,
            repeatMode = media3Repeat,
            canSkipNext = state.playbackRestrictions?.canSkipNext ?: true,
            canSkipPrev = state.playbackRestrictions?.canSkipPrev ?: true,
            queueTitle = currentQueueTitle ?: track?.album?.name ?: "Spotify",
            upNext = remaining,
        )
    }

    private fun mapTrackToMetadata(track: Track): MediaMetadata {
        val uri = track.uri.orEmpty()
        val cached = uriToLocalMetadata[uri]
        val artworkUrl = spotifyImageUrl(track.imageUri?.raw) ?: cached?.thumbnailUrl
        val artists = track.artists?.mapNotNull { artist ->
            val name = artist?.name?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val navId = extractSpotifyArtistId(artist.uri)?.let { "svc:spotify:artist:$it" } ?: artist.uri
            MediaMetadata.Artist(id = navId, name = name)
        }.orEmpty().ifEmpty {
            track.artist?.name?.takeIf { it.isNotBlank() }
                ?.let {
                    val navId = extractSpotifyArtistId(track.artist?.uri)?.let { id -> "svc:spotify:artist:$id" } ?: track.artist?.uri
                    listOf(MediaMetadata.Artist(id = navId, name = it))
                }
                ?: cached?.artists.orEmpty()
        }
        val durationSec = ((track.duration) / 1000L).toInt().takeIf { it > 0 } ?: (cached?.duration ?: -1)
        val album = track.album?.let { alb ->
            val name = alb.name?.takeIf { it.isNotBlank() } ?: return@let null
            MediaMetadata.Album(id = alb.uri.orEmpty(), title = name)
        } ?: cached?.album

        return MediaMetadata(
            id = cached?.id ?: uri.ifBlank { "spotify:${track.name}" },
            title = track.name?.takeIf { it.isNotBlank() } ?: cached?.title.orEmpty(),
            artists = artists,
            duration = durationSec,
            thumbnailUrl = artworkUrl,
            album = album,
            explicit = cached?.explicit ?: false,
            liked = cached?.liked ?: false,
        )
    }

    // ---- Playback control ----------------------------------------------------------------------

    /**
     * Intercepts queue playback when Spotify base mode is enabled.
     * Local files (localUri != null) return false so Mochy still plays them natively.
     */
    fun takeQueue(queue: Queue): Boolean {
        if (!_enabled.value) return false
        if (queue.preloadItem?.localUri != null) return false

        queueJob?.cancel()
        queueJob = scope.launch(Dispatchers.IO) {
            val status = runCatching { queue.getInitialStatus() }.getOrNull()
            val songs = status?.items?.mapNotNull { it.metadata }.orEmpty()
            val pickedIndex = (status?.mediaItemIndex ?: 0).coerceIn(0, (songs.size - 1).coerceAtLeast(0))
            val picked = songs.getOrNull(pickedIndex) ?: queue.preloadItem

            if (picked == null) {
                TopToaster.error("No se pudo cargar la canción para Spotify")
                return@launch
            }
            if (picked.localUri != null) {
                // Local audio file: fall back to Mochy's native ExoPlayer
                withContext(Dispatchers.Main) {
                    LinkPlayer.connection?.service?.playQueue(queue)
                }
                return@launch
            }

            val remote = connectAndAwait(showAuthView = true)
            if (remote == null) {
                TopToaster.error("No se pudo conectar con la app oficial de Spotify")
                return@launch
            }

            currentQueueTitle = status?.title ?: "Spotify"
            val listQueue = queue as? ListQueue
            val startShuffled = listQueue?.startShuffled == true

            // Check if this queue belongs to a real Spotify playlist (so Spotify plays & shuffles the ENTIRE playlist natively!)
            val remotePlaylistId = listQueue?.playlistId?.let { pid ->
                runCatching { database.getImportedPlaylist(pid) }.getOrNull()
                    ?.takeIf { it.source == ImportSource.SPOTIFY.key }
                    ?.remoteId
                    ?.takeIf { it.isNotBlank() && it != SpotifyModule.LikedId }
            }

            // Or check if all songs belong to the same Spotify album
            val sharedAlbumId = if (remotePlaylistId == null && songs.size > 1) {
                val firstAlb = extractSpotifyAlbumId(picked.album?.id)
                if (firstAlb != null && songs.take(4).all { extractSpotifyAlbumId(it.album?.id) == firstAlb }) firstAlb else null
            } else null

            val following = if (songs.size > pickedIndex + 1) {
                songs.subList(pickedIndex + 1, minOf(songs.size, pickedIndex + 1 + MAX_PREQUEUE_TRACKS))
            } else {
                emptyList()
            }
            pendingUpNext = following

            // Cache all songs' Spotify URIs -> metadata so Mochy's player shows full info & lyrics as tracks advance
            songs.take(60).forEach { s ->
                extractSpotifyTrackUri(s.id)?.let { u -> cachePair(s, u) }
            }

            if (remotePlaylistId != null) {
                val playlistUri = "spotify:playlist:$remotePlaylistId"
                val firstTrackUri = resolveSpotifyUri(picked)
                _snapshot.value = SpotifyPlaybackSnapshot(
                    trackUri = firstTrackUri,
                    song = picked,
                    isPlaying = true,
                    positionMs = 0L,
                    durationMs = (picked.duration.coerceAtLeast(0)) * 1000L,
                    playbackSpeed = 1f,
                    readAtMs = System.currentTimeMillis(),
                    shuffle = startShuffled,
                    repeatMode = _snapshot.value?.repeatMode ?: Player.REPEAT_MODE_OFF,
                    canSkipNext = true,
                    canSkipPrev = true,
                    queueTitle = currentQueueTitle,
                    upNext = if (startShuffled) emptyList() else following,
                )

                withContext(Dispatchers.Main) { LinkPlayer.connection?.pauseHere() }
                awaitRemoteCall { remote.playerApi.setShuffle(startShuffled) }
                if (startShuffled) {
                    val randomIdx = if (songs.size > 1) kotlin.random.Random.nextInt(songs.size) else 0
                    val skipped = awaitRemoteCall { remote.playerApi.skipToIndex(playlistUri, randomIdx) }
                    if (!skipped) {
                        awaitRemoteCall { remote.playerApi.play(playlistUri) }
                    }
                } else {
                    val skipped = awaitRemoteCall { remote.playerApi.skipToIndex(playlistUri, pickedIndex) }
                    if (!skipped) {
                        awaitRemoteCall { remote.playerApi.play(playlistUri) }
                    }
                }
                return@launch
            }

            if (sharedAlbumId != null) {
                val albumUri = "spotify:album:$sharedAlbumId"
                val firstTrackUri = resolveSpotifyUri(picked)
                _snapshot.value = SpotifyPlaybackSnapshot(
                    trackUri = firstTrackUri,
                    song = picked,
                    isPlaying = true,
                    positionMs = 0L,
                    durationMs = (picked.duration.coerceAtLeast(0)) * 1000L,
                    playbackSpeed = 1f,
                    readAtMs = System.currentTimeMillis(),
                    shuffle = startShuffled,
                    repeatMode = _snapshot.value?.repeatMode ?: Player.REPEAT_MODE_OFF,
                    canSkipNext = true,
                    canSkipPrev = true,
                    queueTitle = currentQueueTitle,
                    upNext = following,
                )
                withContext(Dispatchers.Main) { LinkPlayer.connection?.pauseHere() }
                awaitRemoteCall { remote.playerApi.setShuffle(startShuffled) }
                val skipped = awaitRemoteCall { remote.playerApi.skipToIndex(albumUri, pickedIndex) }
                if (!skipped) {
                    awaitRemoteCall { remote.playerApi.play(albumUri) }
                }
                return@launch
            }

            val spotifyUri = resolveSpotifyUri(picked)
            if (spotifyUri == null) {
                TopToaster.error("No se encontró \"${picked.title}\" en Spotify")
                return@launch
            }

            // Publish optimistic snapshot immediately so Mochy's MiniPlayer & Full Player appear right away
            _snapshot.value = SpotifyPlaybackSnapshot(
                trackUri = spotifyUri,
                song = picked,
                isPlaying = true,
                positionMs = 0L,
                durationMs = (picked.duration.coerceAtLeast(0)) * 1000L,
                playbackSpeed = 1f,
                readAtMs = System.currentTimeMillis(),
                shuffle = false,
                repeatMode = _snapshot.value?.repeatMode ?: Player.REPEAT_MODE_OFF,
                canSkipNext = true,
                canSkipPrev = true,
                queueTitle = currentQueueTitle,
                upNext = following,
            )

            // Silence Mochy's local ExoPlayer so both players never overlap, then play & await before queueing
            withContext(Dispatchers.Main) { LinkPlayer.connection?.pauseHere() }
            awaitRemoteCall { remote.playerApi.setShuffle(false) }
            awaitRemoteCall { remote.playerApi.play(spotifyUri) }
            kotlinx.coroutines.delay(350L)

            // Queue upcoming songs sequentially (awaiting each IPC call so Spotify never drops them!)
            if (following.isNotEmpty()) {
                for (nextSong in following.take(MAX_SPOTIFY_API_QUEUE)) {
                    val nextUri = resolveSpotifyUri(nextSong) ?: continue
                    val activeRemote = appRemote?.takeIf { it.isConnected } ?: break
                    awaitRemoteCall { activeRemote.playerApi.queue(nextUri) }
                }
            } else {
                // Single track picked (e.g. from Search/Home): ask Spotify algorithm for next tracks automatically
                val seedTrackId = spotifyUri.removePrefix("spotify:track:")
                val recs = runCatching {
                    ServiceIntegrationBackend.recommendations(
                        serviceId = ServiceIds.SPOTIFY,
                        seedTracks = listOf(seedTrackId),
                        limit = MAX_SPOTIFY_API_QUEUE,
                    )
                }.getOrDefault(emptyList())
                if (recs.isNotEmpty()) {
                    val recMetas = recs.map(::integrationTrackToMetadata)
                    pendingUpNext = recMetas
                    _snapshot.update { it?.copy(upNext = recMetas) }
                    for (rec in recs.take(MAX_SPOTIFY_API_QUEUE)) {
                        val recUri = rec.sourceId
                            ?: rec.id?.let { "spotify:track:$it" }
                            ?: continue
                        cachePair(integrationTrackToMetadata(rec), recUri)
                        val activeRemote = appRemote?.takeIf { it.isConnected } ?: break
                        awaitRemoteCall { activeRemote.playerApi.queue(recUri) }
                    }
                }
            }
        }
        return true
    }

    fun playNext(items: List<MediaItem>): Boolean = enqueueItems(items, "En cola de Spotify")

    fun addToQueue(items: List<MediaItem>): Boolean = enqueueItems(items, "Añadido a la cola de Spotify")

    private fun enqueueItems(items: List<MediaItem>, toastPrefix: String): Boolean {
        if (!_enabled.value) return false
        val songs = items.mapNotNull { it.metadata }.filter { it.localUri == null }
        if (songs.isEmpty()) return false
        scope.launch(Dispatchers.IO) {
            val remote = connectAndAwait(showAuthView = false) ?: return@launch
            var queued = 0
            for (song in songs) {
                val uri = resolveSpotifyUri(song) ?: continue
                withContext(Dispatchers.Main) {
                    remote.playerApi.queue(uri)
                }
                queued++
            }
            if (queued > 0) {
                pendingUpNext = pendingUpNext + songs
                val first = songs.first()
                TopToaster.show(
                    text = if (queued == 1) "$toastPrefix: ${first.title}" else "$toastPrefix ($queued canciones)",
                    thumbnail = first.thumbnailUrl,
                )
            }
        }
        return true
    }

    fun playTrackDirect(song: MediaMetadata) {
        scope.launch(Dispatchers.IO) {
            val remote = connectAndAwait(showAuthView = true) ?: return@launch
            val uri = resolveSpotifyUri(song) ?: return@launch
            withContext(Dispatchers.Main) {
                LinkPlayer.connection?.pauseHere()
                remote.playerApi.play(uri)
            }
        }
    }

    fun togglePlayPause() {
        val current = _snapshot.value
        val now = System.currentTimeMillis()
        if (current?.isPlaying == true) {
            _snapshot.update { it?.copy(isPlaying = false, positionMs = it.positionAt(now), readAtMs = now) }
            runOnRemote { it.playerApi.pause() }
        } else {
            _snapshot.update { it?.copy(isPlaying = true, positionMs = it.positionAt(now), readAtMs = now) }
            runOnRemote { it.playerApi.resume() }
        }
    }

    fun play() {
        val now = System.currentTimeMillis()
        _snapshot.update { it?.copy(isPlaying = true, positionMs = it.positionAt(now), readAtMs = now) }
        runOnRemote { it.playerApi.resume() }
    }

    fun pause() {
        val now = System.currentTimeMillis()
        _snapshot.update { it?.copy(isPlaying = false, positionMs = it.positionAt(now), readAtMs = now) }
        runOnRemote { it.playerApi.pause() }
    }

    /** Pauses Spotify playback immediately (via App Remote + Web API fallback) and disconnects when Mochy is closed. */
    fun pauseAndDisconnect() {
        queueJob?.cancel()
        queueJob = null
        val remote = appRemote
        val shouldPause = _snapshot.value != null || remote?.isConnected == true
        if (shouldPause) {
            pauseViaWebApiAsync()
        }
        val runPauseNow: () -> Unit = {
            if (remote != null && remote.isConnected) {
                runCatching { remote.playerApi.pause() }
                // Wait briefly so the pause binder call is delivered to Spotify before disconnecting
                mainHandler.postDelayed({
                    runCatching { playerStateSub?.cancel() }
                    playerStateSub = null
                    runCatching { SpotifyAppRemote.disconnect(remote) }
                    appRemote = null
                    _snapshot.value = null
                    _connectionState.value = SpotifyConnectionState.Disconnected
                }, 350L)
            } else {
                disconnect()
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runPauseNow()
        } else {
            mainHandler.post(runPauseNow)
        }
    }

    private fun pauseViaWebApiAsync() {
        val modToken = (ServiceIntegrationBackend.module(ServiceIds.SPOTIFY) as? SpotifyModule)?.activeBearerToken()
        val token = oauthAccessToken?.takeIf { System.currentTimeMillis() < oauthExpiryMs } ?: modToken ?: return
        Thread {
            runCatching {
                val url = java.net.URL("https://api.spotify.com/v1/me/player/pause")
                val conn = (url.openConnection() as java.net.HttpURLConnection).apply {
                    requestMethod = "PUT"
                    connectTimeout = 4_000
                    readTimeout = 4_000
                    setRequestProperty("Authorization", "Bearer $token")
                    setRequestProperty("Content-Length", "0")
                    doOutput = true
                }
                try {
                    conn.outputStream.close()
                    Timber.tag(TAG).d("Web API pause on close -> HTTP %d", conn.responseCode)
                } finally {
                    conn.disconnect()
                }
            }
        }.start()
    }

    fun seekTo(positionMs: Long) {
        val clamped = positionMs.coerceAtLeast(0L)
        val now = System.currentTimeMillis()
        pendingSeekTargetMs = clamped
        seekLockUntilMs = now + 1_500L
        _snapshot.update { it?.copy(positionMs = clamped, readAtMs = now) }

        val remote = appRemote
        if (remote != null && remote.isConnected) {
            mainHandler.post {
                runCatching {
                    remote.playerApi.seekTo(clamped)
                        .setErrorCallback { err ->
                            Timber.tag(TAG).w(err, "AppRemote seekTo failed; trying Web API seek")
                            seekViaWebApi(clamped)
                        }
                }.onFailure {
                    seekViaWebApi(clamped)
                }
            }
        } else {
            seekViaWebApi(clamped)
        }
    }

    private fun seekViaWebApi(positionMs: Long) {
        scope.launch(Dispatchers.IO) {
            val modToken = (ServiceIntegrationBackend.module(ServiceIds.SPOTIFY) as? SpotifyModule)?.activeBearerToken()
            val token = oauthAccessToken?.takeIf { System.currentTimeMillis() < oauthExpiryMs } ?: modToken ?: return@launch
            runCatching {
                val url = java.net.URL("https://api.spotify.com/v1/me/player/seek?position_ms=$positionMs")
                val conn = (url.openConnection() as java.net.HttpURLConnection).apply {
                    requestMethod = "PUT"
                    connectTimeout = 6_000
                    readTimeout = 6_000
                    setRequestProperty("Authorization", "Bearer $token")
                    setRequestProperty("Content-Length", "0")
                    doOutput = true
                }
                try {
                    conn.outputStream.close()
                    Timber.tag(TAG).d("Web API seek(%d) -> HTTP %d", positionMs, conn.responseCode)
                } finally {
                    conn.disconnect()
                }
            }
        }
    }

    fun skipNext() {
        runOnRemote { it.playerApi.skipNext() }
    }

    fun skipPrevious() {
        runOnRemote { it.playerApi.skipPrevious() }
    }

    fun setShuffle(on: Boolean) {
        _snapshot.update { it?.copy(shuffle = on) }
        runOnRemote { it.playerApi.setShuffle(on) }
    }

    fun setRepeat(media3RepeatMode: Int) {
        val spotifyRepeat = when (media3RepeatMode) {
            Player.REPEAT_MODE_ONE -> Repeat.ONE
            Player.REPEAT_MODE_ALL -> Repeat.ALL
            else -> Repeat.OFF
        }
        _snapshot.update { it?.copy(repeatMode = media3RepeatMode) }
        runOnRemote { it.playerApi.setRepeat(spotifyRepeat) }
    }

    fun setTrackLiked(liked: Boolean) {
        val uri = _snapshot.value?.trackUri ?: return
        runOnRemote { remote ->
            if (liked) remote.userApi.addToLibrary(uri) else remote.userApi.removeFromLibrary(uri)
        }
    }

    private suspend fun <T> awaitRemoteCall(block: () -> CallResult<T>): Boolean =
        withTimeoutOrNull(4_000L) {
            suspendCancellableCoroutine { cont ->
                mainHandler.post {
                    try {
                        val call = block()
                        call.setResultCallback {
                            if (cont.isActive) cont.resume(true)
                        }
                        call.setErrorCallback { err ->
                            Timber.tag(TAG).w(err, "Spotify App Remote call failed")
                            if (cont.isActive) cont.resume(false)
                        }
                    } catch (e: Throwable) {
                        Timber.tag(TAG).w(e, "Exception executing Spotify App Remote call")
                        if (cont.isActive) cont.resume(false)
                    }
                }
            }
        } ?: false

    private fun runOnRemote(action: (SpotifyAppRemote) -> Unit) {
        val remote = appRemote
        if (remote != null && remote.isConnected) {
            mainHandler.post {
                runCatching { action(remote) }
                    .onFailure { Timber.tag(TAG).w(it, "Spotify remote command failed") }
            }
        } else if (_enabled.value) {
            scope.launch {
                val reconnected = connectAndAwait(showAuthView = false) ?: return@launch
                withContext(Dispatchers.Main) {
                    runCatching { action(reconnected) }
                }
            }
        }
    }

    // ---- Spotify Track URI resolution ----------------------------------------------------------

    suspend fun resolveSpotifyUri(song: MediaMetadata): String? {
        extractSpotifyTrackUri(song.id)?.let { uri ->
            cachePair(song, uri)
            return uri
        }
        songIdToSpotifyUri[song.id]?.let { uri ->
            uriToLocalMetadata[uri] = song
            return uri
        }
        // 1. Direct official Spotify Web API search using our OAuth token (fastest & most reliable)
        val directUri = searchTrackViaOfficialOAuth(song)
        if (directUri != null) {
            cachePair(song, directUri)
            return directUri
        }
        // 2. Fallback to built-in SpotifyModule matcher
        val link = ServiceLinkResolver.resolveLinkFor(ServiceIds.SPOTIFY, song)
        val uri = link?.let(::extractSpotifyTrackUri)
        if (uri != null) {
            cachePair(song, uri)
        }
        return uri
    }

    private fun searchTrackViaOfficialOAuth(song: MediaMetadata): String? {
        val modToken = (ServiceIntegrationBackend.module(ServiceIds.SPOTIFY) as? SpotifyModule)?.activeBearerToken()
        val token = oauthAccessToken?.takeIf { System.currentTimeMillis() < oauthExpiryMs } ?: modToken ?: return null

        val cleanTitle = cleanTitleForSearch(song.title)
        val leadArtist = song.artists.firstOrNull()?.name.orEmpty()
            .replace(Regex("""\s*-\s*Topic$""", RegexOption.IGNORE_CASE), "")
            .trim()
        val queries = listOfNotNull(
            "$cleanTitle $leadArtist".trim().takeIf { it.isNotBlank() },
            cleanTitle.takeIf { it.isNotBlank() && leadArtist.isNotBlank() },
        ).distinct()

        for (q in queries) {
            val encoded = java.net.URLEncoder.encode(q, "UTF-8")
            val url = java.net.URL("https://api.spotify.com/v1/search?q=$encoded&type=track&limit=5")
            val jsonText = runCatching {
                val conn = (url.openConnection() as java.net.HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 8_000
                    readTimeout = 8_000
                    setRequestProperty("Authorization", "Bearer $token")
                    setRequestProperty("Accept", "application/json")
                }
                try {
                    if (conn.responseCode in 200..299) {
                        conn.inputStream.bufferedReader().use { it.readText() }
                    } else {
                        Timber.tag(TAG).w("Spotify /v1/search returned HTTP %d for query=%s", conn.responseCode, q)
                        null
                    }
                } finally {
                    conn.disconnect()
                }
            }.getOrNull() ?: continue

            val root = runCatching { org.json.JSONObject(jsonText) }.getOrNull() ?: continue
            val items = root.optJSONObject("tracks")?.optJSONArray("items") ?: continue
            if (items.length() == 0) continue

            // Prefer item matching artist name if possible, otherwise take top Spotify search result
            var bestUri: String? = null
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                val uri = item.optString("uri").takeIf { it.startsWith("spotify:track:") } ?: continue
                if (bestUri == null) bestUri = uri
                if (leadArtist.isNotBlank()) {
                    val artistsArr = item.optJSONArray("artists")
                    val artistMatches = (0 until (artistsArr?.length() ?: 0)).any { idx ->
                        artistsArr?.optJSONObject(idx)?.optString("name")
                            ?.contains(leadArtist, ignoreCase = true) == true
                    }
                    if (artistMatches) return uri
                }
            }
            if (bestUri != null) return bestUri
        }
        return null
    }

    private fun integrationTrackToMetadata(track: IntegrationTrack): MediaMetadata {
        val trackId = track.id?.let { "svc:spotify:$it" } ?: "svc:spotify:${track.title.hashCode()}"
        val artistList = track.artist.split(",", "&")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { MediaMetadata.Artist(id = null, name = it) }
        return MediaMetadata(
            id = trackId,
            title = track.title,
            artists = artistList,
            duration = ((track.durationMs ?: 0L) / 1000L).toInt().coerceAtLeast(0),
            thumbnailUrl = track.artworkUrl,
            album = track.album?.takeIf { it.isNotBlank() }?.let { MediaMetadata.Album(id = "", title = it) },
        )
    }

    private fun cleanTitleForSearch(raw: String): String = raw
        .replace(Regex("""\s*[\[(][^)\]]*(?:official|audio|video|lyric|lyrics|visualizer|hd|4k|remaster|mv|clip)[^)\]]*[\])]""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\s*[\[(]\s*(?:feat\.?|ft\.?)\s+[^)\]]*[\])]""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\s{2,}"""), " ")
        .trim()
        .ifBlank { raw.trim() }

    private fun cachePair(song: MediaMetadata, uri: String) {
        songIdToSpotifyUri[song.id] = uri
        uriToLocalMetadata[uri] = song
    }

    companion object {
        private const val TAG = "SpotifyRemoteEngine"
        private const val PREFS_NAME = "spotify_remote_engine"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_CLIENT_ID = "client_id"
        private const val KEY_REDIRECT_URI = "redirect_uri"
        private const val KEY_OAUTH_TOKEN = "oauth_access_token"
        private const val KEY_OAUTH_EXPIRY_MS = "oauth_expiry_ms"
        const val DEFAULT_REDIRECT_URI = "mochyspotify://callback"
        private const val CONNECT_TIMEOUT_MS = 20_000L
        private const val MAX_PREQUEUE_TRACKS = 25
        private const val MAX_SPOTIFY_API_QUEUE = 15

        private val SPOTIFY_ALBUM_ID_REGEX = Regex(
            """(?:spotify:album:|svc:spotify:album:|open\.spotify\.com/(?:intl-[a-zA-Z-]+/)?album/)([A-Za-z0-9]{22})""",
            RegexOption.IGNORE_CASE,
        )

        fun extractSpotifyAlbumId(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            val trimmed = raw.trim()
            if (trimmed.matches(Regex("""^[A-Za-z0-9]{22}$"""))) return trimmed
            return SPOTIFY_ALBUM_ID_REGEX.find(trimmed)?.groupValues?.get(1)
        }

        private val SPOTIFY_TRACK_ID_REGEX = Regex(
            """(?:spotify:track:|svc:spotify:|open\.spotify\.com/(?:intl-[a-zA-Z-]+/)?track/)([A-Za-z0-9]{22})""",
            RegexOption.IGNORE_CASE,
        )

        private val SPOTIFY_ARTIST_ID_REGEX = Regex(
            """(?:spotify:artist:|svc:spotify:artist:|open\.spotify\.com/(?:intl-[a-zA-Z-]+/)?artist/)([A-Za-z0-9]{22})""",
            RegexOption.IGNORE_CASE,
        )

        fun extractSpotifyArtistId(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            val trimmed = raw.trim()
            if (trimmed.matches(Regex("""^[A-Za-z0-9]{22}$"""))) return trimmed
            return SPOTIFY_ARTIST_ID_REGEX.find(trimmed)?.groupValues?.get(1)
        }

        fun extractSpotifyTrackUri(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            val match = SPOTIFY_TRACK_ID_REGEX.find(raw) ?: return null
            return "spotify:track:${match.groupValues[1]}"
        }

        fun spotifyImageUrl(rawImageUri: String?): String? {
            if (rawImageUri.isNullOrBlank()) return null
            if (rawImageUri.startsWith("https://") || rawImageUri.startsWith("http://")) return rawImageUri
            val id = rawImageUri.removePrefix("spotify:image:").trim()
            return if (id.isNotEmpty()) "https://i.scdn.co/image/$id" else null
        }

        /** Computes the installed APK's signing certificate SHA-1 so the user can copy it directly into Spotify for Developers. */
        fun appSigningSha1(context: Context): String? = runCatching {
            val pm = context.packageManager
            val certBytes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val info = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
                val signingInfo = info.signingInfo ?: return null
                val signatures = if (signingInfo.hasMultipleSigners()) {
                    signingInfo.apkContentsSigners
                } else {
                    signingInfo.signingCertificateHistory
                }
                signatures?.firstOrNull()?.toByteArray()
            } else {
                @Suppress("DEPRECATION")
                val info = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
                @Suppress("DEPRECATION")
                info.signatures?.firstOrNull()?.toByteArray()
            } ?: return null

            MessageDigest.getInstance("SHA-1")
                .digest(certBytes)
                .joinToString(":") { "%02X".format(it) }
        }.getOrNull()
    }
}
