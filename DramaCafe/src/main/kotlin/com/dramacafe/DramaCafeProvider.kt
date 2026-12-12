package com.dramacafe

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Document
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean

class DramaCafeProvider : MainAPI() {
    override var mainUrl = "https://ddramacafe-tv.icu"
    override var name = "Drama Cafe"
    override var lang = "ar"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie)

    override val mainPage = mainPageOf(
        "$mainUrl/newvideos.php" to "جديد الأفلام",
        "$mainUrl/topvideos.php" to "الأكثر مشاهدة",
        "$mainUrl/category.php?cat=aflam-araby2" to "أفلام عربي",
        "$mainUrl/category.php?cat=aflam-agnaby" to "أفلام أجنبي"
    )

    private fun String.cleanTitle(): String =
        this.replace(Regex("^(مشاهدة|تحميل)\\s*"), "")
            .replace(Regex("\\s+"), " ")
            .trim()

    private fun hostName(url: String): String =
        Regex("^https?://(?:www\\.)?([^/]+)").find(url)?.groupValues?.get(1) ?: "Server"

    // Movie cards on the home page, category pages and search results.
    private fun Document.toCards(): List<SearchResponse> {
        val seen = HashSet<String>()
        return select("a[href*=\"watch.php?vid=\"]").mapNotNull { a ->
            val href = fixUrl(a.attr("href"))
            val title = a.attr("title").ifBlank { a.text() }.cleanTitle()
            if (title.isBlank() || !seen.add(href)) return@mapNotNull null
            if (!title.contains("فيلم") && !title.contains("movie", ignoreCase = true)) return@mapNotNull null
            val img = a.selectFirst("img") ?: a.parent()?.parent()?.selectFirst("img")
            val poster = img?.attr("data-src")?.ifBlank { null } ?: img?.attr("src")
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = fixUrlNull(poster)
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val sep = if (request.data.contains("?")) "&" else "?"
        val url = if (page <= 1) request.data else "${request.data}${sep}page=$page"
        val items = app.get(url, referer = "$mainUrl/").document.toCards()
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty() && page < 20)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query, "UTF-8")
        val candidates = listOf(
            "$mainUrl/search.php?keywords=$q",
            "$mainUrl/search.php?search=$q",
            "$mainUrl/?s=$q",
            "$mainUrl/search.php?q=$q"
        )
        for (u in candidates) {
            val cards = runCatching { app.get(u, referer = "$mainUrl/").document.toCards() }
                .getOrNull().orEmpty()
            if (cards.isNotEmpty()) return cards
        }
        return emptyList()
    }

    override suspend fun load(url: String): LoadResponse? {
        val doc = app.get(url, referer = "$mainUrl/").document
        val title = (doc.selectFirst("meta[property=og:title]")?.attr("content")
            ?: doc.selectFirst("h1")?.text()
            ?: doc.title()).cleanTitle()
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")
            ?: doc.selectFirst("meta[name=twitter:image]")?.attr("content")
        val plot = doc.selectFirst("meta[property=og:description]")?.attr("content")
            ?: doc.selectFirst("meta[name=description]")?.attr("content")
        val year = Regex("\\b(19|20)\\d{2}\\b").find(title)?.value?.toIntOrNull()

        // The page url is passed on to loadLinks as `data`.
        return newMovieLoadResponse(title, url, TvType.Movie, url) {
            this.posterUrl = fixUrlNull(poster)
            this.plot = plot
            this.year = year
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val doc = app.get(data, referer = "$mainUrl/").document

        // url -> label, in the site's own order
        val servers = LinkedHashMap<String, String>()
        doc.select("li[data-embed-url]").forEach { li ->
            val u = li.attr("data-embed-url").trim()
            if (u.isNotBlank()) {
                servers.putIfAbsent(fixUrl(u), li.selectFirst("strong")?.text()?.trim().orEmpty())
            }
        }
        doc.select("iframe[src], iframe[data-src]").forEach { f ->
            val u = f.attr("src").ifBlank { f.attr("data-src") }.trim()
            if (u.isNotBlank() && !u.contains("/embed.php")) servers.putIfAbsent(fixUrl(u), "")
        }
        if (servers.isEmpty()) {
            // The lighter player page, if the server list could not be read.
            Regex("vid=([0-9a-zA-Z]+)").find(data)?.groupValues?.get(1)?.let {
                servers["$mainUrl/embed.php?vid=$it"] = "Drama Cafe"
            }
        }

        val found = AtomicBoolean(false)
        servers.entries.toList().amap { entry ->
            val embedUrl = entry.key
            val label = entry.value.ifBlank { hostName(embedUrl) }
            // 1) CloudStream's built-in extractors (Voe, Mixdrop, Uqload, Mp4upload, ...).
            val ok = runCatching { loadExtractor(embedUrl, data, subtitleCallback, callback) }
                .getOrDefault(false)
            if (ok) {
                found.set(true)
            } else if (runCatching { genericExtract(embedUrl, label, data, callback, 0) }.getOrDefault(false)) {
                // 2) Our own fallback for hosts without a built-in extractor.
                found.set(true)
            }
        }
        return found.get()
    }

    // Fallback: unpack P.A.C.K.E.R. scripts and look for direct m3u8 / mp4 / mpd links;
    // follow iframes up to three levels deep.
    private suspend fun genericExtract(
        embedUrl: String,
        label: String,
        referer: String,
        callback: (ExtractorLink) -> Unit,
        depth: Int
    ): Boolean {
        val html = app.get(embedUrl, referer = referer).text
        val unpacked = runCatching { getAndUnpack(html) }.getOrDefault("")
        val text = html + "\n" + unpacked
        val urls = Regex("https?:\\\\?/\\\\?/[^\"'\\\\\\s<>]+\\.(?:m3u8|mp4|mpd)[^\"'\\\\\\s<>]*")
            .findAll(text)
            .map { it.value.replace("\\/", "/").replace("&amp;", "&") }
            .distinct()
            .toList()

        var any = false
        for (u in urls) {
            val type = when {
                u.contains(".m3u8") -> ExtractorLinkType.M3U8
                u.contains(".mpd") -> ExtractorLinkType.DASH
                else -> ExtractorLinkType.VIDEO
            }
            callback(
                newExtractorLink(source = label, name = label, url = u, type = type) {
                    this.referer = embedUrl
                    this.quality = Qualities.Unknown.value
                }
            )
            any = true
        }
        if (any || depth >= 3) return any

        val frames = org.jsoup.Jsoup.parse(html, embedUrl)
            .select("iframe[src], iframe[data-src]")
            .map { it.attr("abs:src").ifBlank { it.attr("abs:data-src") } }
            .filter { it.startsWith("http") }
            .distinct()
        for (f in frames) {
            if (genericExtract(f, label, embedUrl, callback, depth + 1)) return true
        }
        return false
    }
}
