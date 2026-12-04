package eu.kanade.tachiyomi.extension.en.palscans

import eu.kanade.tachiyomi.source.model.Filter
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
import keiyoushi.utils.asJsoup
import keiyoushi.utils.firstInstanceOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.JsonElement

@Source
abstract class PALScans : KeiSource() {

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder =
        addInterceptor { chain -> maxQualityInterceptor(chain) }

    private val dateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    private val dateRegex = Regex("""\d{4}-\d{2}-\d{2}""")

    private val sizeRegex = Regex("""\.(\d+)\.webp$""")
    private val pageSizes = listOf(3200, 2400, 2048, 1600, 1440, 1280, 1080, 960, 800)
    private val coverSizes = listOf(1600, 1200, 1000, 800)
    private val workingVariant = ConcurrentHashMap<String, Int>()

    private fun maxQualityInterceptor(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val url = request.url
        if (url.host != "img.palscans.org") return chain.proceed(request)

        val path = url.encodedPath
        val current = sizeRegex.find(path)?.groupValues?.get(1)?.toIntOrNull()
            ?: return chain.proceed(request)
        val kind = if (path.startsWith("/pages/")) "pages" else "covers"

        val sizes = if (kind == "pages") pageSizes else coverSizes
        val cached = workingVariant[kind]
        val candidates = buildList {
            if (cached != null) add(cached)
            add(0)
            sizes.filter { it > current }.forEach(::add)
            add(current)
        }.distinct()

        for (variant in candidates) {
            val newPath = if (variant == 0) {
                path.replace(sizeRegex, ".webp")
            } else {
                path.replace(sizeRegex, ".$variant.webp")
            }
            val response = try {
                chain.proceed(request.newBuilder().url(url.newBuilder().encodedPath(newPath).build()).build())
            } catch (e: IOException) {
                null
            }
            if (response != null) {
                val isImage = response.header("Content-Type")?.startsWith("image/") == true
                if (response.isSuccessful && isImage) {
                    workingVariant[kind] = variant
                    return response
                }
                response.close()
            }
            if (variant == cached) workingVariant.remove(kind)
        }
        return chain.proceed(request)
    }

    private open class Pick(name: String, labels: Array<String>, private val optionValues: Array<String>) :
        Filter.Select<String>(name, labels) {
        val value: String get() = optionValues[state]
    }

    private class TypeFilter : Pick(
        "Type",
        arrayOf("Any", "Manhwa", "Manga", "Manhua", "Comic", "Novel"),
        arrayOf("", "manhwa", "manga", "manhua", "comic", "novel"),
    )

    private class StatusFilter : Pick(
        "Status",
        arrayOf("Any", "Ongoing", "Completed", "Hiatus", "Cancelled", "Dropped"),
        arrayOf("", "ongoing", "completed", "hiatus", "cancelled", "dropped"),
    )

    private class SortFilter : Pick(
        "Sort",
        arrayOf("Latest update", "Most popular", "Top rated", "Newest", "A-Z"),
        arrayOf("", "popular", "rating", "newest", "title"),
    )

    override fun getFilterList(data: JsonElement?) = FilterList(TypeFilter(), StatusFilter(), SortFilter())

    private fun browseUrl(page: Int, sort: String, type: String, status: String, query: String): HttpUrl =
        "$baseUrl/browse".toHttpUrl().newBuilder().apply {
            if (sort.isNotEmpty()) addQueryParameter("sort", sort)
            if (type.isNotEmpty()) addQueryParameter("type", type)
            if (status.isNotEmpty()) addQueryParameter("status", status)
            if (page > 1) addQueryParameter("page", page.toString())
            if (query.isNotBlank()) addQueryParameter("palsq", query)
        }.build()

    override suspend fun getPopularManga(page: Int): MangasPage =
        client.get(browseUrl(page, "popular", "", "", ""), Fetch.DOCUMENT).asJsoup()
            .let { parseList(it, page) }

    override suspend fun getLatestUpdates(page: Int): MangasPage =
        client.get(browseUrl(page, "", "", "", ""), Fetch.DOCUMENT).asJsoup()
            .let { parseList(it, page) }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val type = filters.firstInstanceOrNull<TypeFilter>()?.value.orEmpty()
        val status = filters.firstInstanceOrNull<StatusFilter>()?.value.orEmpty()
        val sort = filters.firstInstanceOrNull<SortFilter>()?.value.orEmpty()
        return client.get(browseUrl(page, sort, type, status, query), Fetch.DOCUMENT).asJsoup()
            .let { parseList(it, page, query) }
    }

    private fun mangaSelector() = """a[href^="/series/"]:not([href*="/chapter-"]):has(img)"""

    private fun mangaFromElement(element: Element): SManga = SManga.create().apply {
        setUrlWithoutDomain(element.absUrl("href"))
        val img = element.selectFirst("img")
        title = img?.attr("alt")?.removeSuffix(" cover")?.takeIf { it.isNotBlank() }
            ?: element.text().takeIf { it.isNotBlank() }
            ?: error("PALScans manga title was missing")
        thumbnail_url = img?.absUrl("src")?.takeIf { it.isNotBlank() }
    }

    private fun parseList(document: Document, page: Int, query: String? = null): MangasPage {
        var mangas = document.select(mangaSelector())
            .map(::mangaFromElement)
            .distinctBy { it.url }
        if (!query.isNullOrBlank()) {
            val words = query.lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
            mangas = mangas.filter { manga -> words.all { manga.title.lowercase().contains(it) } }
        }
        val hasNext = document.select("a[href*=page=]").any {
            Regex("""[?&]page=(\d+)""").find(it.attr("href"))?.groupValues?.get(1)?.toIntOrNull() == page + 1
        }
        return MangasPage(mangas, hasNext)
    }

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val document = client.get(getMangaUrl(manga), Fetch.DOCUMENT).asJsoup()
        return SMangaUpdate(
            manga = mangaDetailsParse(document, manga.url),
            chapters = chapterListParse(document),
        )
    }

    override fun getMangaUrl(manga: SManga): String = "$baseUrl${manga.url}"

    private fun mangaDetailsParse(document: Document, mangaUrl: String): SManga = SManga.create().apply {
        url = mangaUrl
        val h1 = document.selectFirst("h1") ?: error("PALScans manga title was missing")
        title = h1.text()
        thumbnail_url = document.selectFirst("""img[alt$=" cover"]""")?.absUrl("src")

        val descriptionCandidates = document.select("p, [class*=description], [class*=synopsis]")
            .map { it.text().replace(Regex("\\s+"), " ").trim() }
            .filter { candidate ->
                candidate.length in 80..3000 &&
                    !candidate.contains(
                        Regex(
                            "Author\\s+Artist|Alternative titles|Two different things|Keep on this device|Save the files|Keep offline|Save \\.cbz",
                            RegexOption.IGNORE_CASE,
                        ),
                    )
            }
            .distinct()
        description = descriptionCandidates.maxByOrNull { candidate ->
            (if (candidate.contains("Source:", ignoreCase = true)) 10_000 else 0) +
                minOf(candidate.length, 2_000)
        } ?: document.selectFirst("meta[property=og:description]")?.attr("content")

        val body = document.body().text()
        val start = body.indexOf(title).coerceAtLeast(0)
        val window = body.substring(start, minOf(body.length, start + 250))
        status = when {
            window.contains("ongoing", true) -> SManga.ONGOING
            window.contains("completed", true) -> SManga.COMPLETED
            window.contains("hiatus", true) -> SManga.ON_HIATUS
            window.contains("cancelled", true) || window.contains("dropped", true) -> SManga.CANCELLED
            else -> SManga.UNKNOWN
        }

        // PALScans links each credit name to its person-filtered catalogue.
        // Read only those linked names, never the surrounding metadata text.
        val creditedPeople = document.select("a[href*='person=']")
            .map { it.text().replace(Regex("\\s+"), " ").trim() }
            .filter { it.isNotBlank() }
        author = creditedPeople.getOrNull(0)
        artist = creditedPeople.getOrNull(1)

        genre = document.select("""a[href^="/genres/"], a[href*="genre="]""")
            .map { it.text() }.filter { it.isNotBlank() }.distinct()
            .joinToString().takeIf { it.isNotBlank() }
    }

    private fun chapterListParse(document: Document): List<SChapter> =
        document.select("""a[href^="/series/"][href*="/chapter-"]""")
            .filter { dateRegex.containsMatchIn(it.text()) }
            .filter { !it.text().contains(Regex("Premium|Locked|Coins", RegexOption.IGNORE_CASE)) }
            .distinctBy { it.attr("href") }
            .map(::chapterFromElement)

    private fun chapterFromElement(element: Element): SChapter = SChapter.create().apply {
        setUrlWithoutDomain(element.absUrl("href"))
        val number = url.substringAfterLast("chapter-")
        name = "Chapter $number"
        val titleText = element.text()
            .replace(dateRegex, "")
            .replace(Regex("""^\s*Ch\.\s*[\d.]+\s*"""), "")
            .replace(Regex("""\s*Free\s*$"""), "")
            .trim()
        if (titleText.isNotBlank() && !titleText.equals("Chapter $number", true)) name += ": $titleText"
        date_upload = dateRegex.find(element.text())?.value
            ?.let { runCatching { dateFormat.parse(it)?.time }.getOrNull() } ?: 0L
        chapter_number = number.toFloatOrNull() ?: -1f
    }

    private val pageImageUrlRegex = Regex(
        """(?:https?:)?//(?:img\.palscans\.org/pages/|palscans\.org/credit/)[^\s"'<>\\]+?\.(?:webp|avif|jpe?g|png)(?:\?[^"'\s<>\\]*)?""",
        RegexOption.IGNORE_CASE,
    )

    private fun normalizePageImageUrl(value: String): String? {
        val cleaned = value
            .trim()
            .trim('"', '\'', '(', ')')
            .replace("&amp;", "&")
            .replace("\\/", "/")
            .substringBefore(',')
            .substringBefore(' ')
        val match = pageImageUrlRegex.find(cleaned)?.value ?: return null
        return when {
            match.startsWith("//") -> "https:$match"
            match.startsWith("http://") || match.startsWith("https://") -> match
            else -> "https://$match"
        }
    }

    private fun readerImageUrl(figure: Element): String? {
        val image = figure.selectFirst("img")
        val source = figure.selectFirst("source")
        val candidates = listOf(
            image?.attr("src"),
            image?.attr("data-src"),
            image?.attr("data-lazy-src"),
            image?.attr("data-original"),
            source?.attr("srcset"),
            source?.attr("data-srcset"),
        )
        return candidates.firstNotNullOfOrNull { candidate ->
            candidate?.takeIf { it.isNotBlank() }?.let(::normalizePageImageUrl)
        }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val document = client.get(getChapterUrl(chapter), Fetch.DOCUMENT).asJsoup()

        // PALScans renders one figure per reader page. The credit page is a
        // real page in the sequence too, and must not be filtered out.
        val readerFigures = document.select("#reader-root figure[data-page]")
        if (readerFigures.isNotEmpty()) {
            val orderedFigures = readerFigures.sortedBy {
                it.attr("data-page").toIntOrNull() ?: Int.MAX_VALUE
            }
            val pages = orderedFigures.mapNotNull { figure ->
                readerImageUrl(figure)
            }.distinct()
            if (pages.isNotEmpty()) {
                return pages.mapIndexed { index, url -> Page(index, imageUrl = url) }
            }
        }

        // Fallback for older PALScans layouts without figure[data-page].
        val imageUrls = linkedSetOf<String>()
        document.select("img, source").forEach { element ->
            listOf(
                "src",
                "data-src",
                "data-lazy-src",
                "data-original",
                "srcset",
                "data-srcset",
            ).forEach { attribute ->
                normalizePageImageUrl(element.attr(attribute))?.let(imageUrls::add)
            }
        }
        pageImageUrlRegex.findAll(document.html()).forEach { match ->
            normalizePageImageUrl(match.value)?.let(imageUrls::add)
        }

        return imageUrls.mapIndexed { index, url -> Page(index, imageUrl = url) }
    }

    override fun getChapterUrl(chapter: SChapter): String = "$baseUrl${chapter.url}"
}
