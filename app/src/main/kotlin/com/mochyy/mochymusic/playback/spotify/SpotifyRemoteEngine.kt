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

    private val tokenRefreshLock = Any()

    @Volatile
    private var oauthAccessToken: String? = prefs.getString(KEY_OAUTH_TOKEN, null)?.takeIf { it.isNotBlank() }
    @Volatile
    private var oauthRefreshToken: String? = prefs.getString(KEY_OAUTH_REFRESH_TOKEN, null)?.takeIf { it.isNotBlank() }
    @Volatile
    private var oauthExpiryMs: Long = prefs.getLong(KEY_OAUTH_EXPIRY_MS, 0L)

    private val _hasRefreshToken = MutableStateFlow(!oauthRefreshToken.isNullOrBlank())
    val hasRefreshToken: StateFlow<Boolean> = _hasRefreshToken.asStateFlow()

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

    // Isolated queue state owned exclusively by Mochy (never leaks into Spotify's own queue or recent plays)
    private val queueLock = Any()
    private var originalQueue: List<MediaMetadata> = emptyList()
    private var activeQueue: List<MediaMetadata> = emptyList()
    private var activeIndex: Int = -1
    private var localShuffleEnabled: Boolean = prefs.getBoolean(KEY_SHUFFLE_ENABLED, false)
    private var localRepeatMode: Int = Player.REPEAT_MODE_OFF
    private var expectedTrackUri: String? = null
    private var expectedTrackMeta: MediaMetadata? = null
    private var expectedStartedAtMs: Long = 0L
    private var observedExpectedTrack: Boolean = false
    private var maxObservedPositionMs: Long = 0L
    private var autoAdvancing: Boolean = false
    private var activePlayNonce: Long = 0L
    private var preResolveJob: Job? = null

    @Volatile
    private var cachedPhoneDeviceId: String? = null
    @Volatile
    private var currentQueueTitle: String? = "Spotify"

    init {
        // Restore or auto-refresh official Spotify OAuth token into the built-in SpotifyModule
        scope.launch(Dispatchers.IO) {
            val validTok = ensureValidOAuthTokenBlocking()
            if (!validTok.isNullOrBlank()) {
                val remSec = ((oauthExpiryMs - System.currentTimeMillis()) / 1000L).toInt().coerceAtLeast(300)
                syncTokenToSpotifyModule(validTok, remSec)
            } else {
                // Still register refresher on SpotifyModule once published
                attachRefresherToSpotifyModule()
            }
        }
        // Silently re-attach to the official Spotify app on startup if Spotify base mode is enabled
        if (_enabled.value && _clientId.value.isNotBlank() && isSpotifyInstalled()) {
            connect(showAuthView = false)
        }
    }

    @Volatile
    private var autoSyncTriggered = false

    private suspend fun attachRefresherToSpotifyModule(): SpotifyModule? {
        var mod = ServiceIntegrationBackend.module(ServiceIds.SPOTIFY) as? SpotifyModule
        if (mod == null) {
            kotlinx.coroutines.delay(1_200L)
            mod = ServiceIntegrationBackend.module(ServiceIds.SPOTIFY) as? SpotifyModule
        }
        mod?.oauthTokenRefresher = { ensureValidOAuthTokenBlocking() }
        return mod
    }

    private suspend fun syncTokenToSpotifyModule(token: String, expiresInSec: Int) {
        val mod = attachRefresherToSpotifyModule()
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

    /** Launches official Spotify OAuth Authorization Code + PKCE in Chrome Custom Tabs so we get a permanent refresh_token. */
    fun launchPkceAuthorization(activity: Activity, forceDialog: Boolean = false) {
        val id = _clientId.value.trim()
        if (id.isBlank()) {
            _connectionState.value = SpotifyConnectionState.Error(
                "Falta el Spotify Client ID. Configúralo en Ajustes > Spotify."
            )
            return
        }
        val redirect = _redirectUri.value.trim().ifBlank { DEFAULT_REDIRECT_URI }
        val verifierBytes = ByteArray(64).also { java.security.SecureRandom().nextBytes(it) }
        val verifier = android.util.Base64.encodeToString(
            verifierBytes,
            android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP,
        )
        val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
        val challenge = android.util.Base64.encodeToString(
            digest,
            android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP,
        )
        prefs.edit { putString(KEY_PKCE_VERIFIER, verifier) }

        val scopes = listOf(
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
        ).joinToString(" ")

        val authUriBuilder = android.net.Uri.parse("https://accounts.spotify.com/authorize").buildUpon()
            .appendQueryParameter("client_id", id)
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("redirect_uri", redirect)
            .appendQueryParameter("code_challenge_method", "S256")
            .appendQueryParameter("code_challenge", challenge)
            .appendQueryParameter("scope", scopes)
        if (forceDialog) {
            authUriBuilder.appendQueryParameter("show_dialog", "true")
        }
        val authUri = authUriBuilder.build()

        runCatching {
            androidx.browser.customtabs.CustomTabsIntent.Builder()
                .setShowTitle(true)
                .build()
                .launchUrl(activity, authUri)
        }.onFailure {
            runCatching {
                activity.startActivity(Intent(Intent.ACTION_VIEW, authUri))
            }.onFailure { err ->
                Timber.tag(TAG).e(err, "Failed to open Spotify PKCE browser")
                _connectionState.value = SpotifyConnectionState.Error("No se pudo abrir el navegador para autorizar Spotify.")
            }
        }
    }

    /** Exchanges the mochyspotify://callback?code=... PKCE authorization code for access_token + permanent refresh_token. */
    fun handlePkceCallback(uri: android.net.Uri, hostActivity: Activity? = null) {
        val error = uri.getQueryParameter("error")
        if (!error.isNullOrBlank()) {
            _connectionState.value = SpotifyConnectionState.Error("Autorización rechazada: $error")
            return
        }
        val code = uri.getQueryParameter("code")?.takeIf { it.isNotBlank() }
        if (code == null) {
            _connectionState.value = SpotifyConnectionState.Error(
                "No se recibió código de Spotify. Verifica que mochyspotify://callback esté guardado en Spotify Developers."
            )
            return
        }
        val verifier = prefs.getString(KEY_PKCE_VERIFIER, null)?.takeIf { it.isNotBlank() }
        if (verifier == null) {
            _connectionState.value = SpotifyConnectionState.Error("Sesión PKCE caducada. Toca 'Autorizar y conectar' de nuevo.")
            return
        }

        _connectionState.value = SpotifyConnectionState.Connecting
        scope.launch(Dispatchers.IO) {
            val clientIdVal = _clientId.value.trim()
            val redirect = _redirectUri.value.trim().ifBlank { DEFAULT_REDIRECT_URI }
            val form = listOf(
                "grant_type" to "authorization_code",
                "code" to code,
                "redirect_uri" to redirect,
                "client_id" to clientIdVal,
                "code_verifier" to verifier,
            ).joinToString("&") { (k, v) ->
                "${java.net.URLEncoder.encode(k, "UTF-8")}=${java.net.URLEncoder.encode(v, "UTF-8")}"
            }
            val tokenJson = postSpotifyTokenEndpoint(form)
            if (tokenJson == null) {
                _connectionState.value = SpotifyConnectionState.Error(
                    "No se pudo canjear el código PKCE con Spotify. Revisa Client ID y Redirect URI."
                )
                return@launch
            }
            val access = tokenJson.optString("access_token").takeIf { it.isNotBlank() }
            val refresh = tokenJson.optString("refresh_token").takeIf { it.isNotBlank() }
            val expiresIn = tokenJson.optInt("expires_in", 3600).coerceAtLeast(300)
            if (access == null) {
                _connectionState.value = SpotifyConnectionState.Error("Spotify no devolvió access_token.")
                return@launch
            }
            saveOAuthTokens(access, refresh, expiresIn)
            prefs.edit { remove(KEY_PKCE_VERIFIER) }
            syncTokenToSpotifyModule(access, expiresIn)
            Timber.tag(TAG).i("Spotify PKCE authorization succeeded (refresh_token=%s); connecting App Remote", refresh != null)
            TopToaster.show("Spotify autorizado con renovación automática")
            connect(showAuthView = true, hostActivity = hostActivity)
        }
    }

    private fun saveOAuthTokens(access: String, refresh: String?, expiresInSec: Int) {
        val expiry = System.currentTimeMillis() + expiresInSec.coerceAtLeast(300) * 1000L
        oauthAccessToken = access
        oauthExpiryMs = expiry
        if (!refresh.isNullOrBlank()) {
            oauthRefreshToken = refresh
            _hasRefreshToken.value = true
        }
        prefs.edit {
            putString(KEY_OAUTH_TOKEN, access)
            putLong(KEY_OAUTH_EXPIRY_MS, expiry)
            if (!refresh.isNullOrBlank()) {
                putString(KEY_OAUTH_REFRESH_TOKEN, refresh)
            }
        }
    }

    /** Returns a guaranteed-fresh Spotify OAuth access token, silently refreshing via PKCE refresh_token whenever near expiry. */
    fun ensureValidOAuthTokenBlocking(forceRefresh: Boolean = false): String? {
        val now = System.currentTimeMillis()
        val current = oauthAccessToken
        if (!forceRefresh && !current.isNullOrBlank() && now < oauthExpiryMs - 120_000L) {
            return current
        }
        synchronized(tokenRefreshLock) {
            val now2 = System.currentTimeMillis()
            val current2 = oauthAccessToken
            if (!forceRefresh && !current2.isNullOrBlank() && now2 < oauthExpiryMs - 120_000L) {
                return current2
            }
            val refresh = oauthRefreshToken?.takeIf { it.isNotBlank() } ?: return current2?.takeIf { now2 < oauthExpiryMs }
            val clientIdVal = _clientId.value.trim().takeIf { it.isNotBlank() } ?: return current2
            val form = listOf(
                "grant_type" to "refresh_token",
                "refresh_token" to refresh,
                "client_id" to clientIdVal,
            ).joinToString("&") { (k, v) ->
                "${java.net.URLEncoder.encode(k, "UTF-8")}=${java.net.URLEncoder.encode(v, "UTF-8")}"
            }
            val json = postSpotifyTokenEndpoint(form) ?: return current2?.takeIf { now2 < oauthExpiryMs }
            val newAccess = json.optString("access_token").takeIf { it.isNotBlank() } ?: return null
            val rotatedRefresh = json.optString("refresh_token").takeIf { it.isNotBlank() }
            val expiresIn = json.optInt("expires_in", 3600).coerceAtLeast(300)
            saveOAuthTokens(newAccess, rotatedRefresh, expiresIn)
            (ServiceIntegrationBackend.module(ServiceIds.SPOTIFY) as? SpotifyModule)
                ?.setOfficialOAuthToken(newAccess, expiresIn)
            Timber.tag(TAG).i("Silently refreshed Spotify OAuth token via PKCE (expiresIn=%ds)", expiresIn)
            return newAccess
        }
    }

    private fun postSpotifyTokenEndpoint(formBody: String): org.json.JSONObject? = runCatching {
        val url = java.net.URL("https://accounts.spotify.com/api/token")
        val conn = (url.openConnection() as java.net.HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 8_000
            readTimeout = 8_000
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            setRequestProperty("Accept", "application/json")
            doOutput = true
        }
        try {
            conn.outputStream.use { it.write(formBody.toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode in 200..299) {
                val text = conn.inputStream.bufferedReader().use { it.readText() }
                org.json.JSONObject(text)
            } else {
                val err = runCatching { conn.errorStream?.bufferedReader()?.use { it.readText() } }.getOrNull()
                Timber.tag(TAG).w("Spotify /api/token failed HTTP %d: %s", conn.responseCode, err)
                null
            }
        } finally {
            conn.disconnect()
        }
    }.getOrNull()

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
        val incomingPos = state.playbackPosition.coerceAtLeast(0L)
        val incomingDur = (track?.duration ?: 0L).coerceAtLeast(0L)

        var triggerPlayIndex: Int? = null
        var triggerPauseAtEnd = false
        var triggerPreResolveIdx: Int? = null
        var triggerPreResolveNonce: Long = 0L
        var resolvedLocalMeta: MediaMetadata? = null
        var snapshotShuffle = state.playbackOptions?.isShuffling == true
        var snapshotRepeat = when (state.playbackOptions?.repeatMode) {
            Repeat.ONE -> Player.REPEAT_MODE_ONE
            Repeat.ALL -> Player.REPEAT_MODE_ALL
            else -> Player.REPEAT_MODE_OFF
        }
        var snapshotCanNext = state.playbackRestrictions?.canSkipNext ?: true
        var snapshotCanPrev = state.playbackRestrictions?.canSkipPrev ?: true
        var snapshotUpNext: List<MediaMetadata> = emptyList()
        var shouldIgnoreState = false

        synchronized(queueLock) {
            val hasLocalQueue = activeQueue.isNotEmpty() && activeIndex in activeQueue.indices
            if (hasLocalQueue) {
                snapshotShuffle = localShuffleEnabled
                snapshotRepeat = localRepeatMode
                snapshotCanNext = canSkipNextLocked()
                snapshotCanPrev = canSkipPrevLocked()

                val curMeta = activeQueue[activeIndex]
                val curUri = expectedTrackUri ?: instantSpotifyUri(curMeta)
                resolvedLocalMeta = curMeta

                if (track != null) {
                    if (matchesSong(curMeta, curUri, track)) {
                        observedExpectedTrack = true
                        if (!track.uri.isNullOrBlank()) expectedTrackUri = track.uri
                        if (incomingPos > maxObservedPositionMs) maxObservedPositionMs = incomingPos

                        // Detect clean track end when Spotify pauses back at 0:00
                        val reachedEnd = state.isPaused &&
                            incomingDur > 5_000L &&
                            incomingPos <= 1_500L &&
                            maxObservedPositionMs >= incomingDur - 4_500L
                        if (reachedEnd && !autoAdvancing) {
                            autoAdvancing = true
                            val nextIdx = nextIndexLocked(manual = false)
                            if (nextIdx >= 0) {
                                triggerPlayIndex = nextIdx
                            } else {
                                triggerPauseAtEnd = true
                            }
                        }
                    } else if (!observedExpectedTrack && (now - expectedStartedAtMs) < SWITCH_GRACE_MS) {
                        // Still transitioning from the previous track to our newly requested track
                        shouldIgnoreState = true
                    } else {
                        // Track changed! Check whether Spotify seamlessly moved to our exact next/prev song
                        val nextIdx = nextIndexLocked(manual = false)
                        val nextMeta = nextIdx.takeIf { it >= 0 }?.let { activeQueue.getOrNull(it) }
                        val nextUri = nextMeta?.let(::instantSpotifyUri)
                        val prevIdx = prevIndexLocked()
                        val prevMeta = prevIdx.takeIf { it >= 0 && it != activeIndex }?.let { activeQueue.getOrNull(it) }
                        val prevUri = prevMeta?.let(::instantSpotifyUri)

                        when {
                            nextMeta != null && matchesSong(nextMeta, nextUri, track) -> {
                                activeIndex = nextIdx
                                expectedTrackMeta = nextMeta
                                expectedTrackUri = track.uri ?: nextUri
                                expectedStartedAtMs = now
                                observedExpectedTrack = true
                                maxObservedPositionMs = incomingPos
                                autoAdvancing = false
                                resolvedLocalMeta = nextMeta
                                triggerPreResolveIdx = nextIdx
                                triggerPreResolveNonce = activePlayNonce
                            }
                            prevMeta != null && matchesSong(prevMeta, prevUri, track) -> {
                                activeIndex = prevIdx
                                expectedTrackMeta = prevMeta
                                expectedTrackUri = track.uri ?: prevUri
                                expectedStartedAtMs = now
                                observedExpectedTrack = true
                                maxObservedPositionMs = incomingPos
                                autoAdvancing = false
                                resolvedLocalMeta = prevMeta
                                triggerPreResolveIdx = prevIdx
                                triggerPreResolveNonce = activePlayNonce
                            }
                            else -> {
                                // Rogue track (recent plays / library / old manual Spotify queue / autoplay) — enforce our isolated playlist!
                                shouldIgnoreState = true
                                if (!autoAdvancing) {
                                    autoAdvancing = true
                                    if (nextIdx >= 0) {
                                        Timber.tag(TAG).i("Enforcing isolated playlist: intercepting '%s' -> index %d", track.name, nextIdx)
                                        triggerPlayIndex = nextIdx
                                    } else {
                                        Timber.tag(TAG).i("Reached end of isolated playlist; stopping external track '%s'", track.name)
                                        triggerPauseAtEnd = true
                                    }
                                }
                            }
                        }
                    }
                }
                snapshotUpNext = upNextPreviewLocked()
                snapshotCanNext = canSkipNextLocked()
                snapshotCanPrev = canSkipPrevLocked()
            }
        }

        triggerPreResolveIdx?.let { preResolveUpcoming(it, triggerPreResolveNonce) }
        triggerPlayIndex?.let {
            playIndexInActiveQueue(it)
            return
        }
        if (triggerPauseAtEnd) {
            _snapshot.update { it?.copy(isPlaying = false, readAtMs = now) }
            runOnRemote { it.playerApi.pause() }
            return
        }
        if (shouldIgnoreState) return

        val metadata = track?.let { mapTrackToMetadata(it, resolvedLocalMeta) } ?: resolvedLocalMeta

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
            durationMs = incomingDur,
            playbackSpeed = state.playbackSpeed.takeIf { it > 0f } ?: 1f,
            readAtMs = now,
            shuffle = snapshotShuffle,
            repeatMode = snapshotRepeat,
            canSkipNext = snapshotCanNext,
            canSkipPrev = snapshotCanPrev,
            queueTitle = currentQueueTitle ?: track?.album?.name ?: "Spotify",
            upNext = snapshotUpNext,
        )
    }

    private fun mapTrackToMetadata(track: Track, preferredLocal: MediaMetadata? = null): MediaMetadata {
        val uri = track.uri.orEmpty()
        val cached = preferredLocal ?: uriToLocalMetadata[uri]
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

    // ---- Playback control (isolated Mochy queue) -----------------------------------------------

    /**
     * Intercepts queue playback when Spotify base mode is enabled.
     * Local files (localUri != null) return false so Mochy still plays them natively.
     */
    fun takeQueue(queue: Queue): Boolean {
        if (!_enabled.value) return false
        if (queue.preloadItem?.localUri != null) return false

        queueJob?.cancel()
        preResolveJob?.cancel()
        queueJob = scope.launch(Dispatchers.IO) {
            val listQueue = queue as? ListQueue
            val startShuffled = listQueue?.startShuffled == true
            val status = runCatching { queue.getInitialStatus() }.getOrNull()

            // For ListQueue we keep the unshuffled items as originalQueue so toggling Shuffle OFF restores exact order
            val rawSongs = if (listQueue != null) {
                listQueue.items.mapNotNull { it.metadata }
            } else {
                status?.items?.mapNotNull { it.metadata }.orEmpty()
            }
            val songs = rawSongs.ifEmpty { listOfNotNull(queue.preloadItem) }
            if (songs.isEmpty()) {
                TopToaster.error("No se pudo cargar la canción para Spotify")
                return@launch
            }

            val requestedIdx = if (startShuffled) 0 else (listQueue?.startIndex ?: status?.mediaItemIndex ?: 0)
            val safeIdx = requestedIdx.coerceIn(0, songs.size - 1)
            val pickedFirst = songs[safeIdx]

            if (pickedFirst.localUri != null) {
                withContext(Dispatchers.Main) {
                    LinkPlayer.connection?.service?.playQueue(queue)
                }
                return@launch
            }

            // Cache all instant svc:spotify:<id> URIs immediately (0ms, no network calls)
            songs.forEach { s ->
                extractSpotifyTrackUri(s.id)?.let { u -> cachePair(s, u) }
            }

            val initialActive: List<MediaMetadata>
            val initialIndex: Int
            val shouldShuffle: Boolean
            val previousShuffle = synchronized(queueLock) { localShuffleEnabled }
            shouldShuffle = when {
                listQueue?.disableShuffle == true -> false
                startShuffled -> true
                songs.size > 1 && previousShuffle -> true
                else -> false
            }

            if (shouldShuffle && songs.size > 1) {
                val explicitTrackPick = !startShuffled && safeIdx > 0
                if (explicitTrackPick) {
                    // User tapped a specific song while Shuffle is ON: start with that song, shuffle all others after it
                    val picked = songs[safeIdx]
                    val others = songs.filterIndexed { idx, _ -> idx != safeIdx }.shuffled()
                    initialActive = listOf(picked) + others
                    initialIndex = 0
                } else {
                    // User tapped Shuffle or Play (with Shuffle persistent ON): shuffle ALL songs & pick a truly random first song
                    initialActive = songs.shuffled()
                    initialIndex = 0
                }
            } else {
                initialActive = songs
                initialIndex = safeIdx
            }

            currentQueueTitle = listQueue?.title ?: status?.title ?: "Spotify"
            val nonce = synchronized(queueLock) {
                originalQueue = songs
                activeQueue = initialActive
                activeIndex = initialIndex
                localShuffleEnabled = shouldShuffle
                autoAdvancing = false
                ++activePlayNonce
            }
            prefs.edit { putBoolean(KEY_SHUFFLE_ENABLED, shouldShuffle) }

            playIndexInActiveQueueInternal(targetIndex = initialIndex, nonce = nonce)

            // Only fetch Spotify recommendations when playing a SINGLE song (e.g. Search/Home tap).
            // Playlists / Liked Songs / Albums (songs.size > 1) stay 100% isolated to ONLY their own tracks!
            if (songs.size == 1) {
                val seedUri = resolveSpotifyUri(songs.first()) ?: return@launch
                val seedTrackId = seedUri.removePrefix("spotify:track:")
                val recs = runCatching {
                    ServiceIntegrationBackend.recommendations(
                        serviceId = ServiceIds.SPOTIFY,
                        seedTracks = listOf(seedTrackId),
                        limit = 15,
                    )
                }.getOrDefault(emptyList())
                if (recs.isNotEmpty()) {
                    val recMetas = recs.map { rec ->
                        val meta = integrationTrackToMetadata(rec)
                        val recUri = rec.sourceId ?: rec.id?.let { "spotify:track:$it" }
                        if (recUri != null) cachePair(meta, recUri)
                        meta
                    }
                    val updatedUpNext = synchronized(queueLock) {
                        if (nonce != activePlayNonce) return@launch
                        originalQueue = originalQueue + recMetas
                        activeQueue = activeQueue + recMetas
                        upNextPreviewLocked()
                    }
                    _snapshot.update { it?.copy(upNext = updatedUpNext, canSkipNext = true) }
                }
            }
        }
        return true
    }

    private fun playIndexInActiveQueue(targetIndex: Int) {
        queueJob?.cancel()
        preResolveJob?.cancel()
        val nonce = synchronized(queueLock) {
            if (targetIndex !in activeQueue.indices) return
            activeIndex = targetIndex
            autoAdvancing = false
            ++activePlayNonce
        }
        queueJob = scope.launch(Dispatchers.IO) {
            playIndexInActiveQueueInternal(targetIndex = targetIndex, nonce = nonce)
        }
    }

    private suspend fun playIndexInActiveQueueInternal(targetIndex: Int, nonce: Long) {
        val targetSong: MediaMetadata
        val upNext: List<MediaMetadata>
        val shuffleOn: Boolean
        val repeatOn: Int
        val canNext: Boolean
        val canPrev: Boolean

        synchronized(queueLock) {
            if (nonce != activePlayNonce || targetIndex !in activeQueue.indices) return
            activeIndex = targetIndex
            targetSong = activeQueue[targetIndex]
            expectedTrackMeta = targetSong
            expectedTrackUri = instantSpotifyUri(targetSong)
            expectedStartedAtMs = System.currentTimeMillis()
            observedExpectedTrack = false
            maxObservedPositionMs = 0L
            autoAdvancing = false
            upNext = upNextPreviewLocked()
            shuffleOn = localShuffleEnabled
            repeatOn = localRepeatMode
            canNext = canSkipNextLocked()
            canPrev = canSkipPrevLocked()
        }

        // Publish optimistic snapshot immediately so Mochy's UI responds instantaneously
        _snapshot.value = SpotifyPlaybackSnapshot(
            trackUri = instantSpotifyUri(targetSong),
            song = targetSong,
            isPlaying = true,
            positionMs = 0L,
            durationMs = (targetSong.duration.coerceAtLeast(0)) * 1000L,
            playbackSpeed = 1f,
            readAtMs = System.currentTimeMillis(),
            shuffle = shuffleOn,
            repeatMode = repeatOn,
            canSkipNext = canNext,
            canSkipPrev = canPrev,
            queueTitle = currentQueueTitle ?: "Spotify",
            upNext = upNext,
        )

        val remote = connectAndAwait(showAuthView = true)
        if (remote == null) {
            TopToaster.error("No se pudo conectar con la app oficial de Spotify")
            return
        }

        val targetUri = resolveSpotifyUri(targetSong)
        if (targetUri == null) {
            TopToaster.error("No se encontró \"${targetSong.title}\" en Spotify")
            val fallbackNext = synchronized(queueLock) {
                if (nonce != activePlayNonce) -1 else nextIndexLocked(manual = true)
            }
            if (fallbackNext >= 0 && fallbackNext != targetIndex) {
                playIndexInActiveQueueInternal(targetIndex = fallbackNext, nonce = nonce)
            }
            return
        }

        val isolatedUris = synchronized(queueLock) {
            if (nonce != activePlayNonce) return
            expectedTrackUri = targetUri
            expectedStartedAtMs = System.currentTimeMillis()
            buildIsolatedUrisSliceLocked(targetIndex, targetUri)
        }

        withContext(Dispatchers.Main) { LinkPlayer.connection?.pauseHere() }
        // Keep Spotify's own shuffle & repeat OFF so Spotify NEVER overrides Mochy's isolated playlist order
        awaitRemoteCall { remote.playerApi.setShuffle(false) }
        awaitRemoteCall { remote.playerApi.setRepeat(Repeat.OFF) }

        // Premium isolated playback: push ONLY our exact playlist URIs slice to this phone via Web API
        // (so even with screen locked or Bluetooth headphones, Spotify skips directly inside our playlist with 0ms flash).
        // If Spotify was asleep on cold start, wake it immediately via App Remote and then push the full URIs batch seamlessly.
        val playedViaWebApi = if (isolatedUris.isNotEmpty()) {
            playUrisViaWebApi(isolatedUris)
        } else {
            false
        }
        if (!playedViaWebApi) {
            awaitRemoteCall { remote.playerApi.play(targetUri) }
            if (isolatedUris.size > 1 && activeOAuthToken() != null) {
                kotlinx.coroutines.delay(750L)
                val stillSameSong = synchronized(queueLock) { nonce == activePlayNonce }
                if (stillSameSong) {
                    cachedPhoneDeviceId = null
                    val currentPos = _snapshot.value?.positionAt(System.currentTimeMillis())?.coerceIn(0L, 4_000L) ?: 750L
                    playUrisViaWebApi(isolatedUris, positionMs = currentPos)
                }
            }
        }

        // Pre-resolve the next few upcoming songs in background so transitions are instant
        preResolveUpcoming(targetIndex, nonce)
    }

    private fun buildIsolatedUrisSliceLocked(startIndex: Int, startUri: String): List<String> {
        if (activeQueue.isEmpty()) return listOf(startUri)
        val out = ArrayList<String>(minOf(MAX_WEB_API_URIS, activeQueue.size))
        out.add(startUri)
        if (localRepeatMode == Player.REPEAT_MODE_ONE) {
            return out
        }
        var idx = startIndex + 1
        while (idx < activeQueue.size && out.size < MAX_WEB_API_URIS) {
            val uri = instantSpotifyUri(activeQueue[idx])
            if (uri != null) out.add(uri)
            idx++
        }
        if (localRepeatMode == Player.REPEAT_MODE_ALL && activeQueue.size > 1) {
            var wrapIdx = 0
            while (wrapIdx < startIndex && out.size < MAX_WEB_API_URIS) {
                val uri = instantSpotifyUri(activeQueue[wrapIdx])
                if (uri != null) out.add(uri)
                wrapIdx++
            }
        }
        return out
    }

    private fun preResolveUpcoming(fromIndex: Int, nonce: Long) {
        val upcoming = synchronized(queueLock) {
            if (nonce != activePlayNonce || activeQueue.isEmpty()) return
            (1..5).mapNotNull { offset ->
                activeQueue.getOrNull(fromIndex + offset)
            }
        }
        if (upcoming.isEmpty()) return
        preResolveJob?.cancel()
        preResolveJob = scope.launch(Dispatchers.IO) {
            for (song in upcoming) {
                if (synchronized(queueLock) { nonce != activePlayNonce }) break
                if (instantSpotifyUri(song) == null) {
                    resolveSpotifyUri(song)
                }
            }
        }
    }

    private fun activeOAuthToken(forceRefresh: Boolean = false): String? {
        ensureValidOAuthTokenBlocking(forceRefresh = forceRefresh)?.let { return it }
        return (ServiceIntegrationBackend.module(ServiceIds.SPOTIFY) as? SpotifyModule)?.activeBearerToken()
    }

    private fun findPhoneDeviceId(token: String): String? {
        cachedPhoneDeviceId?.let { return it }
        val jsonText = runCatching {
            val url = java.net.URL("https://api.spotify.com/v1/me/player/devices")
            val conn = (url.openConnection() as java.net.HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 2_500
                readTimeout = 3_000
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("Accept", "application/json")
            }
            try {
                if (conn.responseCode in 200..299) {
                    conn.inputStream.bufferedReader().use { it.readText() }
                } else null
            } finally {
                conn.disconnect()
            }
        }.getOrNull() ?: return null

        val devices = runCatching { org.json.JSONObject(jsonText).optJSONArray("devices") }.getOrNull() ?: return null
        var activeSmartphone: String? = null
        var modelMatch: String? = null
        var anySmartphone: String? = null
        val model = Build.MODEL.orEmpty()

        for (i in 0 until devices.length()) {
            val dev = devices.optJSONObject(i) ?: continue
            val id = dev.optString("id").takeIf { it.isNotBlank() } ?: continue
            val type = dev.optString("type")
            val name = dev.optString("name")
            val isActive = dev.optBoolean("is_active", false)
            if (isActive && type.equals("Smartphone", ignoreCase = true)) {
                activeSmartphone = id
                break
            }
            if (model.isNotBlank() && name.contains(model, ignoreCase = true)) {
                modelMatch = id
            }
            if (anySmartphone == null && type.equals("Smartphone", ignoreCase = true)) {
                anySmartphone = id
            }
        }
        val chosen = activeSmartphone ?: modelMatch ?: anySmartphone
        if (chosen != null) cachedPhoneDeviceId = chosen
        return chosen
    }

    private fun playUrisViaWebApi(uris: List<String>, positionMs: Long? = null, retryAuth: Boolean = true): Boolean {
        val token = activeOAuthToken() ?: return false
        val deviceId = findPhoneDeviceId(token) ?: return false
        val payload = org.json.JSONObject().put("uris", org.json.JSONArray(uris))
        if (positionMs != null && positionMs > 0L) {
            payload.put("position_ms", positionMs)
        }
        val body = payload.toString()
        val encodedDev = java.net.URLEncoder.encode(deviceId, "UTF-8")
        val code = runCatching {
            val url = java.net.URL("https://api.spotify.com/v1/me/player/play?device_id=$encodedDev")
            val conn = (url.openConnection() as java.net.HttpURLConnection).apply {
                requestMethod = "PUT"
                connectTimeout = 2_500
                readTimeout = 3_500
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("Content-Type", "application/json")
                doOutput = true
            }
            try {
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                conn.responseCode
            } finally {
                conn.disconnect()
            }
        }.getOrDefault(-1)

        Timber.tag(TAG).d("Web API play(%d uris, dev=%s) -> HTTP %d", uris.size, deviceId.take(6), code)
        if (code == 401 && retryAuth) {
            if (activeOAuthToken(forceRefresh = true) != null) {
                return playUrisViaWebApi(uris, positionMs, retryAuth = false)
            }
        }
        if (code == 404) {
            cachedPhoneDeviceId = null
        }
        return code in 200..299
    }

    private fun instantSpotifyUri(song: MediaMetadata): String? =
        extractSpotifyTrackUri(song.id) ?: songIdToSpotifyUri[song.id]

    private fun matchesSong(meta: MediaMetadata?, expectedUri: String?, incoming: Track): Boolean {
        val incUri = incoming.uri
        if (!expectedUri.isNullOrBlank() && !incUri.isNullOrBlank() && expectedUri == incUri) return true
        val expTitle = meta?.title?.trim().orEmpty()
        val incTitle = incoming.name?.trim().orEmpty()
        if (expTitle.isNotBlank() && incTitle.isNotBlank() && expTitle.equals(incTitle, ignoreCase = true)) {
            return true
        }
        return false
    }

    private fun upNextPreviewLocked(): List<MediaMetadata> {
        if (activeQueue.isEmpty() || activeIndex !in activeQueue.indices) return emptyList()
        return if (activeIndex + 1 < activeQueue.size) {
            activeQueue.subList(activeIndex + 1, minOf(activeQueue.size, activeIndex + 1 + MAX_UP_NEXT_PREVIEW)).toList()
        } else {
            emptyList()
        }
    }

    private fun nextIndexLocked(manual: Boolean): Int {
        if (activeQueue.isEmpty() || activeIndex !in activeQueue.indices) return -1
        if (!manual && localRepeatMode == Player.REPEAT_MODE_ONE) return activeIndex
        if (activeIndex + 1 < activeQueue.size) return activeIndex + 1
        if (localRepeatMode == Player.REPEAT_MODE_ALL) return 0
        return -1
    }

    private fun prevIndexLocked(): Int {
        if (activeQueue.isEmpty() || activeIndex !in activeQueue.indices) return -1
        if (activeIndex > 0) return activeIndex - 1
        if (localRepeatMode == Player.REPEAT_MODE_ALL) return activeQueue.size - 1
        return 0
    }

    private fun canSkipNextLocked(): Boolean {
        if (activeQueue.isEmpty()) return true
        return localRepeatMode == Player.REPEAT_MODE_ALL ||
            localRepeatMode == Player.REPEAT_MODE_ONE ||
            activeIndex + 1 < activeQueue.size
    }

    private fun canSkipPrevLocked(): Boolean = true

    fun playNext(items: List<MediaItem>): Boolean = insertIntoLocalQueue(items, atNext = true, toastPrefix = "A continuación")

    fun addToQueue(items: List<MediaItem>): Boolean = insertIntoLocalQueue(items, atNext = false, toastPrefix = "Añadido a la cola")

    private fun insertIntoLocalQueue(items: List<MediaItem>, atNext: Boolean, toastPrefix: String): Boolean {
        if (!_enabled.value) return false
        val songs = items.mapNotNull { it.metadata }.filter { it.localUri == null }
        if (songs.isEmpty()) return false
        songs.forEach { s -> extractSpotifyTrackUri(s.id)?.let { cachePair(s, it) } }

        val updated = synchronized(queueLock) {
            if (activeQueue.isEmpty() || activeIndex !in activeQueue.indices) {
                false
            } else {
                val mutableActive = activeQueue.toMutableList()
                val insertAt = if (atNext) (activeIndex + 1).coerceAtMost(mutableActive.size) else mutableActive.size
                mutableActive.addAll(insertAt, songs)
                activeQueue = mutableActive
                originalQueue = originalQueue + songs
                true
            }
        }
        if (!updated) {
            // No active queue yet: start playing these items directly
            return takeQueue(ListQueue(title = songs.first().title, items = items))
        }
        val newUpNext = synchronized(queueLock) { upNextPreviewLocked() }
        val canNext = synchronized(queueLock) { canSkipNextLocked() }
        _snapshot.update { it?.copy(upNext = newUpNext, canSkipNext = canNext) }
        val first = songs.first()
        TopToaster.show(
            text = if (songs.size == 1) "$toastPrefix: ${first.title}" else "$toastPrefix (${songs.size} canciones)",
            thumbnail = first.thumbnailUrl,
        )
        return true
    }

    /** Jumps to a track inside Mochy's isolated queue by offset from the current song (0 = current, 1 = first upNext, etc.). */
    fun playAtQueueOffset(offset: Int) {
        val targetIndex = synchronized(queueLock) {
            val candidate = activeIndex + offset
            if (activeQueue.isNotEmpty() && candidate in activeQueue.indices) candidate else -1
        }
        if (targetIndex >= 0) {
            playIndexInActiveQueue(targetIndex)
        }
    }

    /** Removes tracks from Mochy's isolated queue by offset (offset > 0). */
    fun removeQueueOffsets(offsets: Collection<Int>) {
        if (offsets.isEmpty()) return
        val newUpNext: List<MediaMetadata>
        val canNext: Boolean
        synchronized(queueLock) {
            if (activeQueue.isEmpty() || activeIndex !in activeQueue.indices) return
            val indicesToRemove = offsets.map { activeIndex + it }
                .filter { it > activeIndex && it in activeQueue.indices }
                .toSet()
            if (indicesToRemove.isEmpty()) return
            activeQueue = activeQueue.filterIndexed { idx, _ -> idx !in indicesToRemove }
            newUpNext = upNextPreviewLocked()
            canNext = canSkipNextLocked()
        }
        _snapshot.update { it?.copy(upNext = newUpNext, canSkipNext = canNext) }
    }

    /** Moves a queued track (offset > 1) directly to next (offset == 1). */
    fun moveQueueOffsetNext(offset: Int) {
        if (offset <= 1) return
        val newUpNext: List<MediaMetadata>
        synchronized(queueLock) {
            val from = activeIndex + offset
            if (activeQueue.isEmpty() || from !in activeQueue.indices) return
            val mutable = activeQueue.toMutableList()
            val item = mutable.removeAt(from)
            mutable.add((activeIndex + 1).coerceAtMost(mutable.size), item)
            activeQueue = mutable
            newUpNext = upNextPreviewLocked()
        }
        _snapshot.update { it?.copy(upNext = newUpNext) }
    }

    /** Reorders a track inside Mochy's isolated queue by dragging [fromOffset] right after [afterOffset]. */
    fun moveQueueOffset(fromOffset: Int, afterOffset: Int) {
        if (fromOffset <= 0 || fromOffset == afterOffset) return
        val newUpNext: List<MediaMetadata>
        synchronized(queueLock) {
            val from = activeIndex + fromOffset
            val after = activeIndex + afterOffset
            if (activeQueue.isEmpty() || from !in activeQueue.indices || after !in activeQueue.indices) return
            val mutable = activeQueue.toMutableList()
            val item = mutable.removeAt(from)
            val target = (if (from < after) after else after + 1).coerceIn(activeIndex + 1, mutable.size)
            mutable.add(target, item)
            activeQueue = mutable
            newUpNext = upNextPreviewLocked()
        }
        _snapshot.update { it?.copy(upNext = newUpNext) }
    }

    fun playTrackDirect(song: MediaMetadata) {
        val foundIdx = synchronized(queueLock) {
            activeQueue.indexOfFirst { it.id == song.id }
        }
        if (foundIdx >= 0) {
            playIndexInActiveQueue(foundIdx)
            return
        }
        queueJob?.cancel()
        queueJob = scope.launch(Dispatchers.IO) {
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
        preResolveJob?.cancel()
        preResolveJob = null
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
        Thread {
            val token = activeOAuthToken() ?: return@Thread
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
            val token = activeOAuthToken() ?: return@launch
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
        val nextIdx: Int
        val hasLocalQueue: Boolean
        synchronized(queueLock) {
            hasLocalQueue = activeQueue.isNotEmpty() && activeIndex in activeQueue.indices
            nextIdx = if (hasLocalQueue) nextIndexLocked(manual = true) else -1
        }
        if (hasLocalQueue) {
            if (nextIdx >= 0) {
                playIndexInActiveQueue(nextIdx)
            } else {
                // End of isolated playlist: pause cleanly instead of jumping into Spotify's unrelated tracks
                pause()
            }
            return
        }
        runOnRemote { it.playerApi.skipNext() }
    }

    fun skipPrevious() {
        val prevIdx: Int
        val hasLocalQueue: Boolean
        synchronized(queueLock) {
            hasLocalQueue = activeQueue.isNotEmpty() && activeIndex in activeQueue.indices
            prevIdx = if (hasLocalQueue) prevIndexLocked() else -1
        }
        if (hasLocalQueue && prevIdx >= 0) {
            playIndexInActiveQueue(prevIdx)
            return
        }
        runOnRemote { it.playerApi.skipPrevious() }
    }

    fun setShuffle(on: Boolean) {
        val hasLocalQueue: Boolean
        val newUpNext: List<MediaMetadata>
        val canNext: Boolean
        synchronized(queueLock) {
            localShuffleEnabled = on
            hasLocalQueue = activeQueue.isNotEmpty() && activeIndex in activeQueue.indices
            if (hasLocalQueue && originalQueue.size > 1) {
                val current = activeQueue[activeIndex]
                if (on) {
                    var removedCurrent = false
                    val others = originalQueue.filter { song ->
                        if (!removedCurrent && song.id == current.id) {
                            removedCurrent = true
                            false
                        } else {
                            true
                        }
                    }
                    activeQueue = listOf(current) + others.shuffled()
                    activeIndex = 0
                } else {
                    activeQueue = originalQueue
                    activeIndex = originalQueue.indexOfFirst { it.id == current.id }.coerceAtLeast(0)
                }
            }
            newUpNext = upNextPreviewLocked()
            canNext = canSkipNextLocked()
        }
        if (hasLocalQueue) {
            prefs.edit { putBoolean(KEY_SHUFFLE_ENABLED, on) }
            _snapshot.update { it?.copy(shuffle = on, upNext = newUpNext, canSkipNext = canNext) }
            // Keep Spotify's own shuffle OFF so it never double-shuffles or pulls external songs
            runOnRemote { it.playerApi.setShuffle(false) }
        } else {
            prefs.edit { putBoolean(KEY_SHUFFLE_ENABLED, on) }
            _snapshot.update { it?.copy(shuffle = on) }
            runOnRemote { it.playerApi.setShuffle(on) }
        }
    }

    fun setRepeat(media3RepeatMode: Int) {
        val hasLocalQueue: Boolean
        val canNext: Boolean
        synchronized(queueLock) {
            localRepeatMode = media3RepeatMode
            hasLocalQueue = activeQueue.isNotEmpty() && activeIndex in activeQueue.indices
            canNext = canSkipNextLocked()
        }
        if (hasLocalQueue) {
            _snapshot.update { it?.copy(repeatMode = media3RepeatMode, canSkipNext = canNext) }
            runOnRemote { it.playerApi.setRepeat(Repeat.OFF) }
        } else {
            val spotifyRepeat = when (media3RepeatMode) {
                Player.REPEAT_MODE_ONE -> Repeat.ONE
                Player.REPEAT_MODE_ALL -> Repeat.ALL
                else -> Repeat.OFF
            }
            _snapshot.update { it?.copy(repeatMode = media3RepeatMode) }
            runOnRemote { it.playerApi.setRepeat(spotifyRepeat) }
        }
    }

    fun setTrackLiked(liked: Boolean) {
        val uri = _snapshot.value?.trackUri ?: return
        val trackId = uri.removePrefix("spotify:track:").takeIf { it.length == 22 }
        val remote = appRemote
        if (remote != null && remote.isConnected) {
            mainHandler.post {
                runCatching {
                    val call = if (liked) remote.userApi.addToLibrary(uri) else remote.userApi.removeFromLibrary(uri)
                    call.setErrorCallback {
                        if (trackId != null) {
                            scope.launch(Dispatchers.IO) {
                                (ServiceIntegrationBackend.module(ServiceIds.SPOTIFY) as? SpotifyModule)?.setTrackLiked(trackId, liked)
                            }
                        }
                    }
                }
            }
        } else if (trackId != null) {
            scope.launch(Dispatchers.IO) {
                (ServiceIntegrationBackend.module(ServiceIds.SPOTIFY) as? SpotifyModule)?.setTrackLiked(trackId, liked)
            }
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
        val token = activeOAuthToken() ?: return null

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
        private const val KEY_OAUTH_REFRESH_TOKEN = "oauth_refresh_token"
        private const val KEY_OAUTH_EXPIRY_MS = "oauth_expiry_ms"
        private const val KEY_PKCE_VERIFIER = "pkce_code_verifier"
        private const val KEY_SHUFFLE_ENABLED = "shuffle_enabled"
        const val DEFAULT_REDIRECT_URI = "mochyspotify://callback"
        private const val CONNECT_TIMEOUT_MS = 20_000L
        private const val SWITCH_GRACE_MS = 4_500L
        private const val MAX_UP_NEXT_PREVIEW = 50
        private const val MAX_WEB_API_URIS = 80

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
