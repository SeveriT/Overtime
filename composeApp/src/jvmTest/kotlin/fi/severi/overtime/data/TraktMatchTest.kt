package fi.severi.overtime.data

import fi.severi.overtime.model.LibraryItem
import fi.severi.overtime.model.LibraryKind
import kotlin.test.Test
import kotlin.test.assertEquals

class TraktMatchTest {

    @Test
    fun providerTagsYearAndQualityAreStripped() {
        assertEquals("Dune", TraktMatch.cleanTitle("EN - Dune (2021) 4K"))
        assertEquals("Dune", TraktMatch.cleanTitle("|FI| Dune"))
        assertEquals("Dune: Part Two", TraktMatch.cleanTitle("[MULTI] Dune: Part Two [2024]"))
        assertEquals("1917", TraktMatch.cleanTitle("1917"))
        assertEquals("WALL-E", TraktMatch.cleanTitle("WALL-E"))
    }

    @Test
    fun keysIgnoreCaseAccentsPunctuationAndLeadingThe() {
        assertEquals(TraktMatch.key("The Office"), TraktMatch.key("EN - Office"))
        assertEquals(TraktMatch.key("Amélie"), TraktMatch.key("Amelie (2001)"))
        assertEquals(TraktMatch.key("Fast & Furious"), TraktMatch.key("Fast and Furious"))
    }

    @Test
    fun idsWinThenNameWithYearWithinOne() {
        val library = listOf(
            item("1", "EN - Dune (2021)", year = "2021"),
            item("2", "Dune (1984)", year = "1984"),
            item("3", "Duna", tmdb = "438631"),
            item("4", "FI - Dune", year = "2022"),
            item("5", "Dyyni", imdb = "tt1160419"),
        )
        val (byTmdb, byImdb, byName) = TraktMatch.match(
            listOf(
                title("Dune", 2021, tmdb = 438631),
                title("Dune", 2021, imdb = "tt1160419"),
                title("Dune", 2021),
            ),
            library,
        )
        assertEquals(listOf("3"), byTmdb.items.map { it.id })
        assertEquals(listOf("5"), byImdb.items.map { it.id })
        assertEquals(listOf("1", "4"), byName.items.map { it.id })
    }

    @Test
    fun missingTitleHasNoItems() {
        val match = TraktMatch.match(listOf(title("Heat", 1995)), listOf(item("1", "Heist")))
        assertEquals(emptyList(), match.single().items)
    }

    private fun item(id: String, name: String, year: String? = null, tmdb: String? = null, imdb: String? = null) =
        LibraryItem(id, LibraryKind.MOVIES, name, null, null, year, "", null, tmdbId = tmdb, imdbId = imdb)

    private fun title(name: String, year: Int, tmdb: Long? = null, imdb: String? = null) =
        TraktTitle(LibraryKind.MOVIES, name, year, TraktIds(trakt = 1, imdb = imdb, tmdb = tmdb))
}
