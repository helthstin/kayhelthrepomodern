package eu.kanade.tachiyomi.extension.es.mangavault

import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.source.KeiSource
import keiyoushi.source.SMangaUpdate
import keiyoushi.utils.MarkdownDescription
import keiyoushi.utils.asJsoup
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.parseAs
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Response
import org.jsoup.nodes.Document

@Source
abstract class MangaVault : KeiSource() {

    override val supportsFilterFetching = true

    // The site's only ranking is the home page's popular series of the week
    override suspend fun getPopularManga(page: Int): MangasPage {
        val document = client.get(baseUrl, Fetch.DOCUMENT).asJsoup()
        val section = document.selectFirst("h2:containsOwn(Popular esta semana), h2:containsOwn(Popular de esta semana)")?.closest("section")
            ?: throw Exception("No se encontró el catálogo popular de MangaVault; abre la web para comprobar su estado")
        val mangas = section.select("a[href^=/manga/]").map { card ->
            SManga.create().apply {
                setUrlWithoutDomain(card.absUrl("href"))
                title = card.selectFirst("h3")?.text().orEmpty()
                thumbnail_url = card.selectFirst("img")?.absUrl("src")
            }
        }
        return MangasPage(mangas.filter { it.title.isNotBlank() }.distinctBy { it.url }, false)
    }

    override suspend fun getLatestUpdates(page: Int): MangasPage = getSearchMangaList(page, "", FilterList())

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val url = "$baseUrl/api/mangas/search".toHttpUrl().newBuilder().apply {
            if (query.isNotBlank()) addQueryParameter("q", query.trim().take(100))
            filters.firstInstanceOrNull<GenreFilter>()?.value?.let { addQueryParameter("genres", it) }
            filters.firstInstanceOrNull<TypeFilter>()?.value?.let { addQueryParameter("type", it) }
            filters.firstInstanceOrNull<DemographicFilter>()?.value?.let { addQueryParameter("demographic", it) }
            filters.firstInstanceOrNull<StatusFilter>()?.value?.let { addQueryParameter("status", it) }
            addQueryParameter("nsfwMode", filters.firstInstanceOrNull<NsfwFilter>()?.value ?: "include")
            addQueryParameter("page", page.toString())
        }.build()
        val result = client.get(url, Fetch.XHR.from("/explore"), ensureSuccess = false).checkAccess().parseAs<SearchResponse>()
        // Novels are text
        val mangas = result.results.filter { it.contentType != "novel" }.map { it.toSManga() }
        return MangasPage(mangas, result.hasMore)
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        val segments = url.pathSegments
        if (url.host.removePrefix("www.") != baseUrl.toHttpUrl().host || segments.first() != "manga" || segments.size < 2) return null
        val manga = SManga.create().apply { this.url = "/manga/${segments[1]}" }
        return getMangaUpdate(manga, emptyList(), fetchDetails = true, fetchChapters = false).manga
    }

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val mangaUrl = getMangaUrl(manga)
        val document = client.get(mangaUrl, Fetch.DOCUMENT).asJsoup()
        val details = if (fetchDetails) document.toSManga(manga.url) else manga
        val list = if (fetchChapters) {
            val token = document.island<SeriesChaptersProps>("chaptersToken").chaptersToken
            val url = "$baseUrl/api/v1/series-chapters".toHttpUrl().newBuilder().addQueryParameter("t", token).build()
            client.get(url, Fetch.XHR.from(mangaUrl), ensureSuccess = false).checkAccess()
                .parseAs<ChapterListResponse>().chapters.map { it.toSChapter(manga.url) }
        } else {
            chapters
        }
        return SMangaUpdate(details, list)
    }

    private fun Document.toSManga(url: String) = SManga.create().apply {
        this.url = url
        title = selectFirst("main h1")?.text() ?: throw Exception("MangaVault no proporcionó la información del título")
        thumbnail_url = selectFirst("main img[fetchpriority=high]")?.absUrl("src")
        val byline = selectFirst("main p:containsOwn(por)")
        author = byline?.selectFirst("span")?.text()
        // Type, status and demographic, then the genres
        val tags = selectFirst("main details")?.previousElementSibling()?.select("span")?.map { it.text() }.orEmpty()
        status = when {
            "En emisión" in tags -> SManga.ONGOING
            "Finalizado" in tags -> SManga.COMPLETED
            "Pausado" in tags -> SManga.ON_HIATUS
            else -> SManga.UNKNOWN
        }
        genre = tags.filterNot { it in STATUSES }.joinToString().ifEmpty { null }
        description = MarkdownDescription.Builder()
            .description(selectFirst("main details > p"))
            .altTitles(byline?.nextElementSibling()?.text()?.split(" · ").orEmpty())
            .build()
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val chapterUrl = getChapterUrl(chapter)
        val token = client.get(chapterUrl, Fetch.DOCUMENT).asJsoup().island<ReaderProps>("readerToken").readerToken
        val url = "$baseUrl/api/v1/reader-pages".toHttpUrl().newBuilder().addQueryParameter("t", token).build()
        return client.get(url, Fetch.XHR.from(chapterUrl), ensureSuccess = false).checkAccess()
            .parseAs<ReaderPages>().pages.mapIndexed { i, imageUrl -> Page(i, imageUrl = imageUrl) }
    }

    override suspend fun fetchFilterData(): JsonElement = client.get("$baseUrl/explore", Fetch.DOCUMENT).asJsoup().islandProps("genreOptions")

    override fun getFilterList(data: JsonElement?) = getFilters(data?.parseAs<ExplorerProps>()?.genreOptions)

    private fun Response.checkAccess(): Response {
        if (isSuccessful) return this
        val status = code
        if (status == 403) {
            val error = use { runCatching { it.parseAs<ApiError>().error }.getOrNull() }
            if (error == "registration_required") throw Exception("Límite gratuito alcanzado; inicia sesión en WebView")
            throw Exception("MangaVault requiere su verificación. Abre WebView y utiliza el acceso normal de la web")
        }
        close()
        throw HttpException(status)
    }

    private inline fun <reified T> Document.island(prop: String): T = islandProps(prop).parseAs<T>()

    // Read the Astro island containing the public page's data.
    private fun Document.islandProps(prop: String): JsonElement {
        val element = selectFirst("astro-island[props*='\"$prop\":']")
            ?: throw Exception("MangaVault no proporcionó los datos de la página; comprueba el acceso en WebView")
        return element.attr("props").parseAs<JsonElement>().fromAstro()
    }

    private fun JsonElement.fromAstro(): JsonElement = when {
        this is JsonArray && size == 2 && this[0] is JsonPrimitive -> when (this[0].jsonPrimitive.int) {
            1 -> JsonArray(this[1].let { it as JsonArray }.map { it.fromAstro() })
            else -> this[1].fromAstro()
        }
        this is JsonObject -> JsonObject(mapValues { it.value.fromAstro() })
        else -> this
    }

    companion object {
        private val STATUSES = setOf("En emisión", "Finalizado", "Pausado")
    }
}
