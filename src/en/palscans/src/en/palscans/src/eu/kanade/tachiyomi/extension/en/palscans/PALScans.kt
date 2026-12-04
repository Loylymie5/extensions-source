package eu.kanade.tachiyomi.extension.en.palscans

import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.ParsedHttpSource
import eu.kanade.tachiyomi.util.asJsoup
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

class PALScans : ParsedHttpSource() {

    override val name = "PALScans"
    override val baseUrl = "https://palscans.org"
    override val lang = "en"
    override val supportsLatest = true

    override val client: OkHttpClient = network.cloudflareClient.newBuilder()
        .addInterceptor { chain -> maxQualityInterceptor(chain) }
        .build()

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("Referer", "$baseUrl/")

    private val dateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    private val dateRegex = Regex("""\d{4}-\d{2}-\d{2}""")

    // ---------- Max image quality ----------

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

        val known = workingVariant[kind]
        val toTry: List<Int> = when {
            known == null -> listOf(0) + (if (kind == "pages") pageSizes else coverSizes).filter { it > current }
            known == -1 -> emptyList()
            else -> listOf(known)
        }

        for (variant in toTry) {
            val newPath = if (variant == 0) path.replace(sizeRegex, ".webp") else path.replace(sizeRegex, ".$variant.webp")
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
        }
        if (known == null) workingVariant[kind] = -1
        return chain.proceed(request)
    }

    // ---------- Filters ----------

    private open class Pick(name: String, labels: Array<String>, private val values: Array<String>) :
        Filter.Select<String>(name, labels) {
        val value: String get() = values[state]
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

    override fun getFilterList() = FilterList(TypeFilter(), StatusFilter(), SortFilter())

    // ---------- Listings ----------

    private fun browseRequest(page: Int, sort: String, type: String, status: String, query: String): Request {
        val url = "$baseUrl/browse".toHttpUrl().newBuilder().apply {
            if (sort.isNotEmpty()) addQueryParameter("sort", sort)
            if (type.isNotEmpty()) addQueryParameter("type", type)
            if (status.isNotEmpty()) addQueryParameter("status", status)
            if (page > 1) addQueryParameter("page", page.toString())
            if (query.isNotBlank()) addQueryParameter("palsq", query)
        }.build()
        return GET(url, headers)
    }

    override fun popularMangaRequest(page: Int) = browseRequest(page, "popular", "", "", "")
    override fun latestUpdatesRequest(page: Int) = browseRequest(page, "", "", "", "")

    override fun searchMangaRequest(page: Int, query: String, filters: FilterList): Request {
        val type = filters.filterIsInstance<TypeFilter>().firstOrNull()?.value.orEmpty()
        val status = filters.filterIsInstance<StatusFilter>().firstOrNull()?.value.orEmpty()
        val sort = filters.filterIsInstance<SortFilter>().firstOrNull()?.value.orEmpty()
        return browseRequest(page, sort, type, status, query)
    }

    override fun popularMangaSelector() = """a[href^="/series/"]:not([href*="/chapter-"]):has(img)"""
    override fun latestUpdatesSelector() = popularMangaSelector()
    override fun searchMangaSelector() = popularMangaSelector()

    override fun popularMangaFromElement(element: Element): SManga = SManga.create().apply {
        setUrlWithoutDomain(element.absUrl("href"))
        val img = element.selectFirst("img")
        title = img?.attr("alt")?.removeSuffix(" cover")?.trim()?.takeIf { it.isNotBlank() }
            ?: element.text()
        thumbnail_url = img?.absUrl("src")
    }

    override fun latestUpdatesFromElement(element: Element) = popularMangaFromElement(element)
    override fun searchMangaFromElement(element: Element) = popularMangaFromElement(element)

    override fun popularMangaNextPageSelector(): String? = null
    override fun latestUpdatesNextPageSelector(): String? = null
    override fun searchMangaNextPageSelector(): String? = null

    private fun parseList(response: Response, query: String? = null): MangasPage {
        val document = response.asJsoup()
        var mangas = document.select(popularMangaSelector())
            .map(::popularMangaFromElement)
            .distinctBy { it.url }
        if (!query.isNullOrBlank()) {
            val words = query.lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
            mangas = mangas.filter { m -> words.all { m.title.lowercase().contains(it) } }
        }
        val current = response.request.url.queryParameter("page")?.toIntOrNull() ?: 1
        val hasNext = document.select("a[href*=page=]").any {
            Regex("""[?&]page=(\d+)""").find(it.attr("href"))?.groupValues?.get(1)?.toIntOrNull() == current + 1
        }
        return MangasPage(mangas, hasNext)
    }

    override fun popularMangaParse(response: Response) = parseList(response)
    override fun latestUpdatesParse(response: Response) = parseList(response)
    override fun searchMangaParse(response: Response) =
        parseList(response, response.request.url.queryParameter("palsq"))

    // ---------- Details ----------

    override fun mangaDetailsParse(document: Document): SManga = SManga.create().apply {
        val h1 = document.selectFirst("h1")!!
        title = h1.text()
        thumbnail_url = document.selectFirst("""img[alt$=" cover"]""")?.absUrl("src")

        description = document.select("p").maxByOrNull { it.text().length }?.text()?.takeIf { it.length > 40 }
            ?: document.selectFirst("meta[property=og:description]")?.attr("content")

        val body = document.body().text()
        val start = body.indexOf(title).coerceAtLeast(0)
        val window = body.substring(start, minOf(body.length, start + 250))
        status = when {
            window.contains("Ongoing", true) -> SManga.ONGOING
            window.contains("Completed", true) -> SManga.COMPLETED
            window.contains("Hiatus", true) -> SManga.ON_HIATUS
            window.contains("Cancelled", true) || window.contains("Dropped", true) -> SManga.CANCELLED
            else -> SManga.UNKNOWN
        }

        val text = document.body().wholeText()
        fun field(label: String): String? =
            Regex("""$label\s*:?\s*([^\n]+)""").find(text)?.groupValues?.get(1)?.trim()
                ?.takeIf { it.isNotBlank() && !it.startsWith("Artist") && !it.startsWith("Released") }
        author = field("Author")
        artist = field("Artist")

        genre = document.select("""a[href^="/genres/"], a[href*="genre="]""")
            .map { it.text().trim() }.filter { it.isNotBlank() }.distinct()
            .joinToString().takeIf { it.isNotBlank() }
    }

    // ---------- Chapters ----------

    override fun chapterListSelector() = """a[href^="/series/"][href*="/chapter-"]"""

    override fun chapterListParse(response: Response): List<SChapter> {
        val document = response.asJsoup()
        return document.select(chapterListSelector())
            .filter { dateRegex.containsMatchIn(it.text()) }
            .filter { !it.text().contains(Regex("Premium|Locked|Coins", RegexOption.IGNORE_CASE)) }
            .distinctBy { it.attr("href") }
            .map(::chapterFromElement)
    }

    override fun chapterFromElement(element: Element): SChapter = SChapter.create().apply {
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

    // ---------- Pages ----------

    override fun pageListParse(document: Document): List<Page> =
        document.select("""img[src*="img.palscans.org/pages/"], img[data-src*="img.palscans.org/pages/"]""")
            .map { img -> img.absUrl("data-src").ifEmpty { img.absUrl("src") } }
            .distinct()
            .mapIndexed { i, src -> Page(i, imageUrl = src) }

    override fun imageUrlParse(document: Document): String =
        throw UnsupportedOperationException()
}
