package eu.kanade.tachiyomi.extension.es.plottwistnofansub

import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.source.KeiSource
import keiyoushi.source.SMangaUpdate
import keiyoushi.utils.asJsoup
import keiyoushi.utils.parseAs
import keiyoushi.utils.tryParseDate
import okhttp3.CacheControl
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MultipartBody
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.IOException
import java.time.format.DateTimeFormatterBuilder
import java.util.Locale

@Source
abstract class PlotTwistNoFansub : KeiSource() {

    // ============================== Popular ===============================

    override suspend fun getPopularManga(page: Int) = getMangaList(page, "", "trending")

    // =============================== Latest ===============================

    override suspend fun getLatestUpdates(page: Int): MangasPage {
        if (page != 1) return MangasPage(emptyList(), false)

        // The home page is ordered by actual chapter releases; the library's latest3 is not.
        val document = client.get(baseUrl, Fetch.DOCUMENT, CacheControl.FORCE_NETWORK).asJsoup()
        val mangas = document.select("#loop-content .grid-card-container").mapNotNull { card ->
            val link = card.selectFirst("a.grid-card-image-link[href]") ?: return@mapNotNull null
            val titleText = link.attr("title").ifBlank { card.selectFirst("h3 a")?.text().orEmpty() }
            if (titleText.isBlank()) return@mapNotNull null
            SManga.create().apply {
                setUrlWithoutDomain(link.absUrl("href"))
                title = titleText
                thumbnail_url = link.selectFirst("img")?.imgAttr()
            }
        }.distinctBy { it.url }

        // The site's latest chapter section offers no next-page link.
        return MangasPage(mangas, false)
    }

    // =============================== Search ===============================

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.pathSegments.count(String::isNotBlank) < 2) return null
        return fetchMangaUpdate(
            SManga.create().apply { this.url = url.encodedPath },
            emptyList(),
            true,
            false,
        ).manga()
    }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList) = getMangaList(page, query)

    // ============================= MangasPage =============================

    private suspend fun getMangaList(page: Int, query: String, sort: String = "views3") = mangaListParse(
        client.get(
            baseUrl.toHttpUrl().newBuilder().apply {
                if (query.isNotEmpty()) {
                    if (page > 1) addPathSegment("page").addPathSegment(page.toString())
                    addQueryParameter("s", query)
                    addQueryParameter("post_type", "wp-manga")
                } else {
                    addPathSegment("biblioteca3")
                    if (page > 1) addPathSegment("page").addPathSegment(page.toString())
                    addPathSegment("")

                    addQueryParameter("m_orderby", sort)
                }
            }.build(),
            Fetch.DOCUMENT,
        ),
    )

    private fun mangaListParse(response: Response): MangasPage {
        val document = response.asJsoup()

        val mangas = document.select("div.manga-grid-v2 figure").map { element ->
            SManga.create().apply {
                val a = element.selectFirst("a[href]")!!
                setUrlWithoutDomain(a.attr("abs:href").ifEmpty { a.attr("href") })
                title = a.attr("title").takeIf { it.isNotEmpty() }
                    ?: element.selectFirst("figcaption")?.text()
                    ?: throw Exception("Missing title for manga at ${a.attr("href")}")
                thumbnail_url = element.selectFirst("img")?.imgAttr()
            }
        }

        val hasNextPage = document.selectFirst("a.next.page-numbers, a.next, a:contains(Siguiente)") != null
        return MangasPage(mangas, hasNextPage)
    }

    // ========================= Manga Update =========================
    override val supportRelatedMangasBySearch = true

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val doc = client.get(getMangaUrl(manga), Fetch.DOCUMENT, CacheControl.FORCE_NETWORK).asJsoup()
        return SMangaUpdate(
            if (fetchDetails) parseDetails(doc) else manga,
            if (fetchChapters) parseChapters(doc) else chapters,
        )
    }

    // =========================== Details ============================

    private fun parseDetails(document: Document) = SManga.create().apply {
        setUrlWithoutDomain(document.location())
        title = document.selectFirst("h1.mn-detail-title")?.text()
            ?: document.selectFirst(".post-title h1")?.text()
            ?: throw Exception("Manga title not found")

        thumbnail_url = document.selectFirst(".mn-detail-cover-frame img")?.imgAttr()
            ?: document.selectFirst(".summary_image img")?.imgAttr()

        description = document.selectFirst(".mn-detail-synopsis")?.text()
            ?: document.selectFirst(".summary__content")?.text()

        genre = document.select(".mn-detail-genres-desktop a").joinToString { it.text() }
            .ifEmpty { document.select(".genres-content a").joinToString { it.text() } }

        author = document.selectFirst(".mn-detail-pill-label:contains(Autor) + .mn-detail-pill-value")?.text()
            ?: document.selectFirst(".author-content a")?.text()

        val statusPill = document.selectFirst(".mn-detail-pill-value")?.text() ?: ""
        val statusClass = document.selectFirst(".mn-detail-pill-value")?.classNames()
            ?.firstOrNull { it.startsWith("mn-st-") } ?: ""

        status = when {
            statusClass == "mn-st-emit" || statusPill.contains("en emisión", true) || statusPill.contains("en curso", true) -> SManga.ONGOING
            statusClass == "mn-st-comp" || statusPill.contains("finalizado", true) || statusPill.contains("completado", true) -> SManga.COMPLETED
            statusClass == "mn-st-cancel" || statusPill.contains("cancelado", true) -> SManga.CANCELLED
            statusClass == "mn-st-pause" || statusPill.contains("en espera", true) -> SManga.ON_HIATUS
            else -> SManga.UNKNOWN
        }
    }

    // ============================== Chapters ==============================
    private suspend fun parseChapters(document: Document): List<SChapter> {
        val seenUrls = mutableSetOf<String>()
        val chapters = mutableListOf<SChapter>()

        fun parseChapterElement(a: Element) {
            val link = a.absUrl("href")
            if (link.isEmpty()) return
            val num = a.selectFirst(".mn-detail-chapter-name")?.text().orEmpty()
            if (num.isBlank()) return
            val extend = a.selectFirst(".mn-detail-chapter-extend")?.text().orEmpty()
            val dateText = a.selectFirst(".mn-detail-chapter-date")?.text().orEmpty()
            val chapter = SChapter.create().apply {
                setUrlWithoutDomain(link)
                name = buildString {
                    append("Capítulo $num")
                    if (extend.isNotEmpty()) append(" - $extend")
                }
                chapter_number = num.toFloatOrNull() ?: -1f
                date_upload = dateFormat.tryParseDate(dateText)
            }
            if (seenUrls.add(chapter.url)) chapters.add(chapter)
        }

        document.select("#mn-detail-chapter-list a.mn-detail-chapter-item").forEach(::parseChapterElement)
        val loadMore = document.selectFirst("#mn-detail-load-more") ?: return chapters
        val mangaId = loadMore.attr("data-manga").takeIf(String::isNotBlank)
            ?: throw IOException("No se pudo encontrar el ID del manga")
        var page = loadMore.attr("data-page").toIntOrNull() ?: 1
        val totalPages = loadMore.attr("data-total").toIntOrNull()

        // The site's load-more action starts at page 1 (the first additional batch).
        // Follow has_more rather than silently dropping failed requests.
        while (true) {
            val form = MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("action", "plot_load_chapters")
                .addFormDataPart("manga_id", mangaId)
                .addFormDataPart("page", page.toString())
                .build()
            val response = client.post(
                "$baseUrl/wp-admin/admin-ajax.php",
                Fetch.XHR.from(document.location()),
                form,
            ).parseAs<ChapterAjaxResponse>()
            if (!response.success) throw IOException("No se pudo cargar la página $page de capítulos")

            val previousSize = chapters.size
            Jsoup.parseBodyFragment(response.data.html, document.location())
                .select("a.mn-detail-chapter-item")
                .forEach(::parseChapterElement)

            if (!response.data.hasMore) break
            if (chapters.size == previousSize || (totalPages != null && page >= totalPages)) {
                throw IOException("La lista de capítulos está incompleta. Intenta actualizarla de nuevo.")
            }
            page++
        }

        return chapters
    }

    // =============================== Pages ================================
    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val document = client.get(getChapterUrl(chapter), Fetch.DOCUMENT).asJsoup()
        return (
            document.select("div.reading-content img").ifEmpty {
                document.select("img.wp-manga-chapter-img")
            }.ifEmpty {
                document.select(".chapter-content img")
            }.ifEmpty {
                document.select("img.attachment-full")
            }.ifEmpty {
                document.select("div.pg-box img, div.page-break img")
            }
            ).mapIndexed { i, img ->
            Page(i, imageUrl = img.imgAttr())
        }
    }

    // ============================= Utilities ==============================
    private fun Element.imgAttr(): String {
        val url = when {
            hasAttr("data-src") -> attr("abs:data-src").ifEmpty { attr("data-src") }
            hasAttr("data-lazy-src") -> attr("abs:data-lazy-src").ifEmpty { attr("data-lazy-src") }
            hasAttr("srcset") -> attr("abs:srcset").ifEmpty { attr("srcset") }.substringBefore(" ")
            else -> attr("abs:src").ifEmpty { attr("src") }
        }
        return url.trim()
    }

    companion object {
        private val dateFormat = DateTimeFormatterBuilder()
            .parseCaseInsensitive()
            .appendPattern("MMMM d, yyyy")
            .toFormatter(Locale.forLanguageTag("es"))
    }
}
