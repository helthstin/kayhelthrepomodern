package eu.kanade.tachiyomi.extension.es.tvymanga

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
import keiyoushi.utils.parseAs
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.IOException

// The site is a blog: each chapter is a post, and the category of the post is its series
@Source
abstract class TvYManga : KeiSource() {

    // The domain is numbered, and each former one redirects to the current one
    override suspend fun fetchBaseUrls(client: OkHttpClient): List<String> = listOf(
        client.get(baseUrl, Fetch.DOCUMENT).use { it.request.url.toString() },
    )

    // Only the posts of a category have its cover, read when the app shows it
    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(2) { it.host == baseUrl.toHttpUrl().host && it.encodedPath.startsWith("/wp-json/") }.addInterceptor { chain ->
        val request = chain.request()
        if (request.url.fragment != COVER_FRAGMENT) return@addInterceptor chain.proceed(request)
        val cover = chain.proceed(request).parseAs<List<PostDto>>().firstOrNull()?.cover ?: throw IOException("Portada no disponible")
        chain.proceed(request.newBuilder().url(cover).build())
    }

    override suspend fun getPopularManga(page: Int): MangasPage = getSearchMangaList(page, "", FilterList())

    override suspend fun getLatestUpdates(page: Int): MangasPage {
        val url = postsUrl("categories_exclude" to OTHER_CATEGORIES, "page" to page.toString(), "per_page" to "50")
        val response = client.get(url, Fetch.XHR)
        val hasNextPage = page < response.totalPages
        return MangasPage(response.parseAs<List<PostDto>>().flatMap(PostDto::toSMangas).distinctBy { it.url }, hasNextPage)
    }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val url = apiUrl(
            "categories",
            "search" to query.trim(),
            "exclude" to OTHER_CATEGORIES,
            "orderby" to "count",
            "order" to "desc",
            "page" to page.toString(),
            "per_page" to "100",
            "_fields" to "id,name,slug",
        )
        val response = client.get(url, Fetch.XHR)
        val hasNextPage = page < response.totalPages
        val mangas = response.parseAs<List<CategoryDto>>().map { it.toSManga() }
        mangas.forEach { it.thumbnail_url = newestPostUrl(it).newBuilder().fragment(COVER_FRAGMENT).build().toString() }
        return MangasPage(mangas, hasNextPage)
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.host.siteName() != baseUrl.toHttpUrl().host.siteName()) return null
        val slug = url.pathSegments.getOrNull(if (url.pathSegments[0] == "category") 1 else 0)
        if (slug.isNullOrEmpty()) return null
        val categoryUrl = apiUrl("categories", "slug" to slug, "exclude" to OTHER_CATEGORIES, "_fields" to "id,name,slug")
        val postUrl = postsUrl("slug" to slug, "categories_exclude" to OTHER_CATEGORIES)
        val manga = client.get(categoryUrl, Fetch.XHR).parseAs<List<CategoryDto>>().firstOrNull()?.toSManga()
            ?: client.get(postUrl, Fetch.XHR).parseAs<List<PostDto>>().firstOrNull()?.toSMangas()?.first()
            ?: return null
        return fetchMangaUpdate(manga, emptyList(), fetchDetails = true, fetchChapters = false).manga().apply { initialized = true }
    }

    private fun String.siteName() = removePrefix("www.").filterNot(Char::isDigit)

    override fun getMangaUrl(manga: SManga): String = "$baseUrl/category/${manga.url}/"

    override fun getChapterUrl(chapter: SChapter): String = "$baseUrl/${chapter.url}/"

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate = SMangaUpdate(
        manga = { if (fetchDetails) fetchDetails(manga) else manga },
        chapters = { if (fetchChapters) fetchChapters(manga) else chapters },
    )

    private suspend fun fetchDetails(manga: SManga): SManga = client.get(newestPostUrl(manga), Fetch.XHR)
        .parseAs<List<PostDto>>().first().toSMangas()
        .first { it.url == manga.url }

    private suspend fun fetchChapters(manga: SManga): List<SChapter> {
        val firstPage = fetchChapterPage(manga, 1)
        val totalPages = firstPage.totalPages
        val chapters = firstPage.parseAs<List<ChapterDto>>().toMutableList()
        for (page in 2..totalPages) {
            chapters += fetchChapterPage(manga, page).parseAs<List<ChapterDto>>()
        }
        return chapters.map(ChapterDto::toSChapter)
    }

    private suspend fun fetchChapterPage(manga: SManga, page: Int): Response = client.get(
        apiUrl(
            "posts",
            "categories" to manga.id,
            "page" to page.toString(),
            "per_page" to "100",
            "_fields" to "slug,title.rendered,date_gmt",
        ),
        Fetch.XHR,
    )

    override suspend fun getPageList(chapter: SChapter): List<Page> = client.get(postsUrl("slug" to chapter.url), Fetch.XHR)
        .parseAs<List<PostDto>>().first()
        .toPages()

    private fun newestPostUrl(manga: SManga) = postsUrl("categories" to manga.id, "per_page" to "1")

    private fun postsUrl(vararg parameters: Pair<String, String>) = apiUrl(
        "posts",
        *parameters,
        "_embed" to "wp:term",
        "_fields" to "content.rendered,_links.wp:term,_embedded.wp:term",
    )

    private fun apiUrl(path: String, vararg parameters: Pair<String, String>): HttpUrl = baseUrl.toHttpUrl().newBuilder()
        .addPathSegments("wp-json/wp/v2/$path")
        .apply { parameters.forEach { (name, value) -> addQueryParameter(name, value) } }
        .build()

    private val SManga.id get() = memo["id"]!!.jsonPrimitive.content

    private val Response.totalPages get() = header("X-WP-TotalPages")?.toIntOrNull() ?: 1

    companion object {
        private const val COVER_FRAGMENT = "cover"

        // "Uncategorized", posts of any series, and "Ingles", a few chapters in English
        private const val OTHER_CATEGORIES = "1,99"
    }
}
