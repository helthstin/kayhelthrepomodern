package eu.kanade.tachiyomi.extension.es.onfmangas

import android.content.SharedPreferences
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import app.cash.quickjs.QuickJs
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.fetch
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.source.KeiSource
import keiyoushi.source.SMangaUpdate
import keiyoushi.utils.JSON_MEDIA_TYPE
import keiyoushi.utils.MarkdownDescription
import keiyoushi.utils.asJsoup
import keiyoushi.utils.attrOrNull
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.textOrNull
import keiyoushi.utils.toJsonElement
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.IOException

@Source
abstract class OnfMangas :
    KeiSource(),
    ConfigurableSource {

    private val preferences: SharedPreferences by getPreferencesLazy()

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = addInterceptor(::verificationInterceptor)

    private fun verificationInterceptor(chain: Interceptor.Chain): Response {
        val response = chain.proceed(chain.request())
        if (response.body.contentType()?.subtype != "html") return response
        val preview = response.peekBody(8192).string()
        if (!preview.contains("Verificando", ignoreCase = true)) return response

        response.close()
        throw IOException(CHECK_FAILED)
    }

    override val supportsFilterFetching = true

    private val authorPlaceholders = setOf("Autor Desconocido", "Desconocido", "Sin dato")

    override suspend fun getPopularManga(page: Int): MangasPage {
        val document = client.get("$baseUrl/populares.php?page=$page", Fetch.DOCUMENT).asJsoup()
        val mangas = document.select("a.disc-pod-card, a.disc-card").mapNotNull { element ->
            val titleText = element.selectFirst(".disc-pod-name, .disc-card-title")?.text() ?: return@mapNotNull null
            SManga.create().apply {
                title = titleText
                setUrlWithoutDomain(element.absUrl("href"))
                thumbnail_url = element.selectFirst("img")?.largestCover()
            }
        }
        val hasNextPage = document.selectFirst(".disc-pagination a[rel=next]") != null
        return MangasPage(mangas, hasNextPage)
    }

    override suspend fun getLatestUpdates(page: Int): MangasPage = getSearchMangaList(page, "", FilterList())

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val url = "$baseUrl/mangas.php".toHttpUrl().newBuilder()
            .addQueryParameter("q", query)
            .addQueryParameter("page", page.toString())
            .addQueryParameter("tab", filters.firstInstanceOrNull<TabFilter>()?.selected ?: "general")

        filters.firstInstanceOrNull<GenreFilter>()?.state.orEmpty()
            .filter { it.state }
            .forEach { url.addQueryParameter("generos[]", it.id) }

        val document = client.get(url.build(), Fetch.DOCUMENT).asJsoup()
        val mangas = document.select(".manga-grid .manga-card").map { element ->
            SManga.create().apply {
                title = element.selectFirst(".manga-title")!!.text()
                setUrlWithoutDomain(element.selectFirst("a")!!.attr("abs:href"))
                thumbnail_url = element.selectFirst(".card-cover img")?.largestCover()
            }
        }
        val hasNextPage = document.selectFirst(".pagination a.page-btn:contains(Siguiente)") != null
        return MangasPage(mangas, hasNextPage)
    }

    private fun Element.largestCover(): String? {
        val source = attr("srcset").substringAfterLast(", ").substringBefore(" ").ifBlank { absUrl("src") }
        return baseUrl.toHttpUrl().resolve(source)?.toString()
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.host.removePrefix("www.") != baseUrl.toHttpUrl().host) return null
        if (url.pathSegments[0] != "manga" || url.pathSegments.getOrNull(1).isNullOrEmpty()) return null

        val document = client.get(url, Fetch.DOCUMENT).asJsoup()
        return parseMangaDetails(document).apply {
            setUrlWithoutDomain(document.selectFirst("link[rel=canonical]")!!.attr("abs:href"))
            initialized = true
        }
    }

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val document = client.get(getMangaUrl(manga), Fetch.DOCUMENT).asJsoup()
        return SMangaUpdate(
            if (fetchDetails) parseMangaDetails(document).apply { url = manga.url } else manga,
            if (fetchChapters) parseChapterList(document) else chapters,
        )
    }

    private fun parseMangaDetails(document: Document): SManga = SManga.create().apply {
        title = document.selectFirst(".manga-title")!!.text()
        author = document.selectFirst(".author-link")?.textOrNull()?.takeUnless { it in authorPlaceholders }
        description = MarkdownDescription.Builder()
            .description(document.selectFirst(".manga-description")?.textOrNull()?.takeUnless { it == "Información no completada" })
            .altTitles(document.select(".onf-alt-desktop .mal-alt-titulo").eachText(), "Nombres alternativos")
            .build()
        genre = document.select(".genre-tag").eachText().joinToString().ifEmpty { null }
        thumbnail_url = document.selectFirst(".manga-poster")?.attrOrNull("abs:src")

        val statusText = document.selectFirst(".manga-status-pill")?.text().orEmpty().lowercase()
        status = when {
            "emisión" in statusText -> SManga.ONGOING
            "finalizado" in statusText -> SManga.COMPLETED
            else -> SManga.UNKNOWN
        }
    }

    private fun parseChapterList(document: Document): List<SChapter> {
        val chapters = (document.selectFirst("script:containsData(const chaptersData =)")?.data() ?: throw IOException("No se encontró la lista de capítulos. Comprueba la web."))
            .substringAfter("const chaptersData = ")
            .substringBefore("\n")
            .trim()
            .removeSuffix(";")
        val onePerGroup = preferences.getBoolean(PREF_ONE_PER_GROUP, false)

        return chapters.parseAs<List<ChapterDto>>()
            .sortedWith(compareByDescending<ChapterDto> { it.numberFloat }.thenByDescending { it.date })
            .flatMap { it.toSChapters(onePerGroup) }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val chapterUrl = getChapterUrl(chapter)
        val document = client.get(chapterUrl, Fetch.DOCUMENT).asJsoup()
        val script = document.selectFirst("script:containsData(/reader_pages.php)")?.data() ?: throw IOException("El lector no está disponible. Abre el capítulo en WebView.")
        val body = readerPagesBody(script) ?: return emptyList()
        return client.post("$baseUrl/reader_pages.php", Fetch.XHR.from(chapterUrl), body.toRequestBody(JSON_MEDIA_TYPE))
            .parseAs<ReaderPagesResponse>()
            .pages
            .mapIndexed { index, dto -> dto.toPage(index, document.location()) }
    }

    // The reader script's own request body for its page list, null when the chapter has no pages
    private fun readerPagesBody(script: String): String? = QuickJs.create().use { js ->
        js.evaluate(
            """
            var body;
            var window = {};
            var fetch = function(url, options) {
                if (url.indexOf('/reader_pages.php') !== -1) body = options.body;
                return { then: function() { return this; } };
            };

            $script

            body;
            """.trimIndent(),
        ) as String?
    }

    override fun getImageRequest(page: Page): Request {
        val url = page.imageUrl!!.toHttpUrl()
        val chapterUrl = page.url.toHttpUrl()
        return if (url.host == chapterUrl.host) {
            Request.Builder().url(url).headers(headers).fetch(Fetch.IMAGE.from(chapterUrl)).build()
        } else {
            Request.Builder().url(url).headers(headersBuilder().removeAll("Referer").build()).fetch(Fetch.IMAGE).build()
        }
    }

    override suspend fun fetchFilterData(): JsonElement {
        val document = client.get("$baseUrl/mangas.php", Fetch.DOCUMENT).asJsoup()
        return document.select("label.cat-checkbox").map { label ->
            GenreDto(label.selectFirst("input")!!.attr("value"), label.selectFirst(".cat-label")!!.text())
        }.toJsonElement()
    }

    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        buildList {
            add(TabFilter())
            data?.parseAs<List<GenreDto>>()?.let { add(GenreFilter(it)) }
        },
    )

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_ONE_PER_GROUP
            title = "Una versión por grupo"
            summary = "Oculta las copias extra de un capítulo subidas por el mismo grupo"
            setDefaultValue(false)
        }.also(screen::addPreference)
    }

    companion object {
        private const val PREF_ONE_PER_GROUP = "one_version_per_group"
        private const val CHECK_FAILED = "ONF Mangas requiere su verificación. Abre WebView y utiliza el acceso normal de la web."
    }
}
