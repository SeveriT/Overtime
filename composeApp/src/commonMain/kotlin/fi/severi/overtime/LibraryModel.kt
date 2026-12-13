package fi.severi.overtime

import fi.severi.overtime.data.Repository
import fi.severi.overtime.model.LibraryCategory
import fi.severi.overtime.model.LibraryItem
import fi.severi.overtime.model.LibraryKind
import fi.severi.overtime.model.MovieDetails
import fi.severi.overtime.model.SeriesDetails
import fi.severi.overtime.model.Source
import fi.severi.overtime.model.SourceType
import fi.severi.overtime.data.LOCAL_SOURCE
import fi.severi.overtime.data.LocalIndex
import fi.severi.overtime.data.LocalLibraryParser
import fi.severi.overtime.data.Trakt
import fi.severi.overtime.data.scanLocalFolders
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * State for the Movies & Series library of Xtream sources.
 *
 * The home page shows one row per category; each row loads when it first scrolls into view (a few at a
 * time). "See all" opens a category as a grid. Everything fetched is kept in memory for the session.
 */
class LibraryModel(
    private val repo: Repository,
    private val scope: CoroutineScope,
    private val sources: StateFlow<List<Source>>,
    private val localFolders: () -> List<String>,
    private val localArtworkOnline: () -> Boolean,
    private val trakt: Trakt,
) {
    val visible = MutableStateFlow(false)

    /** Showing the user's own files instead of a provider's movies or series. */
    val localMode = MutableStateFlow(false)

    /** The scanned local collection; null until the first scan. */
    val localIndex = MutableStateFlow<LocalIndex?>(null)
    val localScanning = MutableStateFlow(false)
    private var scanJob: Job? = null
    private var artJob: Job? = null
    val kind = MutableStateFlow(LibraryKind.MOVIES)
    val sourceId = MutableStateFlow<String?>(null)
    val categories = MutableStateFlow<List<LibraryCategory>>(emptyList())

    /** Items per category id, filled as rows come into view. */
    val rows = MutableStateFlow<Map<String, List<LibraryItem>>>(emptyMap())

    /** Category opened with See all; null shows the home rows. */
    val categoryId = MutableStateFlow<String?>(null)

    /** Search text; searching covers the whole library, not just one category. */
    val query = MutableStateFlow("")
    val searchResults = MutableStateFlow<List<LibraryItem>>(emptyList())

    /** Status text while loading, null when idle. */
    val loading = MutableStateFlow<String?>(null)
    val error = MutableStateFlow<String?>(null)

    /** The Trakt watchlist found in this library, newest added first; null when signed out or loading. */
    val watchlist = MutableStateFlow<List<LibraryItem>?>(null)

    /** Watchlist titles of this kind the library doesn't have. */
    val watchlistMissing = MutableStateFlow<List<String>>(emptyList())
    private var watchlistJob: Job? = null

    val selected = MutableStateFlow<LibraryItem?>(null)
    val movieDetails = MutableStateFlow<MovieDetails?>(null)
    val seriesDetails = MutableStateFlow<SeriesDetails?>(null)
    val detailsLoading = MutableStateFlow(false)

    private val categoryCache = HashMap<Pair<String, LibraryKind>, List<LibraryCategory>>()
    private val itemCache = HashMap<Triple<String, LibraryKind, String?>, List<LibraryItem>>()
    private val rowJobs = HashMap<Triple<String, LibraryKind, String>, Job>()
    private val rowLimit = Semaphore(MAX_PARALLEL_ROWS)
    private var categoriesJob: Job? = null
    private var searchJob: Job? = null
    private var detailsJob: Job? = null

    val xtreamSources: List<Source> get() = sources.value.filter { it.type == SourceType.XTREAM }

    fun source(): Source? = sources.value.firstOrNull { it.id == sourceId.value }

    fun open() {
        if (xtreamSources.none { it.id == sourceId.value }) {
            sourceId.value = xtreamSources.firstOrNull()?.id
            resetLists()
        }
        // Without a provider, the library is just the local files.
        if (xtreamSources.isEmpty()) localMode.value = true
        visible.value = true
        if (localMode.value) {
            if (localIndex.value == null) scanLocal()
        } else if (categories.value.isEmpty()) {
            loadCategories()
        } else if ((watchlist.value == null) == trakt.config.value.signedIn) {
            // Signed in or out of Trakt since the library was last open.
            loadWatchlist()
        }
    }

    fun showLocal() {
        if (localMode.value) return
        localMode.value = true
        query.value = ""
        searchResults.value = emptyList()
        deselect()
        if (localIndex.value == null) scanLocal()
    }

    /** Re-reads the local folders (after adding or removing one, or on Rescan). */
    fun scanLocal() {
        scanJob?.cancel()
        scanJob = scope.launch {
            localScanning.value = true
            try {
                localIndex.value = scanIndex()
                if (query.value.isNotBlank()) search(query.value)
            } finally {
                localScanning.value = false
            }
            lookUpLocalArtwork()
        }
    }

    /**
     * Fills in posters (and IMDb ids, for rated artwork) for local titles without their own, a few at a
     * time, updating the cards as results come in; then merges series that turned out to be the same show.
     */
    private fun lookUpLocalArtwork() {
        if (!localArtworkOnline()) return
        artJob?.cancel()
        artJob = scope.launch {
            val index = localIndex.value ?: return@launch
            val wanted = (index.shows.map { it.first } + index.movies).filter { it.imdbId == null }
            val limit = Semaphore(ART_LOOKUPS_AT_ONCE)
            wanted.map { item ->
                launch {
                    limit.withPermit {
                        val art = repo.localArtwork(item.kind, item.name, item.year) ?: return@withPermit
                        localIndex.update { it?.withArt(item.id, art) }
                    }
                }
            }.joinAll()
            localIndex.update { it?.mergeSameShows() }
        }
    }

    /** The local collection, scanning first if that hasn't happened yet. */
    suspend fun ensureLocalIndex(): LocalIndex = localIndex.value ?: scanIndex().also { localIndex.value = it }

    private suspend fun scanIndex(): LocalIndex = withContext(Dispatchers.Default) {
        LocalLibraryParser.parse(runCatching { scanLocalFolders(localFolders()) }.getOrDefault(emptyList()))
    }

    fun close() {
        visible.value = false
    }

    fun setKind(newKind: LibraryKind) {
        if (kind.value == newKind && !localMode.value) return
        localMode.value = false
        kind.value = newKind
        resetLists()
        loadCategories()
    }

    fun setSource(id: String) {
        if (sourceId.value == id) return
        sourceId.value = id
        resetLists()
        loadCategories()
    }

    /**
     * Finds the Trakt watchlist in the whole library of this kind (loaded once, as for search). [force]
     * asks Trakt again instead of using the list it gave in the last few minutes.
     */
    fun loadWatchlist(force: Boolean = false) {
        watchlistJob?.cancel()
        val source = source()
        if (source == null || localMode.value || !trakt.config.value.signedIn) {
            watchlist.value = null
            watchlistMissing.value = emptyList()
            return
        }
        val forKind = kind.value
        watchlistJob = scope.launch {
            try {
                val key = Triple(source.id, forKind, null)
                val all = itemCache[key] ?: repo.libraryItems(source, forKind, null).also { itemCache[key] = it }
                val matches = trakt.watchlistIn(source.id, forKind, all, force)
                if (sourceId.value != source.id || kind.value != forKind) return@launch
                watchlist.value = matches.flatMap { it.items }.distinctBy { it.id }
                watchlistMissing.value = matches.filter { it.items.isEmpty() }
                    .map { it.title.title + it.title.year?.let { year -> " ($year)" }.orEmpty() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error.value = "Trakt watchlist: ${e.message ?: e::class.simpleName}"
            }
        }
    }

    /** Loads a home row's items unless they're already here or on the way. */
    fun ensureRow(categoryId: String) {
        if (categoryId == WATCHLIST) return
        val source = source() ?: return
        val key = Triple(source.id, kind.value, categoryId)
        itemCache[key]?.let { list ->
            if (rows.value[categoryId] == null) rows.update { it + (categoryId to list) }
            return
        }
        if (rowJobs[key]?.isActive == true) return
        rowJobs[key] = scope.launch {
            rowLimit.withPermit {
                try {
                    val list = repo.libraryItems(source, key.second, categoryId)
                    itemCache[key] = list
                    if (sourceId.value == source.id && kind.value == key.second) rows.update { it + (categoryId to list) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    error.value = e.message ?: e::class.simpleName
                }
            }
        }
    }

    fun openCategory(id: String) {
        categoryId.value = id
        query.value = ""
        ensureRow(id)
    }

    fun closeCategory() {
        categoryId.value = null
    }

    fun search(text: String) {
        query.value = text
        val q = text.trim()
        if (q.isEmpty()) {
            searchResults.value = emptyList()
            return
        }
        if (localMode.value) {
            val index = localIndex.value ?: return
            searchResults.value = filter(index.shows.map { it.first } + index.movies, q)
            return
        }
        val source = source() ?: return
        val key = Triple(source.id, kind.value, null)
        val all = itemCache[key]
        if (all != null) {
            searchResults.value = filter(all, q)
            return
        }
        if (searchJob?.isActive == true) return // the whole library is already on its way
        searchJob = scope.launch {
            load("Loading the whole ${kind.value.label.lowercase()} library for search…") {
                val list = repo.libraryItems(source, kind.value, null)
                itemCache[key] = list
                searchResults.value = filter(list, query.value.trim())
            }
        }
    }

    fun select(item: LibraryItem) {
        selected.value = item
        movieDetails.value = null
        seriesDetails.value = null
        if (item.categoryId == LOCAL_SOURCE) {
            // Everything known about a local title is in the index already.
            detailsJob?.cancel()
            detailsJob = scope.launch {
                val index = ensureLocalIndex()
                if (selected.value?.id != item.id) return@launch
                if (item.kind == LibraryKind.MOVIES) {
                    movieDetails.value = MovieDetails(
                        plot = null, genre = null, cast = null, director = null, releaseDate = item.year,
                        duration = null, backdrop = item.backdrop,
                    )
                } else {
                    seriesDetails.value = index.show(item.id)
                }
            }
            return
        }
        val source = source() ?: return
        detailsJob?.cancel()
        detailsJob = scope.launch {
            detailsLoading.value = true
            try {
                if (item.kind == LibraryKind.MOVIES) {
                    val details = repo.movieDetails(source, item)
                    movieDetails.value = details
                    adoptIds(item, details.tmdbId, details.imdbId, details.backdrop)
                } else {
                    val details = repo.seriesDetails(source, item)
                    seriesDetails.value = details
                    adoptIds(item, details.tmdbId, details.imdbId, details.backdrop)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error.value = "Couldn't load details: ${e.message ?: e::class.simpleName}"
            } finally {
                detailsLoading.value = false
            }
        }
    }

    fun deselect() {
        detailsJob?.cancel()
        selected.value = null
        movieDetails.value = null
        seriesDetails.value = null
    }

    /** Details often carry the TMDB/IMDb IDs the list lacked; use them for the selected title's artwork. */
    private fun adoptIds(item: LibraryItem, tmdbId: String?, imdbId: String?, backdrop: String?) {
        if (selected.value?.id != item.id) return
        selected.value = item.copy(
            tmdbId = item.tmdbId ?: tmdbId,
            imdbId = item.imdbId ?: imdbId,
            backdrop = item.backdrop ?: backdrop,
        )
    }

    private fun loadCategories() {
        val source = source() ?: return
        val key = source.id to kind.value
        categoryCache[key]?.let {
            categories.value = it
            loadWatchlist()
            return
        }
        categoriesJob?.cancel()
        categoriesJob = scope.launch {
            load("Loading ${kind.value.label.lowercase()} categories…") {
                val list = repo.libraryCategories(source, kind.value)
                categoryCache[key] = list
                categories.value = list
            }
        }
        loadWatchlist()
    }

    private fun resetLists() {
        watchlistJob?.cancel()
        watchlist.value = null
        watchlistMissing.value = emptyList()
        categories.value = emptyList()
        rows.value = emptyMap()
        categoryId.value = null
        query.value = ""
        searchResults.value = emptyList()
        deselect()
    }

    private suspend fun load(status: String, block: suspend () -> Unit) {
        error.value = null
        loading.value = status
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error.value = e.message ?: e::class.simpleName
        } finally {
            if (loading.value == status) loading.value = null
        }
    }

    private fun filter(list: List<LibraryItem>, q: String) =
        list.filter { it.name.contains(q, ignoreCase = true) }.take(MAX_RESULTS)

    companion object {
        /** categoryId of the Trakt watchlist row (See all opens it like a category). */
        const val WATCHLIST = "overtime:trakt-watchlist"
        private const val MAX_RESULTS = 500
        private const val MAX_PARALLEL_ROWS = 3
        private const val ART_LOOKUPS_AT_ONCE = 4
    }
}
