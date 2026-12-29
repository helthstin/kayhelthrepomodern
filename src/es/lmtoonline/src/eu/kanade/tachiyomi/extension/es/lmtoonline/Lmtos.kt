package eu.kanade.tachiyomi.extension.es.lmtoonline

import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.KeiSource
import keiyoushi.source.SMangaUpdate
import keiyoushi.utils.asJsoup
import keiyoushi.utils.extractNextJs
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.textOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document
import kotlin.time.Duration.Companion.seconds

@Source
abstract class Lmtos : KeiSource() {

    override fun OkHttpClient.Builder.configureClient() = rateLimit(3, 1.seconds) { it.host == baseUrl.toHttpUrl().host }

    override suspend fun getPopularManga(page: Int) = fetchSeries(page, "", FilterList(), "rating")

    override suspend fun getLatestUpdates(page: Int) = fetchSeries(page, "", FilterList(), "recent")

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList) = fetchSeries(page, query, filters, "title")

    private suspend fun fetchSeries(page: Int, query: String, filters: FilterList, defaultSort: String): MangasPage {
        val url = "$baseUrl/series".toHttpUrl().newBuilder().apply {
            addQueryParameter("page", page.toString())
            addQueryParameter("sort", filters.firstInstanceOrNull<OrderFilter>()?.selected ?: defaultSort)
            if (query.isNotBlank()) addQueryParameter("q", query)
            filters.firstInstanceOrNull<GenreFilter>()?.state
                ?.filter { it.state }
                ?.forEach { addQueryParameter("genre", it.name) }
            filters.firstInstanceOrNull<StatusFilter>()?.selected?.takeIf { it != "all" }?.let { addQueryParameter("status", it) }
            filters.firstInstanceOrNull<DemographicFilter>()?.selected?.takeIf { it != "all" }?.let { addQueryParameter("demographic", it) }
            filters.firstInstanceOrNull<TypeFilter>()?.selected?.takeIf { it != "all" }?.let { addQueryParameter("type", it) }
            filters.firstInstanceOrNull<NsfwFilter>()?.selected?.takeIf { it != "all" }?.let { addQueryParameter("adult", it) }
        }.build()

        val result = client.get(url, Fetch.DOCUMENT).asJsoup().extractNextJs<MangaList>() ?: return MangasPage(emptyList(), false)
        return MangasPage(result.mangas.map { it.toSManga() }, page * result.pageSize < result.total)
    }

    override fun getFilterList(data: JsonElement?) = getFilters()

    override fun getMangaUrl(manga: SManga) = "$baseUrl/manga/${manga.url}"

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val document = client.get(getMangaUrl(manga), Fetch.DOCUMENT).asJsoup()

        val page = document.extractNextJs<MangaPage> { element ->
            element is JsonObject && "chapters" in element && ("slug" in element || "manga" in element)
        } ?: throw Exception("No se pudo cargar la ficha de la serie")

        val details = if (fetchDetails) {
            page.manga?.toSManga() ?: document.toMangaDetails(manga, page.description)
        } else {
            manga
        }
        val chapterList = if (fetchChapters) {
            page.chapters.map { it.toSChapter(manga.url) }
        } else {
            chapters
        }

        return SMangaUpdate(details, chapterList)
    }

    private fun Document.toMangaDetails(manga: SManga, synopsis: String?) = SManga.create().apply {
        url = manga.url
        title = selectFirst("h1")?.textOrNull() ?: manga.title
        description = synopsis ?: selectFirst("meta[name=description]")?.attr("content") ?: manga.description
        thumbnail_url = selectFirst("img[alt^='Portada de ']")?.absUrl("src")
            ?.takeIf { it.isNotBlank() } ?: manga.thumbnail_url
        author = getDetail("Autor") ?: manga.author
        artist = getDetail("Dibujante") ?: manga.artist
        genre = (
            listOfNotNull(getDetail("Tipo")) + select("a[href^=/genero/]").map { it.text() }
            ).distinct().joinToString().takeIf { it.isNotBlank() } ?: manga.genre
        status = when (getDetail("Estado")) {
            "En emisión", "En curso" -> SManga.ONGOING
            "Finalizado", "Completado" -> SManga.COMPLETED
            "Pausado" -> SManga.ON_HIATUS
            "Cancelado" -> SManga.CANCELLED
            else -> manga.status
        }
        initialized = true
    }

    private fun Document.getDetail(label: String) = select("dt")
        .firstOrNull { it.text() == label }?.nextElementSibling()?.textOrNull()

    override fun getChapterUrl(chapter: SChapter) = "$baseUrl/manga/${chapter.url}"

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val url = getChapterUrl(chapter).toHttpUrl()
        val document = client.get(url, Fetch.DOCUMENT).asJsoup()
        // Chapter URLs without a scan may redirect to the series when there are multiple versions.
        // Follow the public chapter link in that case, keeping the stored URL stable.
        val reader = document.extractNextJs<ReaderDto>() ?: document.select("li[id^=chapter-] a[href]")
            .mapNotNull { it.absUrl("href").toHttpUrlOrNull() }
            .firstOrNull { it.host == url.host && it.encodedPath == url.encodedPath && it != url }
            ?.let { client.get(it, Fetch.DOCUMENT).asJsoup().extractNextJs<ReaderDto>() }
            ?: throw Exception("Capítulo no disponible, actualiza la lista de capítulos")
        return reader.pages.mapIndexed { index, image ->
            Page(index, imageUrl = image)
        }
    }
}
