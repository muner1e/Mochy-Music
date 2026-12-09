package com.mochyy.mochymusic.module.spotify

import com.mochyy.mochymusic.module.AccountState
import com.mochyy.mochymusic.module.CatalogTrack
import com.mochyy.mochymusic.module.HttpRequest
import com.mochyy.mochymusic.module.HttpResponse
import com.mochyy.mochymusic.module.IntegrationAlbum
import com.mochyy.mochymusic.module.IntegrationArtist
import com.mochyy.mochymusic.module.IntegrationCapability
import com.mochyy.mochymusic.module.IntegrationCategory
import com.mochyy.mochymusic.module.IntegrationHistoryEntry
import com.mochyy.mochymusic.module.IntegrationPlaylist
import com.mochyy.mochymusic.module.IntegrationProfile
import com.mochyy.mochymusic.module.IntegrationSearchResult
import com.mochyy.mochymusic.module.IntegrationShelf
import com.mochyy.mochymusic.module.IntegrationTopStats
import com.mochyy.mochymusic.module.IntegrationTrack
import com.mochyy.mochymusic.module.ModuleFeature
import com.mochyy.mochymusic.module.ModuleHost
import com.mochyy.mochymusic.module.ModuleIdentity
import com.mochyy.mochymusic.module.ModuleInfo
import com.mochyy.mochymusic.module.ResolvedLinkResult
import com.mochyy.mochymusic.module.ServiceHeaders
import com.mochyy.mochymusic.module.ServiceIds
import com.mochyy.mochymusic.module.ServiceIntegrationModule
import com.mochyy.mochymusic.module.SignInSpec
import com.mochyy.mochymusic.module.TrackMatcher
import com.mochyy.mochymusic.module.TrackQuery
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.net.URLEncoder
import java.time.Instant
import java.time.OffsetDateTime
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** spotify for importing: your playlists, liked songs and albums, spotify links both ways, and canvas through your session */
class SpotifyModule : ServiceIntegrationModule, ModuleIdentity {

    override val info = ModuleInfo(
        id = Id,
        name = "Spotify",
        version = "4.0",
        description = "Spotify Home, Search, Radio/Algorithm, Library Sync, Canvas, and Spotify Premium Playback",
    )

    override val adds: Set<ModuleFeature> = setOf(ModuleFeature.Integration, ModuleFeature.AudioSource)

    override val category: String = "integrations"

    override val flairs: List<String> = listOf("Home", "Search", "Radio", "Sync", "Canvas")

    override val integrationCapabilities: Set<IntegrationCapability> = setOf(
        IntegrationCapability.Playlists,
        IntegrationCapability.Albums,
        IntegrationCapability.LikedSongs,
        IntegrationCapability.History,
        IntegrationCapability.LinkCopy,
        IntegrationCapability.LinkResolve,
        IntegrationCapability.Canvas,
        IntegrationCapability.Search,
        IntegrationCapability.Recommendations,
        IntegrationCapability.TopStats,
        IntegrationCapability.MadeForYou,
        IntegrationCapability.Radio,
        IntegrationCapability.WriteLibrary,
        IntegrationCapability.WritePlaylists,
    )

    override val signIn = SignInSpec(
        startUrl = "https://accounts.spotify.com/login?continue=https%3A%2F%2Fopen.spotify.com%2F",
        origins = listOf(
            "https://accounts.spotify.com",
            "https://open.spotify.com",
            "https://www.spotify.com",
            "https://spotify.com",
            "https://challenge.spotify.com",
            "https://api.spotify.com",
            "https://api-partner.spotify.com",
        ),
        sessionOrigins = setOf("https://open.spotify.com"),
        desktopSite = false,
        title = "Sign in to Spotify",
        subtitle = "Import playlists and use canvas",
    )

    private lateinit var host: ModuleHost
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val anonymousTokens = ConcurrentHashMap.newKeySet<String>()
    private val pathfinderQueries = ConcurrentHashMap<String, SavedQuery>()
    private val matchCache = ConcurrentHashMap<String, CatalogTrack>()
    private val missCache = ConcurrentHashMap<String, Long>()
    @Volatile private var cachedAnonToken: String? = null
    @Volatile private var cachedAnonExpiryMs: Long = 0L

    @Serializable
    internal data class SavedQuery(
        val name: String,
        val hash: String,
        val url: String = "https://api-partner.spotify.com/pathfinder/v2/query",
        val post: Boolean = true,
        val guessed: Boolean = false,
    )

    override fun attach(host: ModuleHost) {
        this.host = host
        loadSavedQueries()
    }

    // ---- persisted encrypted credentials -------------------------------------------------------

    private var accessToken: String?
        get() = host.storage.get(KeyAccessToken)
        set(value) = host.storage.set(KeyAccessToken, value)

    private var spDc: String?
        get() = host.storage.get(KeySpDc)
        set(value) = host.storage.set(KeySpDc, value)

    private var clientToken: String?
        get() = host.storage.get(KeyClientToken)
        set(value) = host.storage.set(KeyClientToken, value)

    private var clientId: String?
        get() = host.storage.get(KeyClientId)
        set(value) = host.storage.set(KeyClientId, value)

    private var clientVersion: String?
        get() = host.storage.get(KeyClientVersion)
        set(value) = host.storage.set(KeyClientVersion, value)

    private var appPlatform: String?
        get() = host.storage.get(KeyAppPlatform)
        set(value) = host.storage.set(KeyAppPlatform, value)

    private var appVersion: String?
        get() = host.storage.get(KeyAppVersion)
        set(value) = host.storage.set(KeyAppVersion, value)

    private var tokenVerified: Boolean
        get() = host.storage.get(KeyVerified) == "1"
        set(value) = host.storage.set(KeyVerified, if (value) "1" else null)

    /** Optional callback registered by SpotifyRemoteEngine to silently refresh PKCE OAuth tokens when expired. */
    @Volatile
    var oauthTokenRefresher: (() -> String?)? = null

    /** Injects the official Spotify OAuth access token obtained from Spotify Auth SDK / PKCE so one login powers everything. */
    fun setOfficialOAuthToken(token: String, expiresInSec: Int = 3600) {
        val cleaned = token.trim()
        if (cleaned.length < 20) return
        accessToken = cleaned
        anonymousTokens.remove(cleaned)
        host.storage.set(KeyOAuthExpiryMs, (System.currentTimeMillis() + expiresInSec.coerceAtLeast(300) * 1000L).toString())
        host.storage.set(KeyExpired, null)
        if (host.storage.get(KeyAccountLabel).isNullOrBlank()) {
            host.storage.set(KeyAccountLabel, "Spotify Premium")
        }
        tokenVerified = true
        missCache.clear()
    }

    /** Returns the currently stored bearer token if present (used by SpotifyRemoteEngine for direct API lookups). */
    fun activeBearerToken(): String? = ensureToken()

    override fun accountState(): AccountState = when {
        accessToken == null && spDc == null -> AccountState.SignedOut
        host.storage.get(KeyExpired) != null -> AccountState.Expired(host.storage.get(KeyExpired)!!)
        else -> AccountState.SignedIn(host.storage.get(KeyAccountLabel) ?: "Signed in")
    }

    override fun profile(): IntegrationProfile? {
        if (accountState() !is AccountState.SignedIn) return null
        return IntegrationProfile(
            displayName = host.storage.get(KeyProfileName),
            handle = host.storage.get(KeyProfileHandle),
            avatarUrl = host.storage.get(KeyProfileAvatar),
            region = host.storage.get(KeyProfileRegion),
            planLabel = host.storage.get(KeyProfilePlan),
            profileUrl = host.storage.get(KeyProfileUrl),
        )
    }

    override fun onSignInHeader(name: String, value: String, url: String): Boolean {
        val trimmed = value.trim()
        when (name.trim().lowercase()) {
            "authorization" -> {
                if (!trimmed.startsWith("Bearer ", ignoreCase = true)) return false
                val token = trimmed.substring(7).trim()
                if (token.length < 20 || token in anonymousTokens) return false
                accessToken = token
                host.storage.set(KeyExpired, null)
            }
            "client-token" -> if (trimmed.isNotBlank()) clientToken = trimmed
            "app-platform" -> if (trimmed.isNotBlank()) appPlatform = trimmed
            "spotify-app-version" -> if (trimmed.isNotBlank()) appVersion = trimmed
            HeaderSpotifyCookie -> {
                if (trimmed.length >= 16) {
                    spDc = trimmed
                    host.storage.set(KeyExpired, null)
                }
            }
            HeaderSpotifyToken -> {
                val obj = parseObj(trimmed) ?: return false
                obj.str("clientId")?.takeIf { it.isNotBlank() }?.let { clientId = it }
                obj.str("clientVersion")?.takeIf { it.isNotBlank() }?.let { clientVersion = it }
                val tok = obj.str("token")?.trim()?.takeIf { it.length >= 20 }
                val anon = (obj["anonymous"] as? JsonPrimitive)?.booleanOrNull
                if (tok != null) {
                    if (anon == true) {
                        anonymousTokens += tok
                        if (accessToken == tok) accessToken = null
                        return false
                    }
                    anonymousTokens.remove(tok)
                    accessToken = tok
                    host.storage.set(KeyExpired, null)
                    if (anon == false) tokenVerified = true
                }
            }
            HeaderWebPlayerQuery -> {
                val obj = parseObj(trimmed) ?: return false
                val qName = obj.str("name") ?: return false
                val hash = obj.str("hash") ?: return false
                val qUrl = obj.str("url")?.takeIf { it.startsWith("https://") }
                    ?: "https://api-partner.spotify.com/pathfinder/v2/query"
                val post = (obj["post"] as? JsonPrimitive)?.booleanOrNull ?: true
                val guessed = (obj["guessed"] as? JsonPrimitive)?.booleanOrNull ?: false
                val existing = pathfinderQueries[qName]
                if (existing == null || (existing.guessed && !guessed)) {
                    pathfinderQueries[qName] = SavedQuery(qName, hash, qUrl, post, guessed)
                    persistSavedQueries()
                }
            }
        }
        return (tokenVerified && accessToken != null) || (spDc != null && accessToken != null)
    }

    override suspend fun verifyAccount(): AccountState {
        if (accessToken == null && spDc == null) return AccountState.SignedOut
        if (accessToken == null) refreshAccessTokenFromCookie()

        var me = webApiGet("$ApiBase/me", retryRefresh = true)
        if (me != null && me.ok) {
            val obj = parseObj(me.text)
            val id = obj?.str("id")
            if (id != null) {
                val displayName = obj.str("display_name")?.takeIf { it.isNotBlank() } ?: id
                val avatar = largestImage(obj["images"] as? JsonArray)
                val region = obj.str("country")?.uppercase()
                val plan = obj.str("product")?.replaceFirstChar { it.uppercase() }
                val profileUrl = obj.obj("external_urls")?.str("spotify") ?: "https://open.spotify.com/user/$id"
                saveProfile(displayName, id, avatar, region, plan, profileUrl)
                return AccountState.SignedIn(formatAccountLabel(displayName, region, plan))
            }
        }

        // fallback: Pathfinder profileAttributes when Web API /me is restricted on web tokens
        val pfProfile = queryPathfinderProfile()
        if (pfProfile != null) {
            saveProfile(
                displayName = pfProfile.displayName ?: "Spotify",
                handle = pfProfile.handle,
                avatar = pfProfile.avatarUrl,
                region = pfProfile.region,
                plan = pfProfile.planLabel,
                profileUrl = pfProfile.profileUrl,
            )
            return AccountState.SignedIn(formatAccountLabel(pfProfile.displayName ?: "Spotify", pfProfile.region, pfProfile.planLabel))
        }

        // final check: try Pathfinder libraryV* to verify session is genuinely signed in
        val libQuery = bestLibraryQuery()
        if (libQuery != null) {
            val page = runPathfinder(libQuery, defaultLibraryVariables(offset = 0, limit = 1))
            if (page?.path("data", "me") is JsonObject) {
                val label = host.storage.get(KeyAccountLabel) ?: "Signed in"
                host.storage.set(KeyAccountLabel, label)
                host.storage.set(KeyExpired, null)
                tokenVerified = true
                return AccountState.SignedIn(label)
            }
        }

        if (me?.code == 401 || me?.code == 403) {
            host.storage.set(KeyExpired, "Spotify signed this session out")
            return AccountState.Expired("Spotify signed this session out")
        }
        return if (tokenVerified && (accessToken != null || spDc != null)) {
            AccountState.SignedIn(host.storage.get(KeyAccountLabel) ?: "Signed in")
        } else {
            AccountState.Expired("Spotify didn't confirm sign-in")
        }
    }

    override fun signOut() {
        AllStorageKeys.forEach { host.storage.set(it, null) }
        anonymousTokens.clear()
        pathfinderQueries.clear()
        matchCache.clear()
        missCache.clear()
    }

    override fun trimMemory() {
        cachedAnonToken = null
        cachedAnonExpiryMs = 0L
        anonymousTokens.clear()
        matchCache.clear()
        missCache.clear()
    }

    private fun matchCatalogTrack(query: TrackQuery, market: String): CatalogTrack? {
        val cacheKey = "${query.isrc.orEmpty()}|${query.title.lowercase()}|${query.artists.joinToString(",").lowercase()}|$market"
        matchCache[cacheKey]?.let { return it }
        missCache[cacheKey]?.let { if (System.currentTimeMillis() - it < MissTtlMs) return null }

        val candidates = mutableListOf<CatalogTrack>()
        // 1. Exact ISRC lookup when available
        val isrc = query.isrc?.trim()?.takeIf { it.length >= 10 }
        if (isrc != null) {
            val isrcRes = webApiGetJson("$ApiBase/search?q=${enc("isrc:$isrc")}&type=track&limit=5&market=$market")
            (isrcRes?.path("tracks", "items") as? JsonArray).orEmpty().forEach { elem ->
                (elem as? JsonObject)?.toCatalogTrack()?.let { candidates += it }
            }
        }
        // 2. Title + lead artist search (clean YouTube-style suffixes first)
        if (candidates.isEmpty()) {
            val leadArtist = query.artists.firstOrNull().orEmpty()
                .replace(Regex("""\s*-\s*Topic$""", RegexOption.IGNORE_CASE), "")
                .trim()
            val cleanTitle = cleanTrackTitle(query.title)
            val q = "$cleanTitle $leadArtist".trim()
            val searchRes = webApiGetJson("$ApiBase/search?q=${enc(q)}&type=track&limit=10&market=$market")
            (searchRes?.path("tracks", "items") as? JsonArray).orEmpty().forEach { elem ->
                (elem as? JsonObject)?.toCatalogTrack()?.let { candidates += it }
            }
            if (candidates.isEmpty() && cleanTitle.isNotBlank()) {
                val titleOnly = webApiGetJson("$ApiBase/search?q=${enc(cleanTitle)}&type=track&limit=8&market=$market")
                (titleOnly?.path("tracks", "items") as? JsonArray).orEmpty().forEach { elem ->
                    (elem as? JsonObject)?.toCatalogTrack()?.let { candidates += it }
                }
            }
        }

        val cleanQuery = query.copy(title = cleanTrackTitle(query.title))
        val best = candidates.maxByOrNull { TrackMatcher.score(cleanQuery, it) }
        val score = best?.let { TrackMatcher.score(cleanQuery, it) } ?: 0f
        if (best != null && (score >= 0.55f || (isrc != null && score >= 0.45f))) {
            if (matchCache.size > 512) matchCache.clear()
            matchCache[cacheKey] = best
            return best
        }
        // Final fallback: accept top Spotify search hit if the cleaned title words strongly overlap
        val fallback = candidates.firstOrNull { titlesRoughlyMatch(cleanQuery.title, it.title) }
        if (fallback != null) {
            if (matchCache.size > 512) matchCache.clear()
            matchCache[cacheKey] = fallback
            return fallback
        }
        if (missCache.size > 512) missCache.clear()
        missCache[cacheKey] = System.currentTimeMillis()
        return null
    }

    private fun JsonObject.toCatalogTrack(): CatalogTrack? {
        if (str("type") == "episode") return null
        val id = str("id") ?: return null
        val title = str("name") ?: return null
        val artist = (this["artists"] as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonObject)?.str("name") }
            .joinToString(", ")
        val albumObj = obj("album")
        return CatalogTrack(
            id = id,
            title = title,
            artist = artist,
            album = albumObj?.str("name"),
            durationMs = num("duration_ms"),
            isrc = obj("external_ids")?.str("isrc"),
        )
    }

    override suspend fun matchTrackLink(
        title: String,
        artists: List<String>,
        album: String?,
        durationMs: Long?,
        isrc: String?,
    ): String? {
        if (title.isBlank()) return null
        val token = ensureToken() ?: fetchAnonymousWebToken() ?: return null
        val market = candidateMarkets().firstOrNull() ?: "US"
        val query = TrackQuery(title = title, artists = artists, album = album, durationMs = durationMs, isrc = isrc)
        val matched = if (accessToken != null) {
            matchCatalogTrack(query, market)
        } else {
            val q = "$title ${artists.firstOrNull().orEmpty()}".trim()
            val res = httpGetWithToken("$ApiBase/search?q=${enc(q)}&type=track&limit=8&market=$market", token)
            if (!res.ok) null
            else (parseObj(res.text)?.path("tracks", "items") as? JsonArray).orEmpty()
                .mapNotNull { (it as? JsonObject)?.toCatalogTrack() }
                .maxByOrNull { TrackMatcher.score(query, it) }
                ?.takeIf { TrackMatcher.score(query, it) >= 0.72f }
        }
        return matched?.id?.let { shareUrlFor("track", it) }
    }

    /** exposes current verified bearer token for host importers reusing this module's session */
    fun currentAccessToken(): String? = accessToken?.takeIf { accountState() is AccountState.SignedIn }

    /** exposes sp_dc cookie so host Canvas/importer can keep sessions unified */
    fun currentSpDcCookie(): String? = spDc

    // ---- Native Artist & Album Pages for Mochy UI ----------------------------------------------

    suspend fun fetchArtistPage(rawArtistId: String): com.mochyy.mochymusic.module.catalog.ArtistPage? {
        val artistId = extractArtistId(rawArtistId) ?: return null
        ensureToken() ?: return null
        val market = candidateMarkets().firstOrNull() ?: "US"
        val artistObj = webApiGetJson("$ApiBase/artists/$artistId") ?: return null
        val name = artistObj.str("name") ?: return null
        val photo = largestImage(artistObj["images"] as? JsonArray)
        val followers = artistObj.obj("followers")?.num("total")
        val genres = (artistObj["genres"] as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        val shareUrl = artistObj.obj("external_urls")?.str("spotify") ?: "https://open.spotify.com/artist/$artistId"

        val topTracksRes = webApiGetJson("$ApiBase/artists/$artistId/top-tracks?market=$market")
            ?: webApiGetJson("$ApiBase/search?q=${enc("artist:\"$name\"")}&type=track&limit=10&market=$market")
            ?: webApiGetJson("$ApiBase/search?q=${enc(name)}&type=track&limit=10")

        val rawTopTracks = (topTracksRes?.get("tracks") as? JsonArray)
            ?: (topTracksRes?.path("tracks", "items") as? JsonArray)
            ?: JsonArray(emptyList())

        val topSongs = rawTopTracks.mapNotNull { elem ->
            val t = elem as? JsonObject ?: return@mapNotNull null
            webApiTrackToSongItem(t)
        }.distinctBy { it.id }

        val albumsRes = webApiGetJson("$ApiBase/artists/$artistId/albums?include_groups=album,single&limit=20&market=$market")
            ?: webApiGetJson("$ApiBase/search?q=${enc("artist:\"$name\"")}&type=album&limit=10&market=$market")
            ?: webApiGetJson("$ApiBase/search?q=${enc(name)}&type=album&limit=10")

        val rawAlbums = (albumsRes?.get("items") as? JsonArray)
            ?: (albumsRes?.path("albums", "items") as? JsonArray)
            ?: JsonArray(emptyList())

        val albumsList = mutableListOf<com.mochyy.mochymusic.module.catalog.AlbumItem>()
        val singlesList = mutableListOf<com.mochyy.mochymusic.module.catalog.AlbumItem>()
        val seenAlbums = HashSet<String>()
        rawAlbums.forEach { elem ->
            val a = elem as? JsonObject ?: return@forEach
            val aid = a.str("id") ?: return@forEach
            if (!seenAlbums.add(aid)) return@forEach
            val title = a.str("name") ?: return@forEach
            val aArtists = (a["artists"] as? JsonArray).orEmpty().mapNotNull { ae ->
                val ao = ae as? JsonObject ?: return@mapNotNull null
                val an = ao.str("name") ?: return@mapNotNull null
                com.mochyy.mochymusic.module.catalog.CatalogArtistRef(
                    name = an,
                    id = ao.str("id")?.let { "svc:spotify:artist:$it" },
                )
            }
            val item = com.mochyy.mochymusic.module.catalog.AlbumItem(
                browseId = "svc:spotify:album:$aid",
                playlistId = "svc:spotify:album:$aid",
                title = title,
                artists = aArtists.ifEmpty { listOf(com.mochyy.mochymusic.module.catalog.CatalogArtistRef(name, "svc:spotify:artist:$artistId")) },
                year = a.str("release_date")?.take(4)?.toIntOrNull(),
                thumbnail = largestImage(a["images"] as? JsonArray).orEmpty(),
                externalShareUrl = a.obj("external_urls")?.str("spotify") ?: shareUrlFor("album", aid),
            )
            val group = a.str("album_group") ?: a.str("album_type")
            if (group == "single") singlesList += item else albumsList += item
        }

        val sections = buildList {
            if (topSongs.isNotEmpty()) {
                add(com.mochyy.mochymusic.module.catalog.ArtistSection(title = "Songs", items = topSongs))
            }
            if (albumsList.isNotEmpty()) {
                add(com.mochyy.mochymusic.module.catalog.ArtistSection(title = "Albums", items = albumsList))
            }
            if (singlesList.isNotEmpty()) {
                add(com.mochyy.mochymusic.module.catalog.ArtistSection(title = "Singles", items = singlesList))
            }
        }

        val followersLabel = followers?.let { count ->
            when {
                count >= 1_000_000L -> String.format("%.1fM followers", count / 1_000_000.0)
                count >= 1_000L -> String.format("%.1fK followers", count / 1_000.0)
                else -> "$count followers"
            }
        }

        return com.mochyy.mochymusic.module.catalog.ArtistPage(
            artist = com.mochyy.mochymusic.module.catalog.ArtistItem(
                id = "svc:spotify:artist:$artistId",
                title = name,
                thumbnail = photo,
                externalShareUrl = shareUrl,
            ),
            sections = sections,
            description = genres.takeIf { it.isNotEmpty() }?.joinToString(" · "),
            subscriberCountText = followersLabel,
        )
    }

    suspend fun fetchAlbumPage(rawAlbumId: String): com.mochyy.mochymusic.module.catalog.AlbumPage? {
        val albumId = extractAlbumId(rawAlbumId) ?: return null
        ensureToken() ?: return null
        val market = candidateMarkets().firstOrNull() ?: "US"
        val albumObj = webApiGetJson("$ApiBase/albums/$albumId?market=$market")
            ?: webApiGetJson("$ApiBase/albums/$albumId")
            ?: return null
        val title = albumObj.str("name") ?: return null
        val cover = largestImage(albumObj["images"] as? JsonArray).orEmpty()
        val albumArtists = (albumObj["artists"] as? JsonArray).orEmpty().mapNotNull { ae ->
            val ao = ae as? JsonObject ?: return@mapNotNull null
            val an = ao.str("name") ?: return@mapNotNull null
            com.mochyy.mochymusic.module.catalog.CatalogArtistRef(
                name = an,
                id = ao.str("id")?.let { "svc:spotify:artist:$it" },
            )
        }
        val albumRef = com.mochyy.mochymusic.module.catalog.CatalogAlbumRef(name = title, id = "svc:spotify:album:$albumId")
        val tracks = mutableListOf<com.mochyy.mochymusic.module.catalog.SongItem>()
        val firstTracks = albumObj.obj("tracks")
        (firstTracks?.get("items") as? JsonArray).orEmpty().forEach { elem ->
            val t = elem as? JsonObject ?: return@forEach
            webApiTrackToSongItem(t, fallbackAlbum = albumRef, fallbackCover = cover)?.let { tracks += it }
        }
        var next = firstTracks?.str("next")?.takeIf { it.startsWith(ApiBase) }
        var pages = 0
        while (next != null && pages++ < 20) {
            val pObj = webApiGetJson(next) ?: break
            (pObj["items"] as? JsonArray).orEmpty().forEach { elem ->
                val t = elem as? JsonObject ?: return@forEach
                webApiTrackToSongItem(t, fallbackAlbum = albumRef, fallbackCover = cover)?.let { tracks += it }
            }
            next = pObj.str("next")?.takeIf { it.startsWith(ApiBase) }
        }
        val albumItem = com.mochyy.mochymusic.module.catalog.AlbumItem(
            browseId = "svc:spotify:album:$albumId",
            playlistId = "svc:spotify:album:$albumId",
            title = title,
            artists = albumArtists,
            year = albumObj.str("release_date")?.take(4)?.toIntOrNull(),
            thumbnail = cover,
            externalShareUrl = albumObj.obj("external_urls")?.str("spotify") ?: shareUrlFor("album", albumId),
        )
        return com.mochyy.mochymusic.module.catalog.AlbumPage(
            album = albumItem,
            songs = tracks,
        )
    }

    /** Fetches a public or user Spotify playlist (metadata + tracks) for OnlinePlaylistScreen. */
    suspend fun fetchPlaylistPage(rawPlaylistId: String): com.mochyy.mochymusic.module.catalog.PlaylistPage? {
        val playlistId = extractPlaylistId(rawPlaylistId) ?: return null
        ensureToken() ?: return null
        val market = candidateMarkets().firstOrNull() ?: "US"
        val plObj = webApiGetJson("$ApiBase/playlists/$playlistId?market=$market")
            ?: webApiGetJson("$ApiBase/playlists/$playlistId")
            ?: return null
        val title = plObj.str("name") ?: return null
        val cover = largestImage(plObj["images"] as? JsonArray)
        val owner = plObj.obj("owner")
        val ownerName = owner?.str("display_name")?.takeIf { it.isNotBlank() } ?: owner?.str("id")
        val tracksBlock = plObj.obj("tracks") ?: plObj.obj("items")
        val total = tracksBlock?.num("total")?.toInt()
        val songs = mutableListOf<com.mochyy.mochymusic.module.catalog.SongItem>()

        fun parseEntries(arr: JsonArray?) {
            arr.orEmpty().forEach { elem ->
                val entry = elem as? JsonObject ?: return@forEach
                val t = entry.obj("track") ?: entry.obj("item") ?: entry
                webApiTrackToSongItem(t, fallbackCover = cover)?.let { songs += it }
            }
        }

        parseEntries(tracksBlock?.get("items") as? JsonArray)
        var next = tracksBlock?.str("next")?.takeIf { it.startsWith(ApiBase) }
        var pages = 0
        while (next != null && pages++ < 15) {
            val pObj = webApiGetJson(next) ?: break
            parseEntries(pObj["items"] as? JsonArray)
            next = pObj.str("next")?.takeIf { it.startsWith(ApiBase) }
        }

        val item = com.mochyy.mochymusic.module.catalog.PlaylistItem(
            id = "svc:spotify:playlist:$playlistId",
            title = title,
            author = ownerName?.let {
                com.mochyy.mochymusic.module.catalog.CatalogArtistRef(name = it, id = null)
            },
            songCountText = (total ?: songs.size).let { "$it canciones" },
            thumbnail = cover,
            externalShareUrl = plObj.obj("external_urls")?.str("spotify") ?: shareUrlFor("playlist", playlistId),
        )
        return com.mochyy.mochymusic.module.catalog.PlaylistPage(
            playlist = item,
            songs = songs,
        )
    }

    private fun extractPlaylistId(raw: String): String? {
        val trimmed = raw.trim()
        val clean = when {
            trimmed.startsWith("svc:spotify:playlist:") -> trimmed.removePrefix("svc:spotify:playlist:")
            trimmed.startsWith("spotify:playlist:") -> trimmed.removePrefix("spotify:playlist:")
            trimmed.contains("/playlist/") -> trimmed.substringAfter("/playlist/").substringBefore("?").substringBefore("/")
            else -> trimmed
        }
        return clean.takeIf { it.matches(Regex("""^[A-Za-z0-9]{22}$""")) }
    }

    private fun webApiTrackToSongItem(
        obj: JsonObject,
        fallbackAlbum: com.mochyy.mochymusic.module.catalog.CatalogAlbumRef? = null,
        fallbackCover: String? = null,
    ): com.mochyy.mochymusic.module.catalog.SongItem? {
        if (obj.str("type") == "episode") return null
        val id = obj.str("id") ?: return null
        val title = obj.str("name") ?: return null
        val artists = (obj["artists"] as? JsonArray).orEmpty().mapNotNull { ae ->
            val ao = ae as? JsonObject ?: return@mapNotNull null
            val an = ao.str("name") ?: return@mapNotNull null
            com.mochyy.mochymusic.module.catalog.CatalogArtistRef(
                name = an,
                id = ao.str("id")?.let { "svc:spotify:artist:$it" },
            )
        }
        val albumObj = obj.obj("album")
        val albumRef = albumObj?.let { ao ->
            val aid = ao.str("id")
            val an = ao.str("name")
            if (aid != null && an != null) com.mochyy.mochymusic.module.catalog.CatalogAlbumRef(an, "svc:spotify:album:$aid") else null
        } ?: fallbackAlbum
        val cover = largestImage(albumObj?.get("images") as? JsonArray) ?: fallbackCover.orEmpty()
        val durationSec = obj.num("duration_ms")?.let { (it / 1000L).toInt() }
        val explicit = (obj["explicit"] as? JsonPrimitive)?.booleanOrNull ?: false
        return com.mochyy.mochymusic.module.catalog.SongItem(
            id = "svc:spotify:$id",
            title = title,
            artists = artists,
            album = albumRef,
            duration = durationSec,
            thumbnail = cover,
            explicit = explicit,
            externalShareUrl = obj.obj("external_urls")?.str("spotify") ?: shareUrlFor("track", id),
        )
    }

    private fun extractAlbumId(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        if (trimmed.matches(Regex("""^[A-Za-z0-9]{22}$"""))) return trimmed
        Regex("""(?:spotify:album:|svc:spotify:album:|open\.spotify\.com/(?:intl-[a-zA-Z-]+/)?album/)([A-Za-z0-9]{22})""", RegexOption.IGNORE_CASE)
            .find(trimmed)?.groupValues?.get(1)?.let { return it }
        return null
    }

    // ---- Search, Home, Algorithm, Top Stats, History & Two-Way Writes --------------------------

    override suspend fun search(query: String, limit: Int): IntegrationSearchResult {
        val trimmed = query.trim()
        if (trimmed.isBlank()) return IntegrationSearchResult()
        ensureToken() ?: return IntegrationSearchResult()
        val market = candidateMarkets().firstOrNull() ?: "US"
        // Spotify 2026 Development Mode enforces max limit=10 on /v1/search; paginate offset=10 when more are requested
        val firstLim = limit.coerceIn(1, 10)
        val obj = webApiGetJson(
            "$ApiBase/search?q=${enc(trimmed)}&type=track,album,artist,playlist&limit=$firstLim&market=$market"
        ) ?: webApiGetJson(
            "$ApiBase/search?q=${enc(trimmed)}&type=track,album,artist,playlist&limit=$firstLim"
        ) ?: return IntegrationSearchResult()

        val tracks = (obj.path("tracks", "items") as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonObject)?.let(::parseWebApiTrack) }
            .toMutableList()

        if (limit > 10 && tracks.size == firstLim) {
            val secondLim = (limit - 10).coerceIn(1, 10)
            val page2 = webApiGetJson(
                "$ApiBase/search?q=${enc(trimmed)}&type=track&limit=$secondLim&offset=10&market=$market"
            ) ?: webApiGetJson(
                "$ApiBase/search?q=${enc(trimmed)}&type=track&limit=$secondLim&offset=10"
            )
            (page2?.path("tracks", "items") as? JsonArray).orEmpty()
                .mapNotNull { (it as? JsonObject)?.let(::parseWebApiTrack) }
                .forEach { t -> if (tracks.none { it.id == t.id }) tracks += t }
        }

        val albums = (obj.path("albums", "items") as? JsonArray).orEmpty()
            .mapNotNull { elem ->
                val a = elem as? JsonObject ?: return@mapNotNull null
                val id = a.str("id") ?: return@mapNotNull null
                val name = a.str("name") ?: return@mapNotNull null
                val artist = (a["artists"] as? JsonArray).orEmpty()
                    .mapNotNull { (it as? JsonObject)?.str("name") }
                    .joinToString(", ")
                IntegrationAlbum(
                    id = id,
                    name = name,
                    artist = artist,
                    trackCount = a.num("total_tracks")?.toInt(),
                    releaseYear = a.str("release_date")?.take(4),
                    artworkUrl = largestImage(a["images"] as? JsonArray),
                    shareUrl = a.obj("external_urls")?.str("spotify") ?: shareUrlFor("album", id),
                )
            }

        val artists = (obj.path("artists", "items") as? JsonArray).orEmpty()
            .mapNotNull { elem ->
                val a = elem as? JsonObject ?: return@mapNotNull null
                val id = a.str("id") ?: return@mapNotNull null
                val name = a.str("name") ?: return@mapNotNull null
                val genres = (a["genres"] as? JsonArray).orEmpty()
                    .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                IntegrationArtist(
                    id = id,
                    name = name,
                    genres = genres,
                    followers = a.obj("followers")?.num("total"),
                    artworkUrl = largestImage(a["images"] as? JsonArray),
                    shareUrl = a.obj("external_urls")?.str("spotify") ?: "https://open.spotify.com/artist/$id",
                )
            }

        val playlists = (obj.path("playlists", "items") as? JsonArray).orEmpty()
            .mapNotNull { elem ->
                val p = elem as? JsonObject ?: return@mapNotNull null
                val id = p.str("id") ?: return@mapNotNull null
                val name = p.str("name") ?: return@mapNotNull null
                val owner = p.obj("owner")
                IntegrationPlaylist(
                    id = id,
                    name = name,
                    description = p.str("description")?.takeIf { it.isNotBlank() },
                    trackCount = (p.obj("tracks") ?: p.obj("items"))?.num("total")?.toInt(),
                    ownerName = owner?.str("display_name") ?: owner?.str("id"),
                    ownerUrl = owner?.obj("external_urls")?.str("spotify"),
                    artworkUrl = largestImage(p["images"] as? JsonArray),
                    shareUrl = p.obj("external_urls")?.str("spotify") ?: shareUrlFor("playlist", id),
                )
            }

        return IntegrationSearchResult(tracks = tracks, albums = albums, artists = artists, playlists = playlists)
    }

    override suspend fun listeningHistory(limit: Int): List<IntegrationHistoryEntry> {
        ensureToken() ?: return emptyList()
        val lim = limit.coerceIn(1, 50)
        val page = webApiGetJson("$ApiBase/me/player/recently-played?limit=$lim") ?: return emptyList()
        return (page["items"] as? JsonArray).orEmpty().mapNotNull { elem ->
            val item = elem as? JsonObject ?: return@mapNotNull null
            val trackObj = item.obj("track") ?: return@mapNotNull null
            val playedAt = parseIsoMs(item.str("played_at"))
            val track = parseWebApiTrack(trackObj)?.copy(playedAtMs = playedAt) ?: return@mapNotNull null
            val ctx = item.obj("context")
            IntegrationHistoryEntry(
                track = track,
                playedAtMs = playedAt,
                contextName = ctx?.str("type"),
                contextUrl = ctx?.obj("external_urls")?.str("spotify"),
            )
        }
    }

    override suspend fun topStats(timeRange: String, limit: Int): IntegrationTopStats {
        ensureToken() ?: return IntegrationTopStats(timeRange)
        val range = when (timeRange) {
            "short_term", "medium_term", "long_term" -> timeRange
            else -> "short_term"
        }
        val lim = limit.coerceIn(1, 50)
        val tracksPage = webApiGetJson("$ApiBase/me/top/tracks?time_range=$range&limit=$lim")
        val topTracks = (tracksPage?.get("items") as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonObject)?.let(::parseWebApiTrack) }

        val artistsPage = webApiGetJson("$ApiBase/me/top/artists?time_range=$range&limit=$lim")
        val topArtists = (artistsPage?.get("items") as? JsonArray).orEmpty()
            .mapNotNull { elem ->
                val a = elem as? JsonObject ?: return@mapNotNull null
                val id = a.str("id") ?: return@mapNotNull null
                val name = a.str("name") ?: return@mapNotNull null
                val genres = (a["genres"] as? JsonArray).orEmpty()
                    .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                IntegrationArtist(
                    id = id,
                    name = name,
                    genres = genres,
                    followers = a.obj("followers")?.num("total"),
                    artworkUrl = largestImage(a["images"] as? JsonArray),
                    shareUrl = a.obj("external_urls")?.str("spotify") ?: "https://open.spotify.com/artist/$id",
                )
            }

        return IntegrationTopStats(timeRange = range, topTracks = topTracks, topArtists = topArtists)
    }

    override suspend fun personalizedShelves(): List<IntegrationShelf> {
        ensureToken() ?: return emptyList()
        val shelves = mutableListOf<IntegrationShelf>()

        val recent = listeningHistory(limit = 20).map { it.track }
            .distinctBy { it.id ?: "${it.title}|${it.artist}" }
        if (recent.isNotEmpty()) {
            shelves += IntegrationShelf(
                id = "spotify_recent",
                title = "Escuchado recientemente",
                subtitle = "Spotify",
                kind = "tracks",
                tracks = recent,
            )
        }

        val topShort = topStats("short_term", 20).topTracks
        if (topShort.isNotEmpty()) {
            shelves += IntegrationShelf(
                id = "spotify_top_short",
                title = "Tus favoritas del momento",
                subtitle = "Spotify",
                kind = "tracks",
                tracks = topShort,
            )
        }

        val userPlaylists = playlists(limit = 16).filterNot { it.isLiked || it.isLibrary }
        if (userPlaylists.isNotEmpty()) {
            shelves += IntegrationShelf(
                id = "spotify_playlists",
                title = "Tus playlists de Spotify",
                subtitle = "Spotify",
                kind = "playlists",
                playlists = userPlaylists,
            )
        }

        val albums = savedAlbums(limit = 16)
        if (albums.isNotEmpty()) {
            shelves += IntegrationShelf(
                id = "spotify_saved_albums",
                title = "Álbumes en tu biblioteca",
                subtitle = "Spotify",
                kind = "albums",
                albums = albums,
            )
        }

        val market = candidateMarkets().firstOrNull() ?: "US"
        val newReleases = webApiGetJson("$ApiBase/browse/new-releases?limit=15&country=$market")
        val releaseAlbums = (newReleases?.path("albums", "items") as? JsonArray).orEmpty()
            .mapNotNull { elem ->
                val a = elem as? JsonObject ?: return@mapNotNull null
                val id = a.str("id") ?: return@mapNotNull null
                val name = a.str("name") ?: return@mapNotNull null
                val artist = (a["artists"] as? JsonArray).orEmpty()
                    .mapNotNull { (it as? JsonObject)?.str("name") }
                    .joinToString(", ")
                IntegrationAlbum(
                    id = id,
                    name = name,
                    artist = artist,
                    trackCount = a.num("total_tracks")?.toInt(),
                    releaseYear = a.str("release_date")?.take(4),
                    artworkUrl = largestImage(a["images"] as? JsonArray),
                    shareUrl = a.obj("external_urls")?.str("spotify") ?: shareUrlFor("album", id),
                )
            }
        if (releaseAlbums.isNotEmpty()) {
            shelves += IntegrationShelf(
                id = "spotify_new_releases",
                title = "Nuevos lanzamientos",
                subtitle = "Spotify",
                kind = "albums",
                albums = releaseAlbums,
            )
        }

        return shelves
    }

    override suspend fun categories(): List<IntegrationCategory> {
        ensureToken() ?: return DefaultSpotifyCategories
        val market = candidateMarkets().firstOrNull() ?: "US"
        val page = webApiGetJson("$ApiBase/browse/categories?limit=24&country=$market")
        val parsed = (page?.path("categories", "items") as? JsonArray).orEmpty()
            .mapNotNull { elem ->
                val c = elem as? JsonObject ?: return@mapNotNull null
                val id = c.str("id") ?: return@mapNotNull null
                val name = c.str("name") ?: return@mapNotNull null
                IntegrationCategory(
                    id = id,
                    title = name,
                    artworkUrl = largestImage(c["icons"] as? JsonArray),
                    query = name,
                )
            }
        return parsed.ifEmpty { DefaultSpotifyCategories }
    }

    override suspend fun recommendations(
        seedTracks: List<String>,
        seedArtists: List<String>,
        limit: Int,
    ): List<IntegrationTrack> {
        ensureToken() ?: return emptyList()
        val lim = limit.coerceIn(5, 40)
        val market = candidateMarkets().firstOrNull() ?: "US"
        val cleanTrackSeeds = seedTracks.mapNotNull { extractTrackId(it) }.distinct().take(3)
        val cleanArtistSeeds = seedArtists.mapNotNull { extractArtistId(it) }.distinct().take(3)

        // 1. Try official /v1/recommendations first when available
        if (cleanTrackSeeds.isNotEmpty() || cleanArtistSeeds.isNotEmpty()) {
            val params = buildList {
                add("limit=$lim")
                add("market=$market")
                if (cleanTrackSeeds.isNotEmpty()) add("seed_tracks=${cleanTrackSeeds.joinToString(",")}")
                if (cleanArtistSeeds.isNotEmpty()) add("seed_artists=${cleanArtistSeeds.joinToString(",")}")
            }.joinToString("&")
            val recPage = webApiGetJson("$ApiBase/recommendations?$params")
            val recTracks = (recPage?.get("tracks") as? JsonArray).orEmpty()
                .mapNotNull { (it as? JsonObject)?.let(::parseWebApiTrack) }
                .filterNot { it.id in cleanTrackSeeds }
            if (recTracks.size >= 4) return recTracks.take(lim)
        }

        // 2. Resilient Spotify algorithm fallback (works on all Spotify Developer apps even when /v1/recommendations is restricted)
        val collected = LinkedHashMap<String, IntegrationTrack>()
        fun addTrack(t: IntegrationTrack) {
            val id = t.id ?: return
            if (id !in cleanTrackSeeds && !collected.containsKey(id)) {
                collected[id] = t
            }
        }

        val resolvedArtistIds = LinkedHashSet<String>(cleanArtistSeeds)
        val resolvedArtistNames = LinkedHashSet<String>()

        // Resolve seed tracks to get their artists
        for (trackId in cleanTrackSeeds.take(2)) {
            val trackObj = webApiGetJson("$ApiBase/tracks/$trackId?market=$market") ?: continue
            (trackObj["artists"] as? JsonArray).orEmpty().forEach { elem ->
                val a = elem as? JsonObject ?: return@forEach
                a.str("id")?.let { resolvedArtistIds += it }
                a.str("name")?.let { resolvedArtistNames += it }
            }
        }

        // Fetch top tracks for seed artists
        val discoveredGenres = LinkedHashSet<String>()
        for (artistId in resolvedArtistIds.take(3)) {
            val topPage = webApiGetJson("$ApiBase/artists/$artistId/top-tracks?market=$market")
            (topPage?.get("tracks") as? JsonArray).orEmpty()
                .mapNotNull { (it as? JsonObject)?.let(::parseWebApiTrack) }
                .forEach(::addTrack)

            val artistObj = webApiGetJson("$ApiBase/artists/$artistId")
            artistObj?.str("name")?.let { resolvedArtistNames += it }
            (artistObj?.get("genres") as? JsonArray).orEmpty()
                .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                .take(2)
                .forEach { discoveredGenres += it }
        }

        // Discover related tracks by genre or artist search (limit<=10 for Spotify 2026 Dev Mode)
        for (genre in discoveredGenres.take(2)) {
            if (collected.size >= lim) break
            val res = webApiGetJson("$ApiBase/search?q=${enc("genre:\"$genre\"")}&type=track&limit=10&market=$market")
                ?: webApiGetJson("$ApiBase/search?q=${enc("genre:\"$genre\"")}&type=track&limit=10")
            (res?.path("tracks", "items") as? JsonArray).orEmpty()
                .mapNotNull { (it as? JsonObject)?.let(::parseWebApiTrack) }
                .shuffled()
                .forEach(::addTrack)
        }

        if (collected.size < lim) {
            for (artistName in resolvedArtistNames.take(2)) {
                if (collected.size >= lim) break
                val res = webApiGetJson("$ApiBase/search?q=${enc(artistName)}&type=track&limit=10&market=$market")
                    ?: webApiGetJson("$ApiBase/search?q=${enc(artistName)}&type=track&limit=10")
                (res?.path("tracks", "items") as? JsonArray).orEmpty()
                    .mapNotNull { (it as? JsonObject)?.let(::parseWebApiTrack) }
                    .forEach(::addTrack)
            }
        }

        // Fill remaining slots from user's own Spotify top tracks & recently played
        if (collected.size < lim) {
            topStats("short_term", 20).topTracks.shuffled().forEach(::addTrack)
        }
        if (collected.size < lim) {
            listeningHistory(20).map { it.track }.shuffled().forEach(::addTrack)
        }

        return collected.values.take(lim)
    }

    override suspend fun setTrackLiked(trackId: String, liked: Boolean): Boolean {
        val id = extractTrackId(trackId) ?: return false
        val method = if (liked) "PUT" else "DELETE"
        val res = webApiWrite(url = "$ApiBase/me/tracks?ids=${enc(id)}", method = method)
        if (res?.ok == true) return true
        // Spotify 2026 Development Mode fallback: generic /v1/me/library URI endpoint
        val libRes = webApiWrite(
            url = "$ApiBase/me/library?uris=${enc("spotify:track:$id")}",
            method = method,
        )
        return libRes?.ok == true
    }

    override suspend fun createServicePlaylist(name: String, description: String?): IntegrationPlaylist? {
        ensureToken() ?: return null
        val body = buildJsonObject {
            put("name", name)
            if (!description.isNullOrBlank()) put("description", description)
            put("public", false)
        }.toString().toByteArray()
        // Spotify 2026 Development Mode uses POST /v1/me/playlists
        val res = webApiWrite("$ApiBase/me/playlists", "POST", body)?.takeIf { it.ok }
            ?: run {
                val me = webApiGetJson("$ApiBase/me") ?: return null
                val userId = me.str("id") ?: return null
                webApiWrite("$ApiBase/users/${enc(userId)}/playlists", "POST", body)
            } ?: return null
        if (!res.ok) return null
        val p = parseObj(res.text) ?: return null
        val id = p.str("id") ?: return null
        val owner = p.obj("owner")
        return IntegrationPlaylist(
            id = id,
            name = p.str("name") ?: name,
            description = p.str("description"),
            trackCount = 0,
            ownerName = owner?.str("display_name") ?: owner?.str("id"),
            shareUrl = p.obj("external_urls")?.str("spotify") ?: shareUrlFor("playlist", id),
            isEditable = true,
        )
    }

    override suspend fun renameServicePlaylist(playlistId: String, newName: String): Boolean {
        val body = buildJsonObject { put("name", newName) }.toString().toByteArray()
        val res = webApiWrite("$ApiBase/playlists/${enc(playlistId)}", "PUT", body)
        return res?.ok == true
    }

    override suspend fun addTracksToPlaylist(playlistId: String, trackIds: List<String>): Boolean {
        val uris = trackIds.mapNotNull { extractTrackId(it) }.map { "spotify:track:$it" }.distinct()
        if (uris.isEmpty()) return false
        val body = buildJsonObject {
            put("uris", JsonArray(uris.map(::JsonPrimitive)))
        }.toString().toByteArray()
        val res = webApiWrite("$ApiBase/playlists/${enc(playlistId)}/tracks", "POST", body)
        return res?.ok == true
    }

    override suspend fun removeTracksFromPlaylist(playlistId: String, trackIds: List<String>): Boolean {
        val uris = trackIds.mapNotNull { extractTrackId(it) }.map { "spotify:track:$it" }.distinct()
        if (uris.isEmpty()) return false
        val body = buildJsonObject {
            put(
                "tracks",
                JsonArray(uris.map { uri -> buildJsonObject { put("uri", uri) } }),
            )
        }.toString().toByteArray()
        val res = webApiWrite("$ApiBase/playlists/${enc(playlistId)}/tracks", "DELETE", body)
        return res?.ok == true
    }

    private fun webApiWrite(url: String, method: String, body: ByteArray? = null): HttpResponse? {
        val tok = ensureToken() ?: return null
        return runCatching {
            host.http(
                HttpRequest(
                    url = url,
                    method = method,
                    headers = mapOf(
                        "Authorization" to "Bearer $tok",
                        "Accept" to "application/json",
                        "User-Agent" to DesktopUserAgent,
                    ),
                    body = body,
                    contentType = if (body != null) "application/json" else null,
                )
            )
        }.getOrNull()
    }

    private fun extractTrackId(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        if (trimmed.matches(Regex("""^[A-Za-z0-9]{22}$"""))) return trimmed
        Regex("""(?:spotify:track:|svc:spotify:|open\.spotify\.com/(?:intl-[a-zA-Z-]+/)?track/)([A-Za-z0-9]{22})""", RegexOption.IGNORE_CASE)
            .find(trimmed)?.groupValues?.get(1)?.let { return it }
        return null
    }

    private fun extractArtistId(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        if (trimmed.matches(Regex("""^[A-Za-z0-9]{22}$"""))) return trimmed
        Regex("""(?:spotify:artist:|svc:spotify:artist:|open\.spotify\.com/(?:intl-[a-zA-Z-]+/)?artist/)([A-Za-z0-9]{22})""", RegexOption.IGNORE_CASE)
            .find(trimmed)?.groupValues?.get(1)?.let { return it }
        return null
    }

    private fun cleanTrackTitle(raw: String): String = raw
        .replace(Regex("""\s*[\[(][^)\]]*(?:official|audio|video|lyric|lyrics|visualizer|hd|4k|remaster|mv|clip)[^)\]]*[\])]""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\s*[\[(]\s*(?:feat\.?|ft\.?)\s+[^)\]]*[\])]""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\s{2,}"""), " ")
        .trim()
        .ifBlank { raw.trim() }

    private fun titlesRoughlyMatch(a: String, b: String): Boolean {
        val normA = cleanTrackTitle(a).lowercase().replace(Regex("[^a-z0-9\\u00c0-\\u024f]+"), " ").trim()
        val normB = cleanTrackTitle(b).lowercase().replace(Regex("[^a-z0-9\\u00c0-\\u024f]+"), " ").trim()
        if (normA.isBlank() || normB.isBlank()) return false
        if (normA == normB || normA in normB || normB in normA) return true
        val wordsA = normA.split(' ').filter { it.length >= 2 }.toSet()
        val wordsB = normB.split(' ').filter { it.length >= 2 }.toSet()
        if (wordsA.isEmpty() || wordsB.isEmpty()) return false
        val overlap = wordsA.intersect(wordsB).size
        return overlap.toFloat() / minOf(wordsA.size, wordsB.size) >= 0.6f
    }

    // ---- playlists -----------------------------------------------------------------------------

    override suspend fun playlists(limit: Int): List<IntegrationPlaylist> {
        ensureToken() ?: return emptyList()
        val maxItems = limit.coerceIn(1, 500)

        // try Pathfinder first (works even on restricted web-player tokens & returns folders flattened)
        bestLibraryQuery()?.let { query ->
            val pf = readPlaylistsViaPathfinder(query, maxItems)
            if (pf != null && pf.isNotEmpty()) return pf
        }

        // fallback: Spotify Web API
        val result = mutableListOf<IntegrationPlaylist>()
        val likedTotal = webApiGetJson("$ApiBase/me/tracks?limit=1")?.num("total")?.toInt()
        result += IntegrationPlaylist(
            id = LikedId,
            name = "Liked Songs",
            trackCount = likedTotal,
            shareUrl = "https://open.spotify.com/collection/tracks",
            isLiked = true,
            isEditable = true,
        )

        var next: String? = "$ApiBase/me/playlists?limit=50"
        var pages = 0
        while (next != null && pages++ < MaxPages && result.size < maxItems + 1) {
            val page = webApiGetJson(next) ?: break
            (page["items"] as? JsonArray).orEmpty().forEach { element ->
                val p = element as? JsonObject ?: return@forEach
                val id = p.str("id") ?: return@forEach
                val name = p.str("name") ?: "Untitled playlist"
                val owner = p.obj("owner")
                val ownerName = owner?.str("display_name") ?: owner?.str("id")
                val ownerUrl = owner?.obj("external_urls")?.str("spotify")
                val count = (p.obj("tracks") ?: p.obj("items"))?.num("total")?.toInt()
                val myHandle = host.storage.get(KeyProfileHandle)
                result += IntegrationPlaylist(
                    id = id,
                    name = name,
                    description = p.str("description")?.takeIf { it.isNotBlank() },
                    trackCount = count,
                    ownerName = ownerName,
                    ownerUrl = ownerUrl,
                    artworkUrl = largestImage(p["images"] as? JsonArray),
                    shareUrl = p.obj("external_urls")?.str("spotify") ?: shareUrlFor("playlist", id),
                    isEditable = myHandle != null && owner?.str("id") == myHandle,
                )
            }
            next = page.str("next")?.takeIf { it.startsWith(ApiBase) }
        }
        return result
    }

    override suspend fun playlistTracks(playlist: IntegrationPlaylist): List<IntegrationTrack> {
        ensureToken()

        // 1. Pathfinder when captured
        val pfCandidates = if (playlist.isLiked) likedQueries() else playlistQueries()
        for (query in pfCandidates) {
            val tracks = readTracksViaPathfinder(query, playlist)
            if (tracks != null && (tracks.isNotEmpty() || (playlist.trackCount ?: 0) == 0)) {
                return tracks
            }
        }

        // 2. Spotify Web API (trying /tracks and /items, plus market fallbacks)
        val webTracks = readPlaylistTracksViaWebApi(playlist)
        if (webTracks.isNotEmpty()) return webTracks

        // 3. Public embed fallback for non-liked playlists
        if (!playlist.isLiked) {
            val embed = resolveViaEmbed("playlist", playlist.id)
            if (embed != null && embed.tracks.isNotEmpty()) return embed.tracks
        }
        return emptyList()
    }

    // ---- saved albums --------------------------------------------------------------------------

    override suspend fun savedAlbums(limit: Int): List<IntegrationAlbum> {
        ensureToken() ?: return emptyList()
        val maxItems = limit.coerceIn(1, 500)
        val out = LinkedHashMap<String, IntegrationAlbum>()

        // 1. Spotify Web API /me/albums (includes added_at, release_date, total_tracks, shareUrl)
        var next: String? = "$ApiBase/me/albums?limit=50"
        var pages = 0
        while (next != null && pages++ < MaxPages && out.size < maxItems) {
            val page = webApiGetJson(next) ?: break
            (page["items"] as? JsonArray).orEmpty().forEach { element ->
                val entry = element as? JsonObject ?: return@forEach
                val album = entry.obj("album") ?: return@forEach
                val id = album.str("id") ?: return@forEach
                val name = album.str("name") ?: return@forEach
                val artists = (album["artists"] as? JsonArray).orEmpty()
                    .mapNotNull { (it as? JsonObject)?.str("name") }
                    .joinToString(", ")
                out[id] = IntegrationAlbum(
                    id = id,
                    name = name,
                    artist = artists,
                    trackCount = album.num("total_tracks")?.toInt(),
                    releaseYear = album.str("release_date")?.take(4)?.takeIf { it.length == 4 },
                    artworkUrl = largestImage(album["images"] as? JsonArray),
                    shareUrl = album.obj("external_urls")?.str("spotify") ?: shareUrlFor("album", id),
                    addedAtMs = parseIsoMs(entry.str("added_at")),
                )
            }
            next = page.str("next")?.takeIf { it.startsWith(ApiBase) }
        }
        if (out.isNotEmpty()) return out.values.toList()

        // 2. Fallback: extract saved albums from Pathfinder libraryV*
        bestLibraryQuery()?.let { query ->
            var offset = 0
            var pfPages = 0
            while (pfPages++ < 20 && out.size < maxItems) {
                val page = runPathfinder(query, defaultLibraryVariables(offset, 50)) ?: break
                val before = out.size
                collectPathfinderAlbums(page, out)
                val count = libraryPageSize(page, query.name)
                if (count <= 0 || out.size == before && pfPages > 2) break
                offset += count
            }
        }
        return out.values.toList()
    }

    override suspend fun albumTracks(album: IntegrationAlbum): List<IntegrationTrack> {
        val tracks = fetchAlbumTracksWithMarketFallback(album.id, album.name, album.artworkUrl)
        if (tracks.isNotEmpty()) return tracks
        return resolveViaEmbed("album", album.id)?.tracks.orEmpty()
    }

    // ---- country-resilient link resolving & copyable share URLs --------------------------------

    override fun shareUrlFor(kind: String, id: String): String {
        val cleanKind = when (kind.lowercase()) {
            "playlist" -> "playlist"
            "album" -> "album"
            "artist" -> "artist"
            else -> "track"
        }
        return "https://open.spotify.com/$cleanKind/$id"
    }

    override suspend fun resolveLink(url: String): ResolvedLinkResult? {
        val match = SpotifyUrlRegex.find(url.trim()) ?: return null
        val kind = match.groupValues[1].lowercase()
        val id = match.groupValues[2]

        // 1. Try signed-in / refreshed token OR anonymous Spotify web token against Web API (unlimited pagination + multi-market)
        val token = ensureToken() ?: fetchAnonymousWebToken()
        if (token != null) {
            val apiResult = when (kind) {
                "playlist" -> resolvePlaylistViaApi(id, token)
                "album" -> resolveAlbumViaApi(id, token)
                "track" -> resolveTrackViaApi(id, token)
                else -> null
            }
            if (apiResult != null && apiResult.tracks.isNotEmpty()) return apiResult
        }

        // 2. If signed in with Pathfinder playlist query, try Pathfinder for full pagination
        if (kind == "playlist" && accessToken != null) {
            val stub = IntegrationPlaylist(id = id, name = "Spotify playlist", shareUrl = shareUrlFor("playlist", id))
            for (q in playlistQueries()) {
                val tracks = readTracksViaPathfinder(q, stub)
                if (!tracks.isNullOrEmpty()) {
                    val meta = resolveViaEmbed(kind, id)
                    return ResolvedLinkResult(
                        kind = kind,
                        id = id,
                        name = meta?.name ?: "Spotify playlist",
                        ownerName = meta?.ownerName,
                        ownerAvatarUrl = meta?.ownerAvatarUrl,
                        ownerUrl = meta?.ownerUrl,
                        artworkUrl = meta?.artworkUrl,
                        shareUrl = shareUrlFor("playlist", id),
                        tracks = tracks,
                    )
                }
            }
        }

        // 3. Universal public embed fallback (works in any country, supports __NEXT_DATA__ and initial-state)
        return resolveViaEmbed(kind, id)
    }

    private fun resolvePlaylistViaApi(id: String, token: String): ResolvedLinkResult? {
        val markets = candidateMarkets()
        var meta: JsonObject? = null
        var chosenMarket = "US"
        for (market in markets) {
            val res = httpGetWithToken("$ApiBase/playlists/$id?market=$market&fields=id,name,owner,images,external_urls,tracks.total", token)
            if (res.ok) {
                meta = parseObj(res.text)
                chosenMarket = market
                break
            }
            if (res.code == 401) break
        }
        val name = meta?.str("name") ?: return null
        val owner = meta.obj("owner")
        val ownerName = owner?.str("display_name") ?: owner?.str("id")
        val ownerUrl = owner?.obj("external_urls")?.str("spotify")
        val cover = largestImage(meta["images"] as? JsonArray)
        val tracks = mutableListOf<IntegrationTrack>()
        var next: String? = "$ApiBase/playlists/$id/tracks?limit=100&market=$chosenMarket"
        var triedItems = false
        var pages = 0
        while (next != null && pages++ < MaxPages) {
            val res = httpGetWithToken(next, token)
            if ((res.code == 403 || res.code == 404) && !triedItems) {
                triedItems = true
                next = "$ApiBase/playlists/$id/items?limit=100&market=$chosenMarket"
                continue
            }
            if (!res.ok) break
            triedItems = true
            val page = parseObj(res.text) ?: break
            (page["items"] as? JsonArray).orEmpty().forEach { elem ->
                val entry = elem as? JsonObject ?: return@forEach
                val tObj = entry.obj("track") ?: entry.obj("item") ?: return@forEach
                parseWebApiTrack(tObj, addedAtMs = parseIsoMs(entry.str("added_at")))?.let { tracks += it }
            }
            next = page.str("next")?.takeIf { it.startsWith(ApiBase) }
        }
        if (tracks.isEmpty()) return null
        return ResolvedLinkResult(
            kind = "playlist",
            id = id,
            name = name,
            ownerName = ownerName,
            ownerUrl = ownerUrl,
            artworkUrl = cover,
            shareUrl = shareUrlFor("playlist", id),
            tracks = tracks,
        )
    }

    private fun resolveAlbumViaApi(id: String, token: String): ResolvedLinkResult? {
        for (market in candidateMarkets()) {
            val res = httpGetWithToken("$ApiBase/albums/$id?market=$market", token)
            if (!res.ok) {
                if (res.code == 401) break
                continue
            }
            val album = parseObj(res.text) ?: continue
            val name = album.str("name") ?: continue
            val cover = largestImage(album["images"] as? JsonArray)
            val artist = (album["artists"] as? JsonArray).orEmpty()
                .mapNotNull { (it as? JsonObject)?.str("name") }
                .joinToString(", ")
            val tracks = mutableListOf<IntegrationTrack>()
            val firstTracks = album.obj("tracks")
            (firstTracks?.get("items") as? JsonArray).orEmpty().forEach { elem ->
                val tObj = elem as? JsonObject ?: return@forEach
                parseWebApiTrack(tObj, fallbackAlbum = name, fallbackCover = cover)?.let { tracks += it }
            }
            var next = firstTracks?.str("next")?.takeIf { it.startsWith(ApiBase) }
            var pages = 0
            while (next != null && pages++ < 40) {
                val pRes = httpGetWithToken(next, token)
                if (!pRes.ok) break
                val page = parseObj(pRes.text) ?: break
                (page["items"] as? JsonArray).orEmpty().forEach { elem ->
                    val tObj = elem as? JsonObject ?: return@forEach
                    parseWebApiTrack(tObj, fallbackAlbum = name, fallbackCover = cover)?.let { tracks += it }
                }
                next = page.str("next")?.takeIf { it.startsWith(ApiBase) }
            }
            if (tracks.isNotEmpty()) {
                return ResolvedLinkResult(
                    kind = "album",
                    id = id,
                    name = name,
                    ownerName = artist.ifBlank { null },
                    artworkUrl = cover,
                    shareUrl = shareUrlFor("album", id),
                    tracks = tracks,
                )
            }
        }
        return null
    }

    private fun resolveTrackViaApi(id: String, token: String): ResolvedLinkResult? {
        for (market in candidateMarkets()) {
            val res = httpGetWithToken("$ApiBase/tracks/$id?market=$market", token)
            if (!res.ok) {
                if (res.code == 401) break
                continue
            }
            val obj = parseObj(res.text) ?: continue
            val track = parseWebApiTrack(obj) ?: continue
            return ResolvedLinkResult(
                kind = "track",
                id = id,
                name = track.title,
                ownerName = track.artist.ifBlank { null },
                artworkUrl = track.artworkUrl,
                shareUrl = shareUrlFor("track", id),
                tracks = listOf(track),
            )
        }
        return null
    }

    internal fun resolveViaEmbed(kind: String, id: String): ResolvedLinkResult? {
        val resp = runCatching {
            host.http(
                HttpRequest(
                    url = "https://open.spotify.com/embed/$kind/$id",
                    headers = mapOf(
                        "User-Agent" to DesktopUserAgent,
                        "Accept-Language" to "en-US,en;q=0.9",
                    ),
                ),
            )
        }.getOrNull() ?: return null
        if (!resp.ok) return null
        return parseEmbedHtml(resp.text, kind, id)
    }

    internal fun parseEmbedHtml(html: String, kind: String, id: String): ResolvedLinkResult? {
        val entity = extractNextDataEntity(html) ?: extractInitialStateEntity(html) ?: return null
        val name = entity.str("name") ?: entity.str("title") ?: "Spotify $kind"
        val cover = largestImage(entity.path("coverArt", "sources") as? JsonArray)
            ?: largestImage(entity.path("visualIdentity", "image") as? JsonArray)
        val owner = entity.str("subtitle")?.replace('\u00A0', ' ')

        if (kind == "track") {
            val artist = (entity["artists"] as? JsonArray).orEmpty()
                .mapNotNull { (it as? JsonObject)?.str("name") }
                .joinToString(", ")
                .ifBlank { owner.orEmpty() }
            val track = IntegrationTrack(
                id = id,
                title = name,
                artist = artist,
                durationMs = entity.num("duration"),
                artworkUrl = cover,
                shareUrl = shareUrlFor("track", id),
                sourceId = "spotify:track:$id",
            )
            return ResolvedLinkResult(
                kind = "track",
                id = id,
                name = name,
                ownerName = artist.ifBlank { null },
                artworkUrl = cover,
                shareUrl = shareUrlFor("track", id),
                tracks = listOf(track),
            )
        }

        val albumName = if (kind == "album") name else null
        val tracks = (entity["trackList"] as? JsonArray).orEmpty().mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val title = obj.str("title") ?: return@mapNotNull null
            val uri = obj.str("uri")
            val trackId = uri?.removePrefix("spotify:track:")?.takeIf { uri.startsWith("spotify:track:") }
            IntegrationTrack(
                id = trackId,
                title = title,
                artist = obj.str("subtitle").orEmpty().replace('\u00A0', ' '),
                album = albumName,
                durationMs = obj.num("duration"),
                artworkUrl = if (kind == "album") cover else null,
                shareUrl = trackId?.let { shareUrlFor("track", it) },
                sourceId = uri?.takeIf { it.startsWith("spotify:track:") },
            )
        }
        if (tracks.isEmpty()) return null
        val warnings = buildList {
            if (kind == "playlist" && tracks.size >= 100) {
                add("Public Spotify links only include the first 100 songs. Sign in to the Spotify integration for full playlists.")
            }
        }
        return ResolvedLinkResult(
            kind = kind,
            id = id,
            name = name,
            ownerName = owner,
            artworkUrl = cover,
            shareUrl = shareUrlFor(kind, id),
            tracks = tracks,
            warnings = warnings,
        )
    }

    private fun extractNextDataEntity(html: String): JsonObject? {
        val raw = NextDataRegex.find(html)?.groupValues?.get(1) ?: return null
        return parseObj(raw)?.path("props", "pageProps", "state", "data", "entity") as? JsonObject
    }

    private fun extractInitialStateEntity(html: String): JsonObject? {
        val raw = InitialStateRegex.find(html)?.groupValues?.get(1)?.trim() ?: return null
        val decoded = runCatching { String(Base64.getDecoder().decode(raw), Charsets.UTF_8) }.getOrNull() ?: return null
        val root = parseObj(decoded) ?: return null
        return root.path("data", "entity") as? JsonObject
            ?: root.obj("entity")
    }

    // ---- Web API & Pathfinder helpers ----------------------------------------------------------

    private fun readPlaylistTracksViaWebApi(playlist: IntegrationPlaylist): List<IntegrationTrack> {
        val markets = candidateMarkets()
        for (market in markets) {
            val tracks = mutableListOf<IntegrationTrack>()
            var next: String? = if (playlist.isLiked) {
                "$ApiBase/me/tracks?limit=50&market=$market"
            } else {
                "$ApiBase/playlists/${playlist.id}/tracks?limit=100&market=$market"
            }
            var triedItems = playlist.isLiked
            var pages = 0
            while (next != null && pages++ < MaxPages) {
                val res = webApiGet(next, retryRefresh = true) ?: break
                if ((res.code == 403 || res.code == 404) && !triedItems) {
                    triedItems = true
                    next = "$ApiBase/playlists/${playlist.id}/items?limit=100&market=$market"
                    continue
                }
                if (!res.ok) break
                triedItems = true
                val page = parseObj(res.text) ?: break
                (page["items"] as? JsonArray).orEmpty().forEach { elem ->
                    val entry = elem as? JsonObject ?: return@forEach
                    val tObj = entry.obj("track") ?: entry.obj("item") ?: return@forEach
                    parseWebApiTrack(tObj, addedAtMs = parseIsoMs(entry.str("added_at")))?.let { tracks += it }
                }
                next = page.str("next")?.takeIf { it.startsWith(ApiBase) }
            }
            if (tracks.isNotEmpty()) return tracks
        }
        return emptyList()
    }

    private fun fetchAlbumTracksWithMarketFallback(
        albumId: String,
        albumName: String,
        albumCover: String?,
    ): List<IntegrationTrack> {
        val token = ensureToken() ?: fetchAnonymousWebToken() ?: return emptyList()
        for (market in candidateMarkets()) {
            val tracks = mutableListOf<IntegrationTrack>()
            var next: String? = "$ApiBase/albums/$albumId/tracks?limit=50&market=$market"
            var pages = 0
            while (next != null && pages++ < 40) {
                val res = httpGetWithToken(next, token)
                if (!res.ok) break
                val page = parseObj(res.text) ?: break
                (page["items"] as? JsonArray).orEmpty().forEach { elem ->
                    val tObj = elem as? JsonObject ?: return@forEach
                    parseWebApiTrack(tObj, fallbackAlbum = albumName, fallbackCover = albumCover)?.let { tracks += it }
                }
                next = page.str("next")?.takeIf { it.startsWith(ApiBase) }
            }
            if (tracks.isNotEmpty()) return tracks
        }
        return emptyList()
    }

    private fun readPlaylistsViaPathfinder(query: SavedQuery, maxItems: Int): List<IntegrationPlaylist>? {
        val playlists = LinkedHashMap<String, IntegrationPlaylist>()
        var likedCount: Int? = null
        var offset = 0
        var pages = 0
        while (pages++ < 40 && playlists.size < maxItems) {
            val page = runPathfinder(query, defaultLibraryVariables(offset, 50)) ?: return if (pages == 1) null else break
            val before = playlists.size
            collectPathfinderPlaylists(page, null, playlists) { likedCount = it }
            val count = libraryPageSize(page, query.name)
            if (count <= 0 || (playlists.size == before && count < 50)) break
            offset += count
        }
        val liked = IntegrationPlaylist(
            id = LikedId,
            name = "Liked Songs",
            trackCount = likedCount,
            shareUrl = "https://open.spotify.com/collection/tracks",
            isLiked = true,
            isEditable = true,
        )
        return listOf(liked) + playlists.values
    }

    private fun readTracksViaPathfinder(query: SavedQuery, playlist: IntegrationPlaylist): List<IntegrationTrack>? {
        val uri = if (playlist.isLiked) null else "spotify:playlist:${playlist.id}"
        val tracks = mutableListOf<IntegrationTrack>()
        var offset = 0
        var pages = 0
        while (pages++ < MaxPages) {
            val vars = buildJsonObject {
                put("offset", offset)
                put("limit", 100)
                if (uri != null) put("uri", uri)
                if (query.name == "fetchPlaylist" || query.name == "fetchPlaylistWithGatedEntityRelations") {
                    put("enableWatchFeedEntrypoint", false)
                }
            }
            val page = runPathfinder(query, vars) ?: return if (pages == 1) null else tracks
            val items = trackPageItems(page, playlist.isLiked)
            val found = mutableListOf<IntegrationTrack>()
            if (items != null) {
                items.forEach { item ->
                    val addedAt = parseIsoMs(item.path("addedAt")?.let { (it as? JsonObject)?.str("isoString") ?: (it as? JsonPrimitive)?.contentOrNull })
                    val sub = mutableListOf<IntegrationTrack>()
                    collectPathfinderTracks(item, null, sub)
                    sub.forEach { found += it.copy(addedAtMs = addedAt) }
                }
            } else {
                collectPathfinderTracks(page["data"] ?: page, null, found)
            }
            if (found.isEmpty()) break
            tracks += found
            val pageCount = items?.size ?: found.size
            val total = trackPageTotal(page, playlist.isLiked)
            offset += pageCount
            if (pageCount == 0 || (total != null && offset >= total)) break
        }
        return tracks
    }

    private fun queryPathfinderProfile(): IntegrationProfile? {
        val query = pathfinderQueries["profileAttributes"] ?: return null
        val page = runPathfinder(query, JsonObject(emptyMap())) ?: return null
        val prof = page.path("data", "me", "profile") as? JsonObject ?: return null
        val name = prof.str("name") ?: prof.str("username") ?: return null
        val handle = prof.str("username")
        val avatar = largestImage(prof.path("avatar", "sources") as? JsonArray)
        return IntegrationProfile(
            displayName = name,
            handle = handle,
            avatarUrl = avatar,
            profileUrl = handle?.let { "https://open.spotify.com/user/$it" },
        )
    }

    private fun runPathfinder(query: SavedQuery, variables: JsonObject): JsonObject? {
        val token = ensureToken() ?: return null
        val ct = ensureClientToken()
        val extensions = buildJsonObject {
            putJsonObject("persistedQuery") {
                put("version", 1)
                put("sha256Hash", query.hash)
            }
        }
        val headers = buildMap {
            put("Authorization", "Bearer $token")
            put("Accept", "application/json")
            put("Origin", "https://open.spotify.com")
            put("Referer", "https://open.spotify.com/")
            put("User-Agent", DesktopUserAgent)
            ct?.let { put("client-token", it) }
            appPlatform?.let { put("app-platform", it) }
            appVersion?.let { put("spotify-app-version", it) }
        }
        val resp = runCatching {
            if (query.post) {
                val body = buildJsonObject {
                    put("variables", variables)
                    put("operationName", query.name)
                    put("extensions", extensions)
                }.toString().toByteArray()
                host.http(HttpRequest(query.url, method = "POST", headers = headers, body = body, contentType = "application/json"))
            } else {
                val url = "${query.url}?operationName=${enc(query.name)}&variables=${enc(variables.toString())}&extensions=${enc(extensions.toString())}"
                host.http(HttpRequest(url, headers = headers))
            }
        }.getOrNull() ?: return null
        if (!resp.ok) return null
        val obj = parseObj(resp.text) ?: return null
        return if (obj["data"] is JsonObject) obj else null
    }

    private fun ensureToken(): String? {
        val expiryMs = host.storage.get(KeyOAuthExpiryMs)?.toLongOrNull() ?: 0L
        if (expiryMs > 0L && System.currentTimeMillis() >= expiryMs - 120_000L) {
            val refreshed = runCatching { oauthTokenRefresher?.invoke() }.getOrNull()
            if (!refreshed.isNullOrBlank()) return refreshed
        }
        accessToken?.let { return it }
        val refreshed = runCatching { oauthTokenRefresher?.invoke() }.getOrNull()
        if (!refreshed.isNullOrBlank()) return refreshed
        return if (refreshAccessTokenFromCookie()) accessToken else null
    }

    private fun refreshAccessTokenFromCookie(): Boolean {
        val pkceRefreshed = runCatching { oauthTokenRefresher?.invoke() }.getOrNull()
        if (!pkceRefreshed.isNullOrBlank()) return true
        val cookie = spDc ?: return false
        val headers = mapOf(
            "Cookie" to "sp_dc=$cookie",
            "User-Agent" to DesktopUserAgent,
            "Accept" to "application/json",
            "Origin" to "https://open.spotify.com",
            "Referer" to "https://open.spotify.com/",
        )
        // 1. Try /get_access_token
        val res = runCatching {
            host.http(HttpRequest("https://open.spotify.com/get_access_token?reason=transport&productType=web-player", headers = headers))
        }.getOrNull()
        if (res != null && res.ok) {
            val obj = parseObj(res.text)
            val tok = obj?.str("accessToken")?.takeIf { it.length >= 20 }
            val anon = (obj?.get("isAnonymous") as? JsonPrimitive)?.booleanOrNull
            if (tok != null && anon != true) {
                accessToken = tok
                obj.str("clientId")?.let { clientId = it }
                host.storage.set(KeyExpired, null)
                tokenVerified = true
                return true
            }
        }
        // 2. Try reading inline <script id="session"> on open.spotify.com
        val page = runCatching {
            host.http(HttpRequest("https://open.spotify.com/", headers = headers + ("Accept" to "text/html")))
        }.getOrNull()
        if (page != null && page.ok) {
            val sessionRaw = SessionScriptRegex.find(page.text)?.groupValues?.get(1)
            val session = sessionRaw?.let(::parseObj)
            val tok = session?.str("accessToken")?.takeIf { it.length >= 20 }
            val anon = (session?.get("isAnonymous") as? JsonPrimitive)?.booleanOrNull
            if (tok != null && anon != true) {
                accessToken = tok
                session.str("clientId")?.let { clientId = it }
                host.storage.set(KeyExpired, null)
                tokenVerified = true
                return true
            }
        }
        return false
    }

    private fun fetchAnonymousWebToken(): String? {
        val now = System.currentTimeMillis()
        cachedAnonToken?.takeIf { now < cachedAnonExpiryMs - 30_000 }?.let { return it }
        val res = runCatching {
            host.http(
                HttpRequest(
                    "https://open.spotify.com/get_access_token?reason=transport&productType=web-player",
                    headers = mapOf("User-Agent" to DesktopUserAgent, "Accept" to "application/json"),
                ),
            )
        }.getOrNull() ?: return null
        if (!res.ok) return null
        val obj = parseObj(res.text) ?: return null
        val tok = obj.str("accessToken")?.takeIf { it.length >= 20 } ?: return null
        cachedAnonToken = tok
        cachedAnonExpiryMs = obj.num("accessTokenExpirationTimestampMs") ?: (now + 20 * 60_000L)
        return tok
    }

    private fun ensureClientToken(): String? {
        clientToken?.takeIf { it.isNotBlank() }?.let { return it }
        val cid = clientId ?: return null
        val ver = clientVersion ?: fetchClientVersion() ?: return null
        val body = buildJsonObject {
            putJsonObject("client_data") {
                put("client_version", ver)
                put("client_id", cid)
                putJsonObject("js_sdk_data") {
                    put("device_brand", "unknown")
                    put("device_model", "unknown")
                    put("os", "windows")
                    put("os_version", "NT 10.0")
                    put("device_id", UUID.randomUUID().toString())
                    put("device_type", "computer")
                }
            }
        }.toString().toByteArray()
        val resp = runCatching {
            host.http(
                HttpRequest(
                    "https://clienttoken.spotify.com/v1/clienttoken",
                    method = "POST",
                    headers = mapOf("Accept" to "application/json", "User-Agent" to DesktopUserAgent),
                    body = body,
                    contentType = "application/json",
                ),
            )
        }.getOrNull() ?: return null
        if (!resp.ok) return null
        val granted = parseObj(resp.text)?.path("granted_token")?.let { it as? JsonObject }?.str("token")
            ?.takeIf { it.isNotBlank() } ?: return null
        clientToken = granted
        return granted
    }

    private fun fetchClientVersion(): String? {
        val resp = runCatching {
            host.http(HttpRequest("https://open.spotify.com/", headers = mapOf("User-Agent" to DesktopUserAgent)))
        }.getOrNull() ?: return null
        val raw = AppServerConfigRegex.find(resp.text)?.groupValues?.get(1)?.trim() ?: return null
        val decoded = runCatching { String(Base64.getDecoder().decode(raw), Charsets.UTF_8) }.getOrNull() ?: return null
        return parseObj(decoded)?.str("clientVersion")?.takeIf { it.isNotBlank() }?.also { clientVersion = it }
    }

    private fun webApiGet(url: String, retryRefresh: Boolean): HttpResponse? {
        val tok = accessToken ?: return null
        val first = httpGetWithToken(url, tok)
        if (first.code == 401 && retryRefresh && refreshAccessTokenFromCookie()) {
            val fresh = accessToken ?: return first
            return httpGetWithToken(url, fresh)
        }
        return first
    }

    private fun webApiGetJson(url: String): JsonObject? {
        val res = webApiGet(url, retryRefresh = true) ?: return null
        return if (res.ok) parseObj(res.text) else null
    }

    private fun httpGetWithToken(url: String, token: String): HttpResponse =
        runCatching {
            host.http(
                HttpRequest(
                    url = url,
                    headers = mapOf(
                        "Authorization" to "Bearer $token",
                        "Accept" to "application/json",
                        "User-Agent" to DesktopUserAgent,
                    ),
                ),
            )
        }.getOrElse { HttpResponse(599, ByteArray(0)) }

    private fun candidateMarkets(): List<String> = buildList {
        host.storage.get(KeyProfileRegion)?.takeIf { it.length == 2 }?.let { add(it.uppercase()) }
        add("US")
        add("GB")
        add("JP")
    }.distinct()

    // ---- JSON parsing helpers ------------------------------------------------------------------

    private fun parseWebApiTrack(
        obj: JsonObject,
        addedAtMs: Long? = null,
        fallbackAlbum: String? = null,
        fallbackCover: String? = null,
    ): IntegrationTrack? {
        if (obj.str("type") == "episode") return null
        val title = obj.str("name") ?: return null
        val id = obj.str("id")
        val artists = (obj["artists"] as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonObject)?.str("name") }
            .joinToString(", ")
        val albumObj = obj.obj("album")
        val album = albumObj?.str("name") ?: fallbackAlbum
        val cover = largestImage(albumObj?.get("images") as? JsonArray) ?: fallbackCover
        val isrc = obj.obj("external_ids")?.str("isrc")
        val shareUrl = obj.obj("external_urls")?.str("spotify") ?: id?.let { shareUrlFor("track", it) }
        return IntegrationTrack(
            id = id,
            title = title,
            artist = artists,
            album = album,
            durationMs = obj.num("duration_ms"),
            artworkUrl = cover,
            shareUrl = shareUrl,
            isrc = isrc,
            addedAtMs = addedAtMs,
            sourceId = id?.let { "spotify:track:$it" },
        )
    }

    private fun collectPathfinderPlaylists(
        element: JsonElement,
        parentUri: String?,
        out: MutableMap<String, IntegrationPlaylist>,
        onLikedCount: (Int) -> Unit,
    ) {
        when (element) {
            is JsonArray -> element.forEach { collectPathfinderPlaylists(it, null, out, onLikedCount) }
            is JsonObject -> {
                val uri = element.str("uri") ?: parentUri
                val name = element.str("name")
                val typename = element.str("__typename")
                if (uri == "spotify:collection:tracks" || (uri != null && uri.endsWith(":collection")) || typename == "PseudoPlaylist") {
                    element.num("count")?.let { onLikedCount(it.toInt()) }
                }
                val pid = uri?.let { PlaylistUriRegex.matchEntire(it)?.groupValues?.get(1) }
                if (pid != null && name != null) {
                    val owner = element.path("ownerV2", "data")?.let { (it as? JsonObject)?.str("name") }
                        ?: element.obj("owner")?.str("display_name")
                        ?: element.obj("owner")?.str("name")
                    val cover = largestImage((element.path("images", "items") as? JsonArray)?.firstOrNull()?.path("sources") as? JsonArray)
                        ?: largestImage(element["images"] as? JsonArray)
                    val count = (element.obj("content") ?: element.obj("tracks"))?.num("totalCount")?.toInt()
                    out.getOrPut(pid) {
                        IntegrationPlaylist(
                            id = pid,
                            name = name,
                            trackCount = count,
                            ownerName = owner,
                            artworkUrl = cover,
                            shareUrl = shareUrlFor("playlist", pid),
                        )
                    }
                    return
                }
                element.forEach { (key, value) ->
                    val childUri = if (key == "data") element.str("_uri") else null
                    collectPathfinderPlaylists(value, childUri, out, onLikedCount)
                }
            }
            else -> Unit
        }
    }

    private fun collectPathfinderAlbums(element: JsonElement, out: MutableMap<String, IntegrationAlbum>) {
        when (element) {
            is JsonArray -> element.forEach { collectPathfinderAlbums(it, out) }
            is JsonObject -> {
                val uri = element.str("uri")
                val typename = element.str("__typename")
                val albumId = uri?.takeIf { it.startsWith("spotify:album:") }?.removePrefix("spotify:album:")
                val name = element.str("name")
                if (albumId != null && name != null && (typename == null || "Album" in typename)) {
                    val artist = (element.path("artists", "items") as? JsonArray).orEmpty()
                        .mapNotNull { it.path("profile")?.let { p -> (p as? JsonObject)?.str("name") } ?: (it as? JsonObject)?.str("name") }
                        .joinToString(", ")
                    val cover = largestImage(element.path("coverArt", "sources") as? JsonArray)
                        ?: largestImage(element["images"] as? JsonArray)
                    out.getOrPut(albumId) {
                        IntegrationAlbum(
                            id = albumId,
                            name = name,
                            artist = artist,
                            artworkUrl = cover,
                            shareUrl = shareUrlFor("album", albumId),
                        )
                    }
                    return
                }
                element.values.forEach { collectPathfinderAlbums(it, out) }
            }
            else -> Unit
        }
    }

    private fun collectPathfinderTracks(element: JsonElement, parentUri: String?, out: MutableList<IntegrationTrack>) {
        when (element) {
            is JsonArray -> element.forEach { collectPathfinderTracks(it, null, out) }
            is JsonObject -> {
                val uri = element.str("uri") ?: parentUri
                val typename = element.str("__typename")
                if (typename == "Episode" || uri?.startsWith("spotify:episode:") == true) return
                val name = element.str("name")
                val isLocal = typename == "LocalTrack" || uri?.startsWith("spotify:local:") == true
                val isTrack = typename == "Track" || uri?.startsWith("spotify:track:") == true || isLocal
                if (isTrack && name != null) {
                    val artist = if (isLocal) {
                        element.str("artistName").orEmpty()
                    } else {
                        (element.path("artists", "items") as? JsonArray).orEmpty()
                            .mapNotNull {
                                (it.path("profile") as? JsonObject)?.str("name")
                                    ?: (it.path("data", "profile") as? JsonObject)?.str("name")
                                    ?: (it as? JsonObject)?.str("name")
                            }
                            .joinToString(", ")
                            .ifEmpty { element.str("artistName").orEmpty() }
                    }
                    val albumObj = element.obj("albumOfTrack") ?: element.obj("album")
                    val album = albumObj?.str("name") ?: element.str("albumName")
                    val cover = largestImage(albumObj?.path("coverArt", "sources") as? JsonArray)
                        ?: largestImage(albumObj?.get("images") as? JsonArray)
                    val dur = (element.path("trackDuration") ?: element.path("duration") ?: element.path("localTrackDuration"))
                        ?.let { (it as? JsonObject)?.num("totalMilliseconds") }
                        ?: element.num("duration_ms")
                    val trackId = uri?.takeIf { it.startsWith("spotify:track:") }?.removePrefix("spotify:track:")
                    out += IntegrationTrack(
                        id = trackId,
                        title = name,
                        artist = artist,
                        album = album,
                        durationMs = dur,
                        artworkUrl = cover,
                        shareUrl = trackId?.let { shareUrlFor("track", it) },
                        sourceId = uri?.takeIf { it.startsWith("spotify:track:") },
                    )
                    return
                }
                element.forEach { (key, value) ->
                    val childUri = if (key == "data") element.str("_uri") else null
                    collectPathfinderTracks(value, childUri, out)
                }
            }
            else -> Unit
        }
    }

    private fun bestLibraryQuery(): SavedQuery? =
        pathfinderQueries.values
            .filter { LibraryQueryRegex.matches(it.name) }
            .maxWithOrNull(
                compareBy<SavedQuery> { !it.guessed }
                    .thenBy { LibraryQueryRegex.find(it.name)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
            )

    private fun likedQueries(): List<SavedQuery> =
        pathfinderQueries.values
            .filter { it.name == "fetchLibraryTracks" || "LibraryTracks" in it.name || "LikedSongs" in it.name }
            .sortedWith(compareBy<SavedQuery> { it.guessed }.thenBy { if (it.name == "fetchLibraryTracks") 0 else 1 })

    private fun playlistQueries(): List<SavedQuery> =
        pathfinderQueries.values
            .filter { it.name.startsWith("fetchPlaylist") && "Metadata" !in it.name }
            .sortedWith(
                compareBy<SavedQuery> { it.guessed }
                    .thenBy {
                        when (it.name) {
                            "fetchPlaylistContents" -> 0
                            "fetchPlaylist" -> 1
                            "fetchPlaylistWithGatedEntityRelations" -> 2
                            else -> 3
                        }
                    },
            )

    private fun defaultLibraryVariables(offset: Int, limit: Int): JsonObject = buildJsonObject {
        put("filters", JsonArray(emptyList()))
        put("order", JsonNull)
        put("textFilter", "")
        put("features", JsonArray(listOf("LIKED_SONGS", "YOUR_EPISODES_V2").map(::JsonPrimitive)))
        put("limit", limit)
        put("offset", offset)
        put("flatten", true)
        put("expandedFolders", JsonArray(emptyList()))
        put("folderUri", JsonNull)
        put("includeFoldersWhenFlattening", true)
    }

    private fun libraryPageSize(page: JsonObject, queryName: String): Int {
        val candidates = listOf(queryName, "libraryV3", "libraryV2", "library")
        for (c in candidates) {
            val items = page.path("data", "me", c, "items") as? JsonArray
            if (items != null) return items.size
        }
        return 0
    }

    private fun trackPageItems(page: JsonObject, isLiked: Boolean): JsonArray? {
        val paths = if (isLiked) {
            listOf(
                arrayOf("data", "me", "library", "tracks", "items"),
                arrayOf("data", "me", "libraryV3", "tracks", "items"),
                arrayOf("data", "me", "tracks", "items"),
            )
        } else {
            listOf(
                arrayOf("data", "playlistV2", "content", "items"),
                arrayOf("data", "playlist", "content", "items"),
                arrayOf("data", "playlistV2", "tracks", "items"),
                arrayOf("data", "playlist", "tracks", "items"),
            )
        }
        return paths.firstNotNullOfOrNull { page.path(*it) as? JsonArray }
    }

    private fun trackPageTotal(page: JsonObject, isLiked: Boolean): Int? {
        val paths = if (isLiked) {
            listOf(
                arrayOf("data", "me", "library", "tracks"),
                arrayOf("data", "me", "libraryV3", "tracks"),
                arrayOf("data", "me", "tracks"),
            )
        } else {
            listOf(
                arrayOf("data", "playlistV2", "content"),
                arrayOf("data", "playlist", "content"),
                arrayOf("data", "playlistV2", "tracks"),
                arrayOf("data", "playlist", "tracks"),
            )
        }
        return paths.firstNotNullOfOrNull { (page.path(*it) as? JsonObject)?.num("totalCount")?.toInt() }
    }

    private fun saveProfile(
        displayName: String,
        handle: String?,
        avatar: String?,
        region: String?,
        plan: String?,
        profileUrl: String?,
    ) {
        host.storage.set(KeyProfileName, displayName)
        host.storage.set(KeyProfileHandle, handle)
        host.storage.set(KeyProfileAvatar, avatar)
        host.storage.set(KeyProfileRegion, region)
        host.storage.set(KeyProfilePlan, plan)
        host.storage.set(KeyProfileUrl, profileUrl)
        host.storage.set(KeyAccountLabel, formatAccountLabel(displayName, region, plan))
        host.storage.set(KeyExpired, null)
        tokenVerified = true
    }

    private fun formatAccountLabel(name: String, region: String?, plan: String?): String =
        listOfNotNull(name.takeIf { it.isNotBlank() }, plan, region).joinToString(" · ").ifBlank { "Signed in" }

    private fun loadSavedQueries() {
        val raw = host.storage.get(KeyQueries) ?: return
        runCatching {
            json.decodeFromString<List<SavedQuery>>(raw).forEach { pathfinderQueries[it.name] = it }
        }
    }

    private fun persistSavedQueries() {
        runCatching {
            host.storage.set(KeyQueries, json.encodeToString(pathfinderQueries.values.toList()))
        }
    }

    private fun parseObj(raw: String): JsonObject? =
        runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull()

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.num(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
    private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

    private fun JsonElement.path(vararg keys: String): JsonElement? {
        var cur: JsonElement? = this
        for (k in keys) {
            cur = (cur as? JsonObject)?.get(k) ?: return null
        }
        return cur
    }

    private fun largestImage(array: JsonArray?): String? = array.orEmpty()
        .mapNotNull { it as? JsonObject }
        .maxByOrNull { it.num("width") ?: 0L }
        ?.str("url")

    private fun parseIsoMs(iso: String?): Long? {
        if (iso.isNullOrBlank()) return null
        return runCatching { Instant.parse(iso).toEpochMilli() }.getOrNull()
            ?: runCatching { OffsetDateTime.parse(iso).toInstant().toEpochMilli() }.getOrNull()
    }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    companion object {
        const val Id = ServiceIds.SPOTIFY
        const val LikedId = "spotify:liked"
        const val HeaderSpotifyToken = "mochy-spotify-token"
        const val HeaderWebPlayerQuery = "mochy-web-player-query"
        const val HeaderSpotifyCookie = ServiceHeaders.SPOTIFY_COOKIE

        private const val ApiBase = "https://api.spotify.com/v1"
        private const val MaxPages = 200
        private const val MissTtlMs = 20L * 60 * 1000
        private const val DesktopUserAgent =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/136.0.0.0 Safari/537.36"

        private val LibraryQueryRegex = Regex("""^libraryV(\d+)$""")
        private val PlaylistUriRegex = Regex("""^spotify:(?:user:[^:]+:)?playlist:([A-Za-z0-9]+)$""")
        internal val SpotifyUrlRegex = Regex(
            """(?:open\.spotify\.com/(?:intl-[a-zA-Z-]+/)?(?:embed/)?(?:user/[^/?#]+/)?|spotify:(?:user:[^:]+:)?)(playlist|album|track)[/:]([A-Za-z0-9]{22})""",
            RegexOption.IGNORE_CASE,
        )
        private val NextDataRegex = Regex(
            """<script[^>]*id="?_?_NEXT_DATA__"?[^>]*>(.*?)</script>""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )
        private val InitialStateRegex = Regex(
            """<script[^>]*id="?initial-state"?[^>]*>(.*?)</script>""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )
        private val SessionScriptRegex = Regex(
            """<script[^>]*id="?session"?[^>]*>(.*?)</script>""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )
        private val AppServerConfigRegex = Regex(
            """<script[^>]*id="?appServerConfig"?[^>]*>([^<]+)</script>""",
            RegexOption.IGNORE_CASE,
        )

        private const val KeyAccessToken = "access_token"
        private const val KeyOAuthExpiryMs = "oauth_expiry_ms"
        private const val KeySpDc = "sp_dc"
        private const val KeyClientToken = "client_token"
        private const val KeyClientId = "client_id"
        private const val KeyClientVersion = "client_version"
        private const val KeyAppPlatform = "app_platform"
        private const val KeyAppVersion = "app_version"
        private const val KeyVerified = "verified"
        private const val KeyExpired = "expired"
        private const val KeyAccountLabel = "account_label"
        private const val KeyProfileName = "profile_name"
        private const val KeyProfileHandle = "profile_handle"
        private const val KeyProfileAvatar = "profile_avatar"
        private const val KeyProfileRegion = "profile_region"
        private const val KeyProfilePlan = "profile_plan"
        private const val KeyProfileUrl = "profile_url"
        private const val KeyQueries = "queries_json"

        private val AllStorageKeys = listOf(
            KeyAccessToken, KeyOAuthExpiryMs, KeySpDc, KeyClientToken, KeyClientId, KeyClientVersion,
            KeyAppPlatform, KeyAppVersion, KeyVerified, KeyExpired, KeyAccountLabel,
            KeyProfileName, KeyProfileHandle, KeyProfileAvatar, KeyProfileRegion,
            KeyProfilePlan, KeyProfileUrl, KeyQueries,
        )

        private val DefaultSpotifyCategories = listOf(
            IntegrationCategory("pop", "Pop", colorHex = 0xFF148A08, query = "pop"),
            IntegrationCategory("latin", "Latina", colorHex = 0xFFE13300, query = "latin"),
            IntegrationCategory("hiphop", "Hip-Hop", colorHex = 0xFFBC5900, query = "hip hop"),
            IntegrationCategory("rock", "Rock", colorHex = 0xFFE91429, query = "rock"),
            IntegrationCategory("electronic", "Electrónica", colorHex = 0xFF006450, query = "electronic"),
            IntegrationCategory("indie", "Indie", colorHex = 0xFF608108, query = "indie"),
            IntegrationCategory("chill", "Chill", colorHex = 0xFF477D95, query = "chill"),
            IntegrationCategory("workout", "Entrenamiento", colorHex = 0xFF777777, query = "workout"),
        )

    }
}
