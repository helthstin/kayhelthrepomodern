package eu.kanade.tachiyomi.extension.all.mangafire

import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import keiyoushi.utils.MarkdownDescription
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.jsoup.Jsoup

@Serializable
class ApiResponse<T>(
    val data: List<T> = emptyList(),
    val meta: ApiMeta? = null,
)

@Serializable
class ApiMeta(
    @SerialName("last_page") val lastPage: Int = 1,
    @SerialName("has_more") val hasMore: Boolean = false,
)

@Serializable
class FilterOptionsResponse(val data: FilterOptionsDto)

@Serializable
class FilterOptionsDto(
    val genres: List<FilterOptionDto> = emptyList(),
    val themes: List<FilterOptionDto> = emptyList(),
    val demographics: List<FilterOptionDto> = emptyList(),
)

@Serializable
class FilterOptionDto(val id: Int, val name: String)

@Serializable
class TagResponse(val data: List<TagDto> = emptyList())

@Serializable
class TagDto(val id: Int, val type: String)

@Serializable
class MangaDto(
    private val id: String,
    private val slug: String?,
    private val title: String,
    private val poster: PosterDto?,
) {
    fun toSManga() = SManga.create().apply {
        url = "/title/$id${slug?.let { "-$it" } ?: ""}"
        title = this@MangaDto.title
        thumbnail_url = poster?.large ?: poster?.medium ?: poster?.small
    }
}

@Serializable
class MangaDetailsResponse(val data: MangaDetailsDto)

@Serializable
class MangaDetailsDto(
    private val id: String,
    private val slug: String?,
    private val title: String,
    private val type: String?,
    private val status: String?,
    private val poster: PosterDto?,
    @SerialName("synopsis_html") private val synopsisHtml: String?,
    private val authors: List<EntityDto>?,
    private val artists: List<EntityDto>?,
    private val genres: List<EntityDto>?,
    private val themes: List<EntityDto>?,
    private val demographics: List<EntityDto>?,
    private val year: Int?,
    private val rating: RatingDto?,
    @SerialName("alt_titles") private val altTitles: List<String>?,
    private val links: List<LinkDto>?,
) {
    fun toSManga() = SManga.create().apply {
        url = "/title/$id${slug?.let { "-$it" } ?: ""}"
        title = this@MangaDetailsDto.title
        thumbnail_url = poster?.large ?: poster?.medium ?: poster?.small
        author = authors?.joinToString { it.name }
        artist = artists?.joinToString { it.name }
        status = when (this@MangaDetailsDto.status?.lowercase()) {
            "releasing" -> SManga.ONGOING
            "finished" -> SManga.COMPLETED
            "on_hiatus" -> SManga.ON_HIATUS
            "discontinued" -> SManga.CANCELLED
            else -> SManga.UNKNOWN
        }
        description = MarkdownDescription.Builder()
            .rating(rating?.takeIf { (it.count ?: 0) > 0 }?.average, votes = rating?.count)
            .info(year?.toString())
            .description(synopsisHtml?.let { Jsoup.parseBodyFragment(it).body() })
            .altTitles(altTitles.orEmpty())
            .links(links.orEmpty().map { it.name to it.url })
            .build()
        genre = buildList {
            type?.replaceFirstChar { it.uppercase() }?.let { add(it) }
            genres?.forEach { add(it.name) }
            demographics?.forEach { add(it.name) }
            themes?.forEach { add(it.name) }
        }.joinToString()
    }
}

@Serializable
class PosterDto(val small: String?, val medium: String?, val large: String?)

@Serializable
class EntityDto(val name: String)

@Serializable
class RatingDto(val average: Float?, val count: Int?)

@Serializable
class LinkDto(val name: String, val url: String)

@Serializable
class VolumeDto(
    private val id: String,
    private val number: Float,
    private val name: String?,
) {
    fun toSChapter(mangaUrl: String): SChapter = SChapter.create().apply {
        val numberText = number.toString().removeSuffix(".0")
        url = "$mangaUrl/volume/$id"
        chapter_number = number
        name = if (this@VolumeDto.name.isNullOrBlank()) "Vol. $numberText" else "Vol. $numberText - ${this@VolumeDto.name}"
    }
}

@Serializable
class ChapterDto(
    private val id: String,
    private val number: Float,
    private val name: String?,
    @SerialName("created_at") private val createdAt: Long?,
    private val type: String?,
) {
    fun toSChapter(mangaUrl: String, langCode: String): SChapter = SChapter.create().apply {
        val numberText = number.toString().removeSuffix(".0")
        url = "$mangaUrl/$id-chapter-$numberText-$langCode"
        chapter_number = number
        name = if (this@ChapterDto.name.isNullOrBlank()) "Ch. $numberText" else "Ch. $numberText - ${this@ChapterDto.name}"
        scanlator = type
        date_upload = createdAt?.let { it * 1000 } ?: 0L
    }
}

@Serializable
class PagesResponse(val data: ChapterDataDto)

@Serializable
class ChapterDataDto(val pages: PageListDto)

@Serializable
class PageListDto(val items: List<PageDto>)

@Serializable
class PageDto(val url: String)
