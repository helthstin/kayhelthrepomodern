package eu.kanade.tachiyomi.extension.es.monopolymanhua

import eu.kanade.tachiyomi.multisrc.madara.MadaraNoAjax
import eu.kanade.tachiyomi.source.model.SChapter
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.utils.asJsoup
import org.jsoup.nodes.Document

@Source
abstract class MonopolyScan : MadaraNoAjax() {
    override val supportsPostId = false
    override val sendViewCount = false
    override val chapterMode = ChapterMode.MangaAjax

    override suspend fun fetchChapters(mangaPath: String, id: String, mangaPage: Document?): List<SChapter> {
        val document = mangaPage ?: client.get(baseUrl + mangaPath, Fetch.DOCUMENT).asJsoup()
        val chapters = parseChapterList(document, mangaPath)
        if (chapters.isNotEmpty()) return chapters
        return super.fetchChapters(mangaPath, id, document)
    }
}
