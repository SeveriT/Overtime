package fi.severi.overtime.data

import fi.severi.overtime.model.LibraryItem
import fi.severi.overtime.model.LibraryKind
import fi.severi.overtime.model.WatchProgress
import io.ktor.client.HttpClient
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.encodeURLParameter
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** Settings > Trakt: the user's own API app, the sign-in, and what to send. Kept in trakt.json. */
@Serializable
data class TraktConfig(
    val clientId: String = "",
    /** New Trakt apps (PKCE) get no secret; older ones do. Sent only when set. */
    val clientSecret: String = "",
    val accessToken: String = "",
    val refreshToken: String = "",
    /** Epoch ms. */
    val expiresAt: Long = 0,
    val username: String = "",
    /** Scrobble start/pause/stop, so Trakt shows what's playing and keeps progress. */
    val scrobble: Boolean = true,
    /** A movie or episode played past 80 % goes to the Trakt history. */
    val markWatched: Boolean = true,
) {
    val hasApp: Boolean get() = clientId.isNotBlank()
    val signedIn: Boolean get() = hasApp && accessToken.isNotBlank()
}

/** A movie's or show's ids on Trakt; [trakt] is enough for every call. */
@Serializable
data class TraktIds(val trakt: Long, val slug: String? = null, val imdb: String? = null, val tmdb: Long? = null)

/** A movie or show on the Trakt watchlist. */
data class TraktTitle(val kind: LibraryKind, val title: String, val year: Int?, val ids: TraktIds)

/** A watchlist title and the library items that are it (a provider may list one title twice). */
data class WatchlistMatch(val title: TraktTitle, val items: List<LibraryItem>)

/** The code to enter at [verificationUrl] to sign in (OAuth device flow). */
data class TraktDeviceCode(
    val deviceCode: String,
    val userCode: String,
    val verificationUrl: String,
    val intervalSec: Int,
    val expiresAt: Long,
)

enum class TraktSignIn { PENDING, SLOW_DOWN, DONE, DENIED, EXPIRED, FAILED }

/**
 * Finds watchlist titles in a library. Providers decorate names ("EN - Dune (2021) 4K", "|FI| Dune"),
 * so names are cleaned and compared loosely; an IMDb or TMDB id, when known, wins over the name.
 * Same rules as Overtime for Android.
 */
object TraktMatch {
    fun match(watchlist: List<TraktTitle>, library: List<LibraryItem>): List<WatchlistMatch> {
        val byTmdb = library.filter { it.tmdbId != null }.groupBy { it.tmdbId }
        val byImdb = library.filter { it.imdbId != null }.groupBy { it.imdbId }
        val byKey = library.groupBy { key(it.name) }
        return watchlist.map { title ->
            val byId = title.ids.tmdb?.toString()?.let { byTmdb[it] }.orEmpty() +
                title.ids.imdb?.let { byImdb[it] }.orEmpty()
            val items = byId.ifEmpty { byKey[key(title.title)].orEmpty().filter { yearFits(it, title.year) } }
            WatchlistMatch(title, items.distinctBy { it.id })
        }
    }

    /** No year on either side fits; else a year off by one still does (release vs premiere). */
    private fun yearFits(item: LibraryItem, year: Int?): Boolean {
        val itemYear = item.year?.take(4)?.toIntOrNull() ?: YEAR_IN_NAME.find(item.name)?.value?.toIntOrNull()
        return year == null || itemYear == null || abs(itemYear - year) <= 1
    }

    /** The title without provider tags, year and quality: what to search Trakt for. */
    fun cleanTitle(name: String): String {
        var text = name.trim()
        while (true) {
            val stripped = LEADING_TAG.replaceFirst(text, "").trim()
            if (stripped == text || stripped.isEmpty()) break
            text = stripped
        }
        while (true) {
            val stripped = TRAILING_TAG.replaceFirst(text, "").trim()
            if (stripped == text || stripped.isEmpty()) break
            text = stripped
        }
        return text
    }

    /** Compare form: no accents, case, punctuation or leading "The". */
    fun key(name: String): String {
        val plain = foldAccents(cleanTitle(name)).lowercase().replace("&", " and ")
        return plain.replace(NON_ALNUM, " ").trim().removePrefix("the ").replace(" ", "")
    }

    /** "EN - ", "|FI| ", "[4K] ", "NF: " before the title. */
    private val LEADING_TAG = Regex("""^(?:[\[|(][^\])|]{1,16}[\])|]\s*[-:|]?|[A-Z0-9+]{2,5}\s*[-:|•]\s)""")

    /** "(2021)", "- 2021", "[MULTI-SUB]", "4K", "1080p" after the title. */
    private val TRAILING_TAG = Regex(
        """(?:\s*[\[(][^\])]*[\])]|\s+-?\s*(?:19|20)\d{2}|\s+(?:4K|UHD|FHD|HD|SD|HEVC|H265|""" +
            """1080p|720p|2160p|MULTI(?:-?SUB)?|SUB|DUB|HDR)|\s*[-|:]\s*)$""",
        RegexOption.IGNORE_CASE,
    )
    private val YEAR_IN_NAME = Regex("""(?<=\()(?:19|20)\d{2}(?=\))""")
    private val NON_ALNUM = Regex("""[^a-z0-9]+""")
}

/**
 * Trakt (api.trakt.tv) for Movies & series: the watchlist, and scrobbling what plays. The user registers
 * their own API app; its keys and the sign-in live in trakt.json next to the settings, and aren't part
 * of the settings themselves.
 */
class Trakt(private val store: FileStore) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; coerceInputValues = true }
    private val client: HttpClient = createHttpClient("Overtime for Windows")

    private val _config = MutableStateFlow(
        runCatching { store.readText(CONFIG)?.let { json.decodeFromString<TraktConfig>(it) } }.getOrNull() ?: TraktConfig(),
    )
    val config: StateFlow<TraktConfig> = _config.asStateFlow()

    /** Titles already found on Trakt, by "<source>:<kind>:<item id>". */
    private val ids: MutableMap<String, TraktIds> =
        (runCatching { store.readText(IDS)?.let { json.decodeFromString<Map<String, TraktIds>>(it) } }.getOrNull() ?: emptyMap())
            .toMutableMap()
    private val idsLock = Any()
    private val tokenLock = Mutex()

    /** Scrobbles go out one at a time, in order. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))

    private var watchlistCache: Pair<Long, List<TraktTitle>>? = null

    // ---- settings ------------------------------------------------------------------------

    fun setApp(clientId: String, clientSecret: String) {
        val id = clientId.trim()
        val secret = clientSecret.trim()
        updateConfig {
            if (it.clientId == id && it.clientSecret == secret) it
            // Tokens belong to the old app.
            else TraktConfig(clientId = id, clientSecret = secret, scrobble = it.scrobble, markWatched = it.markWatched)
        }
    }

    fun setScrobble(enabled: Boolean) = updateConfig { it.copy(scrobble = enabled) }

    fun setMarkWatched(enabled: Boolean) = updateConfig { it.copy(markWatched = enabled) }

    fun signOut() {
        val config = _config.value
        updateConfig { it.copy(accessToken = "", refreshToken = "", expiresAt = 0, username = "") }
        watchlistCache = null
        if (config.accessToken.isBlank()) return
        scope.launch {
            runCatching {
                post("/oauth/revoke", buildJsonObject {
                    put("token", config.accessToken)
                    put("client_id", config.clientId)
                    putSecret(config)
                }, auth = false)
            }
        }
    }

    private fun updateConfig(change: (TraktConfig) -> TraktConfig) {
        _config.update(change)
        runCatching { store.writeText(CONFIG, json.encodeToString(TraktConfig.serializer(), _config.value)) }
    }

    // ---- sign-in (device flow) ------------------------------------------------------------

    suspend fun startSignIn(): TraktDeviceCode {
        val config = _config.value
        val response = post("/oauth/device/code", buildJsonObject { put("client_id", config.clientId) }, auth = false)
        if (response.code !in 200..299) throw IllegalStateException(errorText(response.code))
        val obj = json.parseToJsonElement(response.body).jsonObject
        return TraktDeviceCode(
            deviceCode = obj.str("device_code"),
            userCode = obj.str("user_code"),
            verificationUrl = obj.str("verification_url").ifBlank { "https://trakt.tv/activate" },
            intervalSec = obj.long("interval")?.toInt() ?: 5,
            expiresAt = nowMillis() + (obj.long("expires_in") ?: 600L) * 1000,
        )
    }

    /** One poll: whether the code has been entered yet. */
    suspend fun checkSignIn(code: TraktDeviceCode): TraktSignIn {
        val config = _config.value
        val response = try {
            post("/oauth/device/token", buildJsonObject {
                put("code", code.deviceCode)
                put("client_id", config.clientId)
                putSecret(config)
            }, auth = false)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return TraktSignIn.PENDING
        }
        return when (response.code) {
            200 -> {
                saveTokens(json.parseToJsonElement(response.body).jsonObject)
                loadUsername()
                TraktSignIn.DONE
            }
            400 -> TraktSignIn.PENDING
            429 -> TraktSignIn.SLOW_DOWN
            410 -> TraktSignIn.EXPIRED
            418 -> TraktSignIn.DENIED
            else -> TraktSignIn.FAILED
        }
    }

    private fun saveTokens(obj: JsonObject) {
        val created = obj.long("created_at")?.times(1000) ?: nowMillis()
        val expiresIn = obj.long("expires_in") ?: (24 * 60 * 60L)
        updateConfig {
            it.copy(accessToken = obj.str("access_token"), refreshToken = obj.str("refresh_token"), expiresAt = created + expiresIn * 1000)
        }
    }

    private suspend fun loadUsername() {
        runCatching {
            val response = get("/users/settings")
            if (response.code == 200) {
                val user = json.parseToJsonElement(response.body).jsonObject["user"] as? JsonObject
                val name = user?.str("name")?.ifBlank { null } ?: user?.str("username").orEmpty()
                updateConfig { it.copy(username = name) }
            }
        }
    }

    /** Renews the sign-in a day before it runs out (or now, after a 401). */
    private suspend fun ensureFreshToken(force: Boolean = false): Boolean = tokenLock.withLock {
        val config = _config.value
        if (!config.signedIn) return false
        if (!force && config.expiresAt - nowMillis() > REFRESH_AHEAD_MS) return true
        if (config.refreshToken.isBlank()) return false
        val response = runCatching {
            post("/oauth/token", buildJsonObject {
                put("refresh_token", config.refreshToken)
                put("client_id", config.clientId)
                putSecret(config)
                put("redirect_uri", "urn:ietf:wg:oauth:2.0:oob")
                put("grant_type", "refresh_token")
            }, auth = false)
        }.getOrNull() ?: return config.expiresAt > nowMillis()
        if (response.code == 200) {
            saveTokens(json.parseToJsonElement(response.body).jsonObject)
            return true
        }
        // The refresh token was turned down: sign in again.
        if (response.code in 400..403) updateConfig { it.copy(accessToken = "", refreshToken = "", expiresAt = 0) }
        return false
    }

    /** An authorised call, renewing the sign-in once if Trakt turns the token down. */
    private suspend fun authed(call: suspend () -> Response): Response? {
        if (!ensureFreshToken()) return null
        val first = call()
        if (first.code != 401) return first
        if (!ensureFreshToken(force = true)) return first
        return call()
    }

    // ---- watchlist -------------------------------------------------------------------------

    /** The watchlist, movies and shows, newest added first; kept for a few minutes. */
    suspend fun watchlist(force: Boolean = false): List<TraktTitle> {
        val cached = watchlistCache
        if (!force && cached != null && nowMillis() - cached.first < WATCHLIST_TTL_MS) return cached.second
        val titles = listOf(LibraryKind.MOVIES to "movies", LibraryKind.SERIES to "shows").flatMap { (kind, type) ->
            val response = authed { get("/sync/watchlist/$type/added?limit=1000") }
                ?: throw IllegalStateException("Sign in to Trakt in Settings")
            if (response.code != 200) throw IllegalStateException(errorText(response.code))
            parseTitles(response.body, kind)
        }
        watchlistCache = nowMillis() to titles
        return titles
    }

    /** Watchlist titles of [kind], each with the items of [library] that are it. */
    suspend fun watchlistIn(sourceId: String, kind: LibraryKind, library: List<LibraryItem>, force: Boolean = false): List<WatchlistMatch> {
        val matches = TraktMatch.match(watchlist(force).filter { it.kind == kind }, library)
        // Remembered so playing one scrobbles the right title without a search.
        synchronized(idsLock) {
            matches.forEach { match -> match.items.forEach { ids["$sourceId:$kind:${it.id}"] = match.title.ids } }
        }
        saveIds()
        return matches
    }

    private fun parseTitles(body: String, kind: LibraryKind): List<TraktTitle> {
        val key = if (kind == LibraryKind.MOVIES) "movie" else "show"
        return (json.parseToJsonElement(body) as? JsonArray).orEmpty().mapNotNull { element ->
            val media = (element as? JsonObject)?.get(key) as? JsonObject ?: return@mapNotNull null
            val ids = parseIds(media["ids"]) ?: return@mapNotNull null
            TraktTitle(kind, media.str("title"), media.long("year")?.toInt(), ids)
        }
    }

    private fun parseIds(element: JsonElement?): TraktIds? {
        val obj = element as? JsonObject ?: return null
        return TraktIds(
            trakt = obj.long("trakt") ?: return null,
            slug = obj.str("slug").ifBlank { null },
            imdb = obj.str("imdb").ifBlank { null },
            tmdb = obj.long("tmdb"),
        )
    }

    // ---- scrobbling ------------------------------------------------------------------------
    // The same rules as on Android (taken from Nuvio's Trakt scrobbler): a pause is sent as a stop
    // (Trakt keeps it as paused progress below 80 %), a start past 80 % is skipped (resuming the
    // credits isn't a new watch), one playback counts as watched once, and repeats within a few
    // seconds are dropped.

    private data class Stamp(val action: String, val key: String, val progress: Float, val at: Long)

    private var lastStamp: Stamp? = null

    /** The title whose finish was already sent, until it's started again from below 80 %. */
    private var completedKey: String? = null

    /** [entry] started, resumed or was seeked, at [progress] percent. */
    fun onPlaying(entry: WatchProgress, progress: Float) = scrobble(entry, START, progress)

    fun onPaused(entry: WatchProgress, progress: Float) = scrobble(entry, STOP, progress)

    /** [entry] was closed, switched away from or played to the end. */
    fun onStopped(entry: WatchProgress, progress: Float) = scrobble(entry, STOP, progress)

    /** The app is closing: sends the last stop and waits for it (the caller bounds the wait). */
    suspend fun finish(entry: WatchProgress, progress: Float) {
        scrobble(entry, STOP, progress)?.join()
    }

    private fun scrobble(entry: WatchProgress, action: String, progress: Float) = run {
        val config = _config.value
        if (!config.signedIn || (!config.scrobble && !config.markWatched)) return@run null
        if (entry.episodeId != null && (entry.season == null || entry.episode == null)) return@run null
        val percent = progress.coerceIn(0f, 100f)
        scope.launch {
            try {
                val completes = action == STOP && percent >= WATCHED_PERCENT
                if (action == START) {
                    if (percent >= WATCHED_PERCENT) return@launch
                    if (completedKey == entry.key) completedKey = null
                }
                if (completes && completedKey == entry.key) return@launch
                if (isRepeat(action, entry.key, percent)) return@launch
                val target = target(entry) ?: return@launch
                val sent = config.scrobble && sendScrobble(action, target, percent)
                if (sent) {
                    lastStamp = Stamp(action, entry.key, percent, nowMillis())
                } else if (completes && config.markWatched) {
                    // Scrobbling off, or Trakt didn't take it: add the watch to the history.
                    addToHistory(entry, target)
                }
                if (completes) {
                    completedKey = entry.key
                    watchlistCache = null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Offline or Trakt down: playback is unaffected.
            }
        }
    }

    private fun isRepeat(action: String, key: String, progress: Float): Boolean {
        val last = lastStamp ?: return false
        if (last.key != key) return false
        // A stop after a start always goes out: Trakt has to hear playback ended.
        if (action == STOP && last.action == START) return false
        return last.action == action && nowMillis() - last.at < REPEAT_WINDOW_MS && abs(last.progress - progress) <= REPEAT_PROGRESS
    }

    /** Sends one scrobble; a stop is retried, since it's the one that records the watch. */
    private suspend fun sendScrobble(action: String, target: Map<String, JsonElement>, percent: Float): Boolean {
        val body = buildJsonObject {
            target.forEach { (k, v) -> put(k, v) }
            put("progress", percent)
        }
        val attempts = if (action == STOP) STOP_ATTEMPTS else 1
        repeat(attempts) { attempt ->
            val response = try {
                authed { post("/scrobble/$action", body) } ?: return false
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            // 409: the same scrobble went through moments ago, which counts.
            if (response != null && (response.code in 200..299 || response.code == 409)) return true
            if (response != null && response.code !in 500..599) return false
            if (attempt < attempts - 1) delay(if ((response?.code ?: 0) in 502..504) 5_000L else 1_500L * (attempt + 1))
        }
        return false
    }

    /** {"movie": {...}} or {"show": {...}, "episode": {...}} for [entry]. */
    private suspend fun target(entry: WatchProgress): Map<String, JsonElement>? {
        val ids = idsFor(entry) ?: return null
        val media = buildJsonObject {
            put("title", TraktMatch.cleanTitle(entry.title))
            put("ids", buildJsonObject { put("trakt", ids.trakt) })
        }
        if (entry.episodeId == null) return mapOf("movie" to media)
        return mapOf(
            "show" to media,
            "episode" to buildJsonObject {
                put("season", entry.season ?: 0)
                put("number", entry.episode ?: 0)
            },
        )
    }

    private suspend fun addToHistory(entry: WatchProgress, target: Map<String, JsonElement>) {
        val body = if (entry.episodeId == null) {
            buildJsonObject { put("movies", buildJsonArray { add(target.getValue("movie")) }) }
        } else {
            val show = target.getValue("show").jsonObject
            val season = buildJsonObject {
                put("number", entry.season ?: 0)
                put("episodes", buildJsonArray { add(buildJsonObject { put("number", entry.episode ?: 0) }) })
            }
            buildJsonObject {
                put("shows", buildJsonArray {
                    add(buildJsonObject {
                        show.forEach { (k, v) -> put(k, v) }
                        put("seasons", buildJsonArray { add(season) })
                    })
                })
            }
        }
        authed { post("/sync/history", body) }
        watchlistCache = null
    }

    /** The Trakt title [entry] is: from the watchlist, else an id lookup, else a name search. */
    private suspend fun idsFor(entry: WatchProgress): TraktIds? {
        val key = "${entry.sourceId}:${entry.kind}:${entry.itemId}"
        synchronized(idsLock) { ids[key] }?.let { return it }
        val type = if (entry.kind == LibraryKind.MOVIES) "movie" else "show"
        val found = entry.imdbId?.takeIf { it.startsWith("tt") }?.let { searchFirst("/search/imdb/$it?type=$type", type) }
            ?: entry.tmdbId?.takeIf { it.all(Char::isDigit) }?.let { searchFirst("/search/tmdb/$it?type=$type", type) }
            ?: searchFirst("/search/$type?query=${TraktMatch.cleanTitle(entry.title).encodeURLParameter()}&fields=title", type)
            ?: return null
        synchronized(idsLock) { ids[key] = found }
        saveIds()
        return found
    }

    private suspend fun searchFirst(path: String, type: String): TraktIds? {
        val response = get(path)
        if (response.code != 200) return null
        val first = (json.parseToJsonElement(response.body) as? JsonArray)?.firstOrNull() as? JsonObject
        return parseIds((first?.get(type) as? JsonObject)?.get("ids"))
    }

    private fun saveIds() {
        val snapshot = synchronized(idsLock) { HashMap(ids) }
        runCatching { store.writeText(IDS, json.encodeToString(MapSerializer(String.serializer(), TraktIds.serializer()), snapshot)) }
    }

    // ---- http ------------------------------------------------------------------------------

    private class Response(val code: Int, val body: String)

    private suspend fun get(path: String): Response = withContext(Dispatchers.Default) {
        client.get(API + path) { headers(auth = true) }.toResponse()
    }

    private suspend fun post(path: String, body: JsonObject, auth: Boolean = true): Response = withContext(Dispatchers.Default) {
        client.post(API + path) {
            headers(auth)
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(JsonObject.serializer(), body))
        }.toResponse()
    }

    private fun HttpRequestBuilder.headers(auth: Boolean) {
        val config = _config.value
        // Trakt's error codes are answers here (400 = still waiting for the code), not failures.
        expectSuccess = false
        header("trakt-api-version", "2")
        header("trakt-api-key", config.clientId)
        if (auth && config.accessToken.isNotBlank()) header("Authorization", "Bearer ${config.accessToken}")
    }

    private suspend fun HttpResponse.toResponse() = Response(status.value, bodyAsText())

    private fun JsonObjectBuilder.putSecret(config: TraktConfig) {
        if (config.clientSecret.isNotBlank()) put("client_secret", config.clientSecret)
    }

    private fun errorText(code: Int) = when (code) {
        401, 403 -> "Trakt rejected the Client ID"
        429 -> "Trakt is busy, try again in a moment"
        in 500..599 -> "Trakt is down (HTTP $code)"
        else -> "Trakt error (HTTP $code)"
    }

    private fun JsonObject.str(key: String): String = (get(key) as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()

    private fun JsonObject.long(key: String): Long? = (get(key) as? JsonPrimitive)?.longOrNull

    private companion object {
        const val API = "https://api.trakt.tv"
        const val CONFIG = "trakt.json"
        const val IDS = "trakt_ids.json"
        const val REFRESH_AHEAD_MS = 24 * 60 * 60_000L
        const val WATCHLIST_TTL_MS = 5 * 60_000L

        /** Trakt's own line: a scrobble stop past this marks it watched. */
        const val WATCHED_PERCENT = 80f
        const val START = "start"
        const val STOP = "stop"
        const val STOP_ATTEMPTS = 3
        const val REPEAT_WINDOW_MS = 8_000L
        const val REPEAT_PROGRESS = 1.5f
    }
}
