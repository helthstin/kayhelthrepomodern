package eu.kanade.tachiyomi.extension.es.rdmanhua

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
import keiyoushi.utils.parseAs
import keiyoushi.utils.textOrNull
import keiyoushi.utils.toJsonElement
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit

@Source
abstract class RDManhua : KeiSource() {

    override suspend fun getPopularManga(page: Int): MangasPage = getSearchMangaList(page, "", FilterList(SortFilter(SortFilter.POPULAR)))

    override suspend fun getLatestUpdates(page: Int): MangasPage = getSearchMangaList(page, "", FilterList())

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val url = "$baseUrl/manga".toHttpUrl().newBuilder().apply {
            if (query.isNotBlank()) addQueryParameter("search", query.trim())
            filters.filterIsInstance<UrlFilter>().forEach { it.addTo(this) }
            if (page > 1) addQueryParameter("page", page.toString())
        }.build()
        val document = client.get(url, Fetch.DOCUMENT).asJsoup()
        return MangasPage(
            document.select("[id$=catalog-results] .group")
                .filterNot { "novela" in it.select(".glass-pill").eachText() }
                .map(::mangaFromElement),
            document.selectFirst("[id$=catalog-results] nav a:contains(Siguiente)") != null,
        )
    }

    private fun mangaFromElement(card: Element): SManga {
        val link = card.selectFirst("a.line-clamp-2")!!
        return SManga.create().apply {
            url = link.attr("href").substringAfterLast('/')
            title = link.text()
            thumbnail_url = card.selectFirst("img")?.absUrl("src")
        }
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.host != baseUrl.toHttpUrl().host || url.pathSegments[0] != "manga") return null
        val slug = url.pathSegments.getOrNull(1)?.takeIf(String::isNotEmpty) ?: return null
        val manga = SManga.create().apply {
            this.url = slug
            title = ""
        }
        return getMangaUpdate(manga, emptyList(), fetchDetails = true, fetchChapters = false).manga
    }

    override fun getMangaUrl(manga: SManga): String = "$baseUrl/manga/${manga.url}"

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val document = client.get(getMangaUrl(manga), Fetch.DOCUMENT).asJsoup()
        return SMangaUpdate(if (fetchDetails) parseDetails(manga, document) else manga, if (fetchChapters) getChapters(manga, document) else chapters)
    }

    private fun parseDetails(manga: SManga, document: Document): SManga {
        val title = document.selectFirst("main h1")!!
        val tags = title.previousElementSibling()!!.children()
        val facts = title.nextElementSibling()!!.children()
        val type = tags.select(".text-cyan-200").textOrNull()?.replaceFirstChar(Char::uppercase)
        return SManga.create().apply {
            url = manga.url
            this.title = title.text()
            thumbnail_url = document.selectFirst("main section div > img")?.absUrl("src")
            author = facts.select(":has(.text-zinc-400)").textOrNull()
            status = parseStatus(tags.eachText())
            description = MarkdownDescription.Builder()
                .description(document.selectFirst("#manga-synopsis")?.let { Parser.unescapeEntities(it.text(), false) })
                .build()
            genre = (listOfNotNull(type) + document.select("main a[href^=/manga?genre=]").eachText()).joinToString()
            initialized = true
        }
    }

    private fun parseStatus(tags: List<String>) = when {
        "En emisión" in tags -> SManga.ONGOING
        "Finalizado" in tags -> SManga.COMPLETED
        else -> SManga.UNKNOWN
    }

    private suspend fun getChapters(manga: SManga, firstPage: Document): List<SChapter> = coroutineScope {
        val lastPage = firstPage.select("[data-ch-page]").maxOfOrNull { it.attr("data-ch-page").toInt() } ?: 1
        val mangaUrl = getMangaUrl(manga)
        val others = (2..lastPage)
            .map { async { client.get("$mangaUrl?ch_page=$it", Fetch.XHR.from(mangaUrl)).asJsoup() } }
            .awaitAll()
        (listOf(firstPage) + others)
            .flatMap { it.select("[data-chapter-card]") }
            .map { chapterFromElement(it, manga.url) }
    }

    private fun chapterFromElement(card: Element, mangaSlug: String) = SChapter.create().apply {
        url = "$mangaSlug/${card.selectFirst("a")!!.attr("href").substringAfterLast('/')}"
        name = card.selectFirst("p")!!.text().split(" — ").distinct().joinToString(": ")
        chapter_number = card.attr("data-chapter-num").toFloatOrNull() ?: -1f
        date_upload = parseDate(card.select("span").eachText())
    }

    private fun parseDate(facts: List<String>): Long {
        val (count, unit) = facts.firstNotNullOfOrNull(AGE::matchEntire)?.destructured ?: return 0
        val now = ZonedDateTime.now(ZoneOffset.UTC)
        return when (unit) {
            "min" -> now.minusMinutes(count.toLong())
            "h" -> now.minusHours(count.toLong())
            else -> now.truncatedTo(ChronoUnit.DAYS).minusDays(count.toLong())
        }.toInstant().toEpochMilli()
    }

    override fun getChapterUrl(chapter: SChapter): String = "$baseUrl/manga/${chapter.url}"

    override suspend fun getPageList(chapter: SChapter): List<Page> = client.get(getChapterUrl(chapter), Fetch.DOCUMENT).asJsoup()
        .select("img.reader-page-img")
        .mapIndexed { index, image -> Page(index, imageUrl = image.absUrl("data-src")) }

    override val supportsFilterFetching = true

    override suspend fun fetchFilterData(): JsonElement = client.get("$baseUrl/manga", Fetch.DOCUMENT).asJsoup()
        .select("input[name=genres]")
        .associate { it.parent()!!.text() to it.attr("value") }
        .toJsonElement()

    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        listOfNotNull(
            SortFilter(),
            TypeFilter(),
            data?.parseAs<Map<String, String>>()?.let(::GenreFilter),
        ),
    )

    companion object {
        private val AGE = Regex("""Hace (\d+) (min|h|d)""")
    }
}
