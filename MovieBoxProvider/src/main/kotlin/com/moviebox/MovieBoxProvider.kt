package com.moviebox

import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.URLEncoder
import javax.net.ssl.SSLSocket

class MovieBoxProvider : MainAPI() {
    override var mainUrl = "https://moviebox26.com"
    override var name = "MovieBox"
    override val hasMainPage = true
    override var lang = "en"
    override val hasDownloadSupport = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.Anime,
        TvType.AsianDrama,
    )

    override val mainPage = mainPageOf(
        "home" to "Home",
        "trending" to "Trending",
        "recent" to "Recently Updated",
    )

    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    @Volatile
    private var cachedToken: String? = null

    private fun hostName(): String =
        runCatching { URI(mainUrl).host }.getOrNull().takeUnless { it.isNullOrBlank() }
            ?: "moviebox26.com"

    private fun baseHeaders(
        referer: String = "$mainUrl/",
        token: String? = null,
        includeClientBffHeaders: Boolean = false,
        includePlayHeader: Boolean = false,
    ): Map<String, String> = buildMap {
        put("Accept", "application/json")
        put("Origin", mainUrl)
        put("Referer", referer)
        put("User-Agent", userAgent)
        put("X-Request-Lang", "en")
        put("X-Client-Info", """{"timezone":"Asia/Jakarta"}""")
        if (!token.isNullOrBlank()) {
            put("Authorization", "Bearer $token")
        }
        // Standard static headers sent by MovieBox's public web client to BFF endpoints
        if (includeClientBffHeaders || includePlayHeader) {
            put("x-fetc-url", "h5sec\u00a0")
            put("x-fetch-thief", "everyday\u00a0")
        }
        if (includePlayHeader) {
            put("x-fetch-thief1", "everyday1\u00a0")
            // Play endpoint returns 403 invalid region without these.
            put("X-Forwarded-For", "1.1.1.1")
            put("CF-Connecting-IP", "1.1.1.1")
            put("X-Real-IP", "1.1.1.1")
        }
    }

    private fun extractToken(headers: okhttp3.Headers, cookies: Map<String, String>): String? {
        headers["x-user"]?.let { raw ->
            tryParseJson<XUserHeader>(raw)?.token?.takeIf { it.isNotBlank() }?.let { return it }
        }
        cookies["token"]?.takeIf { it.isNotBlank() }?.let { return it }
        return null
    }

    private suspend fun ensureToken(forceRefresh: Boolean = false): String? {
        if (!forceRefresh) {
            cachedToken?.let { return it }
        }
        val resp = app.get(
            url = "$mainUrl/wefeed-h5api-bff/home-v2?host=${hostName()}",
            headers = baseHeaders(),
        )
        return extractToken(resp.okhttpResponse.headers, resp.cookies)?.also {
            cachedToken = it
        }
    }

    private fun SubjectItem.toTvType(): TvType {
        if (subjectType == 1) return TvType.Movie
        val genres = genre.orEmpty().lowercase()
        val country = countryName.orEmpty().lowercase()
        if (genres.contains("anime") || (genres.contains("animation") && country.contains("japan"))) {
            return TvType.Anime
        }
        val asianCountries = listOf("korea", "china", "japan", "thailand", "taiwan", "philippines")
        if (asianCountries.any { country.contains(it) }) {
            return TvType.AsianDrama
        }
        return TvType.TvSeries
    }

    // Adult-content filter: MovieBox does not flag every 18+/21+ title with
    // isPornographic, so genre/title/description are checked as well.
    // Ordinary 18+-rated films (action, horror, thriller) stay visible.
    private val adultGenreTerms = setOf(
        "adult", "erotic", "erotica", "porn", "pornographic", "pornography",
        "hentai", "ecchi", "xxx", "18+", "21+", "nc-17", "softcore", "hardcore",
    )

    private val adultTextRegex = Regex(
        """(?i)\b(bokep|porn\w*|hentai|ecchi|xxx|erotic\w*|softcore|hardcore|sex\s*tape|adult\s+(film|movie|video|content)|anime\s+edition)\b|(?<!\d)(18|21)\+"""
    )

    // Midnight (MovieBox's adult tab, tabId=9) blocklist: everything listed
    // there is hidden whatever its type/genre, because isPornographic is
    // false and genre is innocuous (Drama/Action) for many Midnight items.
    @Volatile
    private var midnightSubjectIds: Set<String> = emptySet()

    @Volatile
    private var midnightDetailPaths: Set<String> = emptySet()

    @Volatile
    private var midnightBlocklistLoaded: Boolean = false

    private suspend fun ensureMidnightBlocklist() {
        if (midnightBlocklistLoaded) return
        // Two attempts, second against the API host directly, so a single
        // failed fetch does not let Midnight cards slip into search results.
        val urls = listOf(
            "$mainUrl/wefeed-h5api-bff/tab-operating?host=${hostName()}&tabId=9",
            "https://h5-api.aoneroom.com/wefeed-h5api-bff/tab-operating?host=${hostName()}&tabId=9",
        )
        for (url in urls) {
            if (midnightBlocklistLoaded) return
            runCatching {
                val resp = app.get(
                    url = url,
                    headers = baseHeaders(),
                )
            extractToken(resp.okhttpResponse.headers, resp.cookies)?.let { cachedToken = it }
            val envelope = tryParseJson<ApiEnvelope<HomeData>>(resp.text)
            val subjects = envelope?.data?.operatingList.orEmpty().flatMap { section ->
                section.subjects.orEmpty() +
                    section.mixTabs.orEmpty().flatMap { it.subjects.orEmpty() }
            }
                if (subjects.isNotEmpty()) {
                    midnightSubjectIds = subjects.mapNotNull { it.subjectId }.toSet()
                    midnightDetailPaths = subjects.mapNotNull { it.detailPath }.toSet()
                    midnightBlocklistLoaded = true
                }
            }
        }
        // On failure the genre/title filter below still applies.
    }

    private fun SubjectItem.isAdultContent(): Boolean {
        if (isPornographic == true) return true
        if (subjectId != null && subjectId in midnightSubjectIds) return true
        if (detailPath != null && detailPath in midnightDetailPaths) return true
        val genreTokens = genre.orEmpty().lowercase()
            .split(',', '/', '|', ';')
            .map { it.trim() }
            .filter { it.isNotBlank() }
        // Exact token match for "adult" so the "Young Adult" genre stays visible.
        if (genreTokens.any { token ->
                token in adultGenreTerms ||
                    listOf("porn", "erotic", "hentai", "xxx", "softcore", "hardcore")
                        .any { term -> token.contains(term) }
            }
        ) return true
        if (adultTextRegex.containsMatchIn(title.orEmpty())) return true
        if (adultTextRegex.containsMatchIn(description.orEmpty())) return true
        return false
    }

    private fun isAdultSearchQuery(query: String): Boolean {
        val normalized = query.trim().lowercase()
        // Legitimate titles that contain an adult keyword stay searchable.
        if (normalized.contains("sex education") || normalized.contains("sex and the city")) {
            return false
        }
        return Regex(
            """(?i)\b(bokep|porn\w*|adult|sex|hentai|xxx|erotic\w*|jav|nude|nudity)\b|(?<!\d)(18|21)\+"""
        ).containsMatchIn(normalized)
    }

    private fun SubjectItem.toSearchResponse(): SearchResponse? {
        val id = detailPath?.takeIf { it.isNotBlank() } ?: return null
        val displayTitle = title?.takeIf { it.isNotBlank() } ?: return null
        if (isAdultContent()) return null
        val href = "$mainUrl/play/$id"
        val poster = cover?.url
        val tvType = toTvType()

        return if (tvType == TvType.Movie) {
            newMovieSearchResponse(displayTitle, href, TvType.Movie) {
                this.posterUrl = poster
            }
        } else {
            newTvSeriesSearchResponse(displayTitle, href, tvType) {
                this.posterUrl = poster
            }
        }
    }

    private fun String.toDetailPath(): String {
        val cleaned = this.substringBefore("?").substringBefore("#").trimEnd('/')
        return cleaned.substringAfterLast("/")
    }

    private fun encodeParam(value: String): String =
        URLEncoder.encode(value, "UTF-8")

    private fun isPlaceholderClip(stream: StreamItem): Boolean {
        val url = stream.url.orEmpty()
        if (url.contains("/other/2026/10/10/80da52722ee7de7a4303290af6783424.mp4")) return true
        val sizeBytes = stream.size?.toLongOrNull() ?: Long.MAX_VALUE
        val durationSec = stream.duration ?: Int.MAX_VALUE
        return stream.resolutions.isNullOrBlank() && durationSec <= 30 && sizeBytes <= 1_000_000L
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        ensureMidnightBlocklist()
        val items = when (request.data) {
            "home" -> {
                if (page > 1) return newHomePageResponse(emptyList(), hasNext = false)
                val resp = app.get(
                    url = "$mainUrl/wefeed-h5api-bff/home-v2?host=${hostName()}",
                    headers = baseHeaders(),
                )
                extractToken(resp.okhttpResponse.headers, resp.cookies)?.let { cachedToken = it }
                val envelope = parseJson<ApiEnvelope<HomeData>>(resp.text)
                envelope.data?.operatingList.orEmpty().mapNotNull { section ->
                    val title = section.title?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    if (adultTextRegex.containsMatchIn(title) ||
                        title.contains("midnight", ignoreCase = true)
                    ) return@mapNotNull null
                    val rawSubjects = section.subjects.orEmpty()
                        .ifEmpty { section.mixTabs?.firstOrNull()?.subjects.orEmpty() }
                    val cards = rawSubjects.mapNotNull { it.toSearchResponse() }
                    if (cards.isEmpty()) null else HomePageList(title, cards)
                }
            }

            "trending" -> {
                val resp = app.get(
                    url = "$mainUrl/wefeed-h5api-bff/subject/trending?page=$page&perPage=20",
                    headers = baseHeaders(token = ensureToken()),
                )
                extractToken(resp.okhttpResponse.headers, resp.cookies)?.let { cachedToken = it }
                val envelope = parseJson<ApiEnvelope<TrendingData>>(resp.text)
                val cards = envelope.data?.subjectList.orEmpty().mapNotNull { it.toSearchResponse() }
                val hasNext = envelope.data?.pager?.hasMore == true
                return newHomePageResponse(
                    list = if (cards.isEmpty()) emptyList() else listOf(HomePageList(request.name, cards)),
                    hasNext = hasNext,
                )
            }

            "recent" -> {
                val resp = app.get(
                    url = "$mainUrl/wefeed-h5api-bff/subject/recently-updated?page=$page&perPage=20",
                    headers = baseHeaders(token = ensureToken()),
                )
                extractToken(resp.okhttpResponse.headers, resp.cookies)?.let { cachedToken = it }
                val envelope = parseJson<ApiEnvelope<RecentlyUpdatedData>>(resp.text)
                val cards = envelope.data?.subjects.orEmpty().mapNotNull { it.toSearchResponse() }
                val hasNext = envelope.data?.pager?.hasMore == true
                return newHomePageResponse(
                    list = if (cards.isEmpty()) emptyList() else listOf(HomePageList(request.name, cards)),
                    hasNext = hasNext,
                )
            }

            else -> emptyList()
        }

        return newHomePageResponse(items, hasNext = false)
    }

    private suspend fun executeSearch(query: String, token: String?): Pair<Int, String> {
        val payload = mapOf(
            "keyword" to query,
            "page" to 1,
            "perPage" to 24,
            "subjectType" to 0,
        ).toJson()
        val resp = app.post(
            url = "$mainUrl/wefeed-h5api-bff/subject/search",
            headers = baseHeaders(token = token),
            requestBody = payload.toRequestBody(jsonMediaType),
        )
        extractToken(resp.okhttpResponse.headers, resp.cookies)?.let { cachedToken = it }
        return resp.code to resp.text
    }

    override suspend fun search(query: String): List<SearchResponse> {
        if (query.isBlank() || isAdultSearchQuery(query)) return emptyList()
        ensureMidnightBlocklist()
        var token = ensureToken()
        var (code, body) = executeSearch(query, token)
        if (code == 400 || code == 401 || body.contains("invalid token", ignoreCase = true)) {
            token = ensureToken(forceRefresh = true)
            val retry = executeSearch(query, token)
            code = retry.first
            body = retry.second
        }
        if (code !in 200..299) return emptyList()
        val envelope = tryParseJson<ApiEnvelope<SearchData>>(body) ?: return emptyList()
        return envelope.data?.items.orEmpty().mapNotNull { it.toSearchResponse() }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun load(url: String): LoadResponse? {
        val detailPath = url.toDetailPath()
        if (detailPath.isBlank()) return null
        val pageUrl = "$mainUrl/play/$detailPath"

        val resp = app.get(
            url = "$mainUrl/wefeed-h5api-bff/detail?detailPath=${encodeParam(detailPath)}",
            headers = baseHeaders(
                referer = pageUrl,
                token = cachedToken,
                includeClientBffHeaders = true,
            ),
        )
        val token = extractToken(resp.okhttpResponse.headers, resp.cookies)?.also {
            cachedToken = it
        } ?: cachedToken

        val envelope = tryParseJson<ApiEnvelope<DetailData>>(resp.text) ?: return null
        val detail = envelope.data ?: return null
        if (detail.isForbid == true) return null
        val subject = detail.subject ?: return null
        ensureMidnightBlocklist()
        if (subject.isAdultContent()) return null
        val subjectId = subject.subjectId?.takeIf { it.isNotBlank() } ?: return null
        val title = subject.title?.takeIf { it.isNotBlank() } ?: return null
        val poster = subject.cover?.url
        val background = subject.trailer?.cover?.url ?: poster
        val plot = subject.description?.takeIf { it.isNotBlank() }
        val year = subject.releaseDate?.take(4)?.toIntOrNull()
        val tags = subject.genre?.split(",")?.map { it.trim() }?.filter { it.isNotBlank() }
        val score = subject.imdbRatingValue?.toDoubleOrNull()?.let { Score.from10(it) }
        val durationMinutes = subject.duration?.takeIf { it > 0 }?.div(60)?.takeIf { it > 0 }
        val actors = detail.stars.orEmpty().mapNotNull { star ->
            val actorName = star.name?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            Actor(actorName, star.avatarUrl) to star.character?.takeIf { it.isNotBlank() }
        }
        val trailerUrl = subject.trailer?.videoAddress?.url?.takeIf { it.isNotBlank() }

        val recommendations = runCatching {
            val recResp = app.get(
                url = "$mainUrl/wefeed-h5api-bff/subject/detail-rec?subjectId=${encodeParam(subjectId)}&page=1&perPage=12",
                headers = baseHeaders(referer = pageUrl, token = token),
            )
            tryParseJson<ApiEnvelope<SearchData>>(recResp.text)
                ?.data?.items.orEmpty()
                .mapNotNull { it.toSearchResponse() }
        }.getOrDefault(emptyList())

        val tvType = subject.toTvType()
        return if (tvType == TvType.Movie) {
            val loadData = LoadLinkPayload(subjectId = subjectId, detailPath = detailPath, se = 0, ep = 0).toJson()
            newMovieLoadResponse(title, pageUrl, TvType.Movie, loadData) {
                this.posterUrl = poster
                this.backgroundPosterUrl = background
                this.plot = plot
                this.year = year
                this.tags = tags
                this.score = score
                this.duration = durationMinutes
                this.recommendations = recommendations
                if (actors.isNotEmpty()) addActors(actors)
                if (trailerUrl != null) addTrailer(trailerUrl)
            }
        } else {
            val episodes = mutableListOf<Episode>()
            detail.resource?.seasons.orEmpty().forEach { seasonItem ->
                val se = seasonItem.se ?: 1
                val epNumbers = buildEpisodeNumbers(seasonItem)
                epNumbers.forEach { epNum ->
                    val epData = LoadLinkPayload(
                        subjectId = subjectId,
                        detailPath = detailPath,
                        se = se,
                        ep = epNum,
                    ).toJson()
                    episodes.add(
                        newEpisode(epData) {
                            this.name = "Episode $epNum"
                            this.season = if (se > 0) se else 1
                            this.episode = epNum
                            this.posterUrl = poster
                        }
                    )
                }
            }

            newTvSeriesLoadResponse(title, pageUrl, tvType, episodes) {
                this.posterUrl = poster
                this.backgroundPosterUrl = background
                this.plot = plot
                this.year = year
                this.tags = tags
                this.score = score
                this.duration = durationMinutes
                this.recommendations = recommendations
                if (actors.isNotEmpty()) addActors(actors)
                if (trailerUrl != null) addTrailer(trailerUrl)
            }
        }
    }

    private fun buildEpisodeNumbers(season: SeasonItem): List<Int> {
        val explicit = season.allEp?.split(",")
            ?.mapNotNull { it.trim().toIntOrNull() }
            ?.filter { it > 0 }
            ?.distinct()
            ?.sorted()
            .orEmpty()
        if (explicit.isNotEmpty()) return explicit
        val maxEp = season.maxEp ?: 0
        return if (maxEp > 0) (1..maxEp).toList() else emptyList()
    }

    // The H5 play API only returns real streams when the x-fetc headers are
    // sent with a trailing non-breaking space, which OkHttp refuses to send.
    // A raw TLS socket sends them as-is (ISO-8859-1), like the web client.
    private fun rawHttpsGet(url: String, headers: Map<String, String>): Pair<Int, String> {
        val httpUrl = url.toHttpUrl()
        val client = app.baseClient
        val plain = Socket()
        try {
            plain.connect(InetSocketAddress(client.dns.lookup(httpUrl.host).first(), httpUrl.port), 10_000)
            plain.soTimeout = 15_000
            val socket = client.sslSocketFactory.createSocket(plain, httpUrl.host, httpUrl.port, true) as SSLSocket
            socket.startHandshake()
            if (!client.hostnameVerifier.verify(httpUrl.host, socket.session)) {
                throw IOException("Bad certificate for ${httpUrl.host}")
            }
            val path = httpUrl.encodedPath + (httpUrl.encodedQuery?.let { "?$it" } ?: "")
            val request = buildString {
                append("GET $path HTTP/1.1\r\nHost: ${httpUrl.host}\r\n")
                for ((key, value) in headers) append("$key: $value\r\n")
                append("Connection: close\r\n\r\n")
            }
            socket.outputStream.write(request.toByteArray(Charsets.ISO_8859_1))
            socket.outputStream.flush()
            val reply = String(socket.inputStream.readBytes(), Charsets.ISO_8859_1)
            val head = reply.substringBefore("\r\n\r\n")
            var body = reply.substringAfter("\r\n\r\n", "")
            if (Regex("(?im)^transfer-encoding:.*chunked").containsMatchIn(head)) {
                body = buildString {
                    var pos = 0
                    while (true) {
                        val lineEnd = body.indexOf("\r\n", pos)
                        if (lineEnd < 0) break
                        val size = body.substring(pos, lineEnd).substringBefore(';').trim().toIntOrNull(16)
                        if (size == null || size == 0) break
                        val start = lineEnd + 2
                        append(body, start, minOf(start + size, body.length))
                        pos = start + size + 2
                        if (pos >= body.length) break
                    }
                }
            }
            val code = head.substringBefore("\r\n").split(" ").getOrNull(1)?.toIntOrNull() ?: 0
            return code to String(body.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8)
        } finally {
            plain.close()
        }
    }

    private suspend fun fetchWebPlayData(payload: LoadLinkPayload): PlayData? {
        val sites = listOf(
            "https://mzfi.me",
            "https://netnaija.film",
            "https://movieboxhd.net",
            "https://123moviesfree.club",
            mainUrl,
            "https://h5-api.aoneroom.com",
        )
        for (site in sites) {
            val data = runCatching {
                val playUrl = "$site/wefeed-h5api-bff/subject/play" +
                    "?subjectId=${encodeParam(payload.subjectId)}" +
                    "&se=${payload.se}&ep=${payload.ep}" +
                    "&detailPath=${encodeParam(payload.detailPath)}" +
                    "&streamSignType=1&supportCodecs%5Bhevc%5D=1&supportCodecs%5Bh264%5D=1"
                val headers = mapOf(
                    "User-Agent" to userAgent,
                    "Accept" to "application/json",
                    "Origin" to site,
                    "Referer" to "$site/spa/videoPlayPage/movies/${payload.detailPath}" +
                        "?id=${payload.subjectId}&type=/movie/detail" +
                        "&detailSe=${payload.se}&detailEp=${payload.ep}&lang=en",
                    "X-Client-Info" to """{"timezone":"Asia/Jakarta"}""",
                    "x-fetc-url" to "h5sec\u00A0",
                    "x-fetch-thief" to "everyday\u00A0",
                    "x-fetch-thief1" to "everyday1\u00A0",
                )
                val (code, body) = withContext(Dispatchers.IO) { rawHttpsGet(playUrl, headers) }
                if (code != 200) null
                else tryParseJson<ApiEnvelope<PlayData>>(body)?.data
            }.getOrNull() ?: continue
            val hasRealStreams = data.streams.orEmpty().any { !it.url.isNullOrBlank() && !isPlaceholderClip(it) } ||
                !data.hls.isNullOrEmpty() || !data.dash.isNullOrEmpty()
            if (hasRealStreams) return data
        }
        return null
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val payload = tryParseJson<LoadLinkPayload>(data) ?: return false
        val referer = "$mainUrl/play/${payload.detailPath}"
        val token = ensureToken()

        val playUrl = buildString {
            append("$mainUrl/wefeed-h5api-bff/subject/play")
            append("?subjectId=${encodeParam(payload.subjectId)}")
            append("&se=${payload.se}")
            append("&ep=${payload.ep}")
            append("&seep=all")
            append("&detailPath=${encodeParam(payload.detailPath)}")
            append("&streamSignType=1")
            append("&supportCodecs%5Bh264%5D=1")
            append("&supportCodecs%5Bhevc%5D=2")
        }

        // Attempt 1: current token with play headers. Attempt 2: fresh token
        // without the x-fetc headers, in case either is what the API rejects.
        var playData: PlayData? = fetchWebPlayData(payload)
        val attempts = if (playData != null) emptyList() else listOf(token to true, null to false)
        for ((attemptToken, withPlayHeaders) in attempts) {
            val useToken = attemptToken ?: ensureToken(forceRefresh = true)
            val resp = runCatching {
                app.get(
                    url = playUrl,
                    headers = baseHeaders(
                        referer = referer,
                        token = useToken,
                        includePlayHeader = withPlayHeaders,
                    ) + if (withPlayHeaders) emptyMap() else mapOf(
                        "X-Forwarded-For" to "1.1.1.1",
                        "CF-Connecting-IP" to "1.1.1.1",
                        "X-Real-IP" to "1.1.1.1",
                    ),
                )
            }.getOrNull() ?: continue
            extractToken(resp.okhttpResponse.headers, resp.cookies)?.let { cachedToken = it }
            val data = tryParseJson<ApiEnvelope<PlayData>>(resp.text)?.data
            if (data != null) {
                playData = data
                val hasStreams = !data.streams.isNullOrEmpty() ||
                    !data.hls.isNullOrEmpty() || !data.dash.isNullOrEmpty()
                if (hasStreams) break
            }
        }
        val playDataResult = playData ?: return false
        if (playDataResult.vipLocked == true) return false
        val playDataFinal = playDataResult

        val mp4Streams = playDataFinal.streams.orEmpty()
            .filter { !it.url.isNullOrBlank() && it.vipLocked != true && !isPlaceholderClip(it) }
        val hlsStreams = playDataFinal.hls.orEmpty()
            .filter { !it.url.isNullOrBlank() && it.vipLocked != true }
        val dashStreams = playDataFinal.dash.orEmpty()
            .filter { !it.url.isNullOrBlank() && it.vipLocked != true }

        // Fetch public captions/subtitles using the first available MP4 stream ID
        val captionStreamId = mp4Streams.firstOrNull()?.id
            ?: dashStreams.firstOrNull()?.id
            ?: hlsStreams.firstOrNull()?.id
        if (!captionStreamId.isNullOrBlank()) {
            runCatching {
                val format = if (mp4Streams.isNotEmpty()) "MP4" else if (dashStreams.isNotEmpty()) "DASH" else "HLS"
                val capUrl = "$mainUrl/wefeed-h5api-bff/subject/caption" +
                    "?format=$format&id=${encodeParam(captionStreamId)}" +
                    "&subjectId=${encodeParam(payload.subjectId)}" +
                    "&detail_path=${encodeParam(payload.detailPath)}"
                val capResp = app.get(
                    url = capUrl,
                    headers = baseHeaders(referer = referer, token = cachedToken ?: token),
                )
                tryParseJson<ApiEnvelope<CaptionData>>(capResp.text)
                    ?.data?.captions.orEmpty()
                    .forEach { cap ->
                        val subUrl = cap.url?.takeIf { it.isNotBlank() } ?: return@forEach
                        val label = cap.lanName?.takeIf { it.isNotBlank() }
                            ?: cap.lan?.takeIf { it.isNotBlank() }
                            ?: "Subtitle"
                        subtitleCallback(SubtitleFile(label, subUrl))
                    }
            }
        }

        var foundAny = false

        mp4Streams.forEach { stream ->
            val streamUrl = stream.url ?: return@forEach
            val resLabel = stream.resolutions?.takeIf { it.isNotBlank() }?.let { "${it}p" } ?: "Auto"
            val codecTag = stream.codecName?.takeIf { it.isNotBlank() }?.uppercase()?.let { " [$it]" } ?: ""
            callback(
                newExtractorLink(
                    source = name,
                    name = "$name $resLabel$codecTag",
                    url = streamUrl,
                    type = ExtractorLinkType.VIDEO,
                ) {
                    this.referer = referer
                    this.quality = getQualityFromName(stream.resolutions)
                }
            )
            foundAny = true
        }

        hlsStreams.forEach { stream ->
            val streamUrl = stream.url ?: return@forEach
            val headers = buildStreamHeaders(stream, referer)
            callback(
                newExtractorLink(
                    source = name,
                    name = "$name HLS",
                    url = streamUrl,
                    type = ExtractorLinkType.M3U8,
                ) {
                    this.referer = referer
                    this.quality = getQualityFromName(stream.resolutions?.substringBefore(","))
                    this.headers = headers
                }
            )
            foundAny = true
        }

        dashStreams.forEach { stream ->
            val streamUrl = stream.url ?: return@forEach
            val headers = buildStreamHeaders(stream, referer)
            callback(
                newExtractorLink(
                    source = name,
                    name = "$name DASH",
                    url = streamUrl,
                    type = ExtractorLinkType.DASH,
                ) {
                    this.referer = referer
                    this.quality = getQualityFromName(stream.resolutions?.substringBefore(","))
                    this.headers = headers
                }
            )
            foundAny = true
        }

        return foundAny
    }

    private fun buildStreamHeaders(stream: StreamItem, referer: String): Map<String, String> = buildMap {
        put("Referer", referer)
        put("Origin", mainUrl)
        val signCookie = stream.signCookie?.takeIf { it.isNotBlank() }
        if (signCookie != null) {
            put("Cookie", signCookie)
        }
    }
}
