package com.moviebox

import android.os.Build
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
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.zip.GZIPInputStream
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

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

    /**
     * Pure ASCII headers safe for OkHttp / NiceHttp.
     */
    private fun asciiHeaders(
        referer: String = "$mainUrl/",
        token: String? = null,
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
    }

    /**
     * Headers for /wefeed-h5api-bff/subject/play, matching MovieBox's public web client.
     * Note: These contain trailing NBSP (U+00A0 / UTF-8 C2 A0) which OkHttp rejects or strips,
     * so they must be sent via [httpsGetRawUtf8Headers] instead of NiceHttp/OkHttp.
     */
    private fun playRawHeaders(
        referer: String,
        token: String?,
    ): Map<String, String> = buildMap {
        putAll(asciiHeaders(referer = referer, token = token))
        put("x-fetc-url", "h5sec\u00a0")
        put("x-fetch-thief", "everyday\u00a0")
        put("x-fetch-thief1", "everyday1\u00a0")
    }

    private data class RawHttpResponse(
        val code: Int,
        val headers: Map<String, List<String>>,
        val body: String,
    ) {
        fun header(name: String): String? =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }
                ?.value?.firstOrNull()

        fun cookies(): Map<String, String> {
            val map = mutableMapOf<String, String>()
            headers.entries
                .filter { it.key.equals("Set-Cookie", ignoreCase = true) }
                .flatMap { it.value }
                .forEach { raw ->
                    val pair = raw.substringBefore(";").trim()
                    val idx = pair.indexOf('=')
                    if (idx > 0) {
                        map[pair.substring(0, idx).trim()] = pair.substring(idx + 1).trim()
                    }
                }
            return map
        }
    }

    /**
     * Performs an HTTPS/1.1 GET over a verified TLS socket while preserving exact UTF-8 header bytes.
     * OkHttp and Android's HttpURLConnection reject (IllegalArgumentException) or trim U+00A0 bytes
     * required by MovieBox's public /subject/play endpoint.
     */
    private fun httpsGetRawUtf8Headers(
        urlStr: String,
        headers: Map<String, String>,
        redirectsLeft: Int = 3,
    ): RawHttpResponse {
        val uri = URI(urlStr)
        val host = uri.host ?: return RawHttpResponse(0, emptyMap(), "")
        val port = if (uri.port > 0) uri.port else 443
        val path = (uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/") +
            (uri.rawQuery?.let { "?$it" } ?: "")

        val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val socket = factory.createSocket() as SSLSocket
        socket.use { tls ->
            tls.connect(InetSocketAddress(host, port), 15_000)
            tls.soTimeout = 20_000
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                val params = tls.sslParameters
                params.serverNames = listOf(SNIHostName(host))
                tls.sslParameters = params
            }
            tls.startHandshake()

            val verifier = HttpsURLConnection.getDefaultHostnameVerifier()
            if (!verifier.verify(host, tls.session)) {
                throw SSLHandshakeException("TLS hostname verification failed for $host")
            }

            val reqBuilder = StringBuilder()
            reqBuilder.append("GET ").append(path).append(" HTTP/1.1\r\n")
            reqBuilder.append("Host: ").append(host).append("\r\n")
            reqBuilder.append("Connection: close\r\n")
            reqBuilder.append("Accept-Encoding: identity\r\n")
            for ((k, v) in headers) {
                reqBuilder.append(k).append(": ").append(v).append("\r\n")
            }
            reqBuilder.append("\r\n")

            val out = tls.outputStream
            out.write(reqBuilder.toString().toByteArray(StandardCharsets.UTF_8))
            out.flush()

            val raw = ByteArrayOutputStream()
            val input = tls.inputStream
            val buffer = ByteArray(8192)
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                raw.write(buffer, 0, read)
            }

            val all = raw.toByteArray()
            val sep = findHeaderSeparator(all)
            if (sep == -1) return RawHttpResponse(0, emptyMap(), "")

            val headerLines = String(all, 0, sep, StandardCharsets.ISO_8859_1).split("\r\n")
            val statusCode = headerLines.firstOrNull()
                ?.split(" ")
                ?.getOrNull(1)
                ?.toIntOrNull() ?: 0

            val respHeaders = mutableMapOf<String, MutableList<String>>()
            for (i in 1 until headerLines.size) {
                val line = headerLines[i]
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val key = line.substring(0, colon).trim()
                    val value = line.substring(colon + 1).trim()
                    respHeaders.getOrPut(key) { mutableListOf() }.add(value)
                }
            }

            if (statusCode in listOf(301, 302, 303, 307, 308) && redirectsLeft > 0) {
                val location = respHeaders.entries
                    .firstOrNull { it.key.equals("Location", ignoreCase = true) }
                    ?.value?.firstOrNull()
                if (!location.isNullOrBlank()) {
                    val resolved = uri.resolve(location).toString()
                    return httpsGetRawUtf8Headers(resolved, headers, redirectsLeft - 1)
                }
            }

            var bodyBytes = all.copyOfRange(sep + 4, all.size)
            val transferEncoding = respHeaders.entries
                .firstOrNull { it.key.equals("Transfer-Encoding", ignoreCase = true) }
                ?.value?.joinToString(",")?.lowercase(Locale.ROOT).orEmpty()
            if (transferEncoding.contains("chunked")) {
                bodyBytes = decodeChunked(bodyBytes)
            }

            val contentEncoding = respHeaders.entries
                .firstOrNull { it.key.equals("Content-Encoding", ignoreCase = true) }
                ?.value?.joinToString(",")?.lowercase(Locale.ROOT).orEmpty()
            if (contentEncoding.contains("gzip")) {
                bodyBytes = GZIPInputStream(ByteArrayInputStream(bodyBytes)).use { it.readBytes() }
            }

            return RawHttpResponse(
                code = statusCode,
                headers = respHeaders,
                body = String(bodyBytes, StandardCharsets.UTF_8),
            )
        }
    }

    private fun findHeaderSeparator(data: ByteArray): Int {
        for (i in 0 until data.size - 3) {
            if (data[i] == '\r'.code.toByte() &&
                data[i + 1] == '\n'.code.toByte() &&
                data[i + 2] == '\r'.code.toByte() &&
                data[i + 3] == '\n'.code.toByte()
            ) {
                return i
            }
        }
        return -1
    }

    private fun decodeChunked(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        var i = 0
        while (i < data.size) {
            var lineEnd = i
            while (lineEnd < data.size - 1 &&
                !(data[lineEnd] == '\r'.code.toByte() && data[lineEnd + 1] == '\n'.code.toByte())
            ) {
                lineEnd++
            }
            if (lineEnd >= data.size - 1) break
            val sizeToken = String(data, i, lineEnd - i, StandardCharsets.US_ASCII)
                .substringBefore(";")
                .trim()
            if (sizeToken.isEmpty()) break
            val chunkSize = sizeToken.toIntOrNull(16) ?: break
            if (chunkSize == 0) break
            val start = lineEnd + 2
            val end = (start + chunkSize).coerceAtMost(data.size)
            out.write(data, start, end - start)
            i = end + 2
        }
        return out.toByteArray()
    }

    private fun extractToken(xUserHeader: String?, cookies: Map<String, String>): String? {
        xUserHeader?.let { raw ->
            tryParseJson<XUserHeader>(raw)?.token?.takeIf { it.isNotBlank() }?.let { return it }
        }
        cookies["token"]?.takeIf { it.isNotBlank() }?.let { return it }
        return null
    }

    private fun extractToken(headers: okhttp3.Headers, cookies: Map<String, String>): String? =
        extractToken(headers["x-user"], cookies)

    private suspend fun ensureToken(forceRefresh: Boolean = false): String? {
        if (!forceRefresh) {
            cachedToken?.let { return it }
        }
        val resp = app.get(
            url = "$mainUrl/wefeed-h5api-bff/home-v2?host=${hostName()}",
            headers = asciiHeaders(),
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

    private fun SubjectItem.toSearchResponse(): SearchResponse? {
        val id = detailPath?.takeIf { it.isNotBlank() } ?: return null
        val displayTitle = title?.takeIf { it.isNotBlank() } ?: return null
        if (isPornographic == true) return null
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
        val items = when (request.data) {
            "home" -> {
                if (page > 1) return newHomePageResponse(emptyList(), hasNext = false)
                val resp = app.get(
                    url = "$mainUrl/wefeed-h5api-bff/home-v2?host=${hostName()}",
                    headers = asciiHeaders(),
                )
                extractToken(resp.okhttpResponse.headers, resp.cookies)?.let { cachedToken = it }
                val envelope = parseJson<ApiEnvelope<HomeData>>(resp.text)
                envelope.data?.operatingList.orEmpty().mapNotNull { section ->
                    val title = section.title?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    val rawSubjects = section.subjects.orEmpty()
                        .ifEmpty { section.mixTabs?.firstOrNull()?.subjects.orEmpty() }
                    val cards = rawSubjects.mapNotNull { it.toSearchResponse() }
                    if (cards.isEmpty()) null else HomePageList(title, cards)
                }
            }

            "trending" -> {
                val resp = app.get(
                    url = "$mainUrl/wefeed-h5api-bff/subject/trending?page=$page&perPage=20",
                    headers = asciiHeaders(token = ensureToken()),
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
                    headers = asciiHeaders(token = ensureToken()),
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
            headers = asciiHeaders(token = token),
            requestBody = payload.toRequestBody(jsonMediaType),
        )
        extractToken(resp.okhttpResponse.headers, resp.cookies)?.let { cachedToken = it }
        return resp.code to resp.text
    }

    override suspend fun search(query: String): List<SearchResponse> {
        if (query.isBlank()) return emptyList()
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
            headers = asciiHeaders(referer = pageUrl, token = cachedToken),
        )
        val token = extractToken(resp.okhttpResponse.headers, resp.cookies)?.also {
            cachedToken = it
        } ?: cachedToken

        val envelope = tryParseJson<ApiEnvelope<DetailData>>(resp.text) ?: return null
        val detail = envelope.data ?: return null
        if (detail.isForbid == true) return null
        val subject = detail.subject ?: return null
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
                headers = asciiHeaders(referer = pageUrl, token = token),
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

    private fun parseQuality(resolution: String?): Int {
        val clean = resolution?.substringBefore(",")?.trim()
        return clean?.toIntOrNull() ?: getQualityFromName(clean)
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val payload = tryParseJson<LoadLinkPayload>(data) ?: return false
        val referer = "$mainUrl/play/${payload.detailPath}"
        var token = ensureToken()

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

        var resp = httpsGetRawUtf8Headers(
            urlStr = playUrl,
            headers = playRawHeaders(referer = referer, token = token),
        )
        extractToken(resp.header("x-user"), resp.cookies())?.let { cachedToken = it }

        if (resp.code == 400 || resp.code == 401 || resp.body.contains("invalid token", ignoreCase = true)) {
            token = ensureToken(forceRefresh = true)
            resp = httpsGetRawUtf8Headers(
                urlStr = playUrl,
                headers = playRawHeaders(referer = referer, token = token),
            )
            extractToken(resp.header("x-user"), resp.cookies())?.let { cachedToken = it }
        }

        val playData = tryParseJson<ApiEnvelope<PlayData>>(resp.body)?.data ?: return false
        if (playData.vipLocked == true) return false

        val mp4Streams = playData.streams.orEmpty()
            .filter { !it.url.isNullOrBlank() && it.vipLocked != true && !isPlaceholderClip(it) }
        val hlsStreams = playData.hls.orEmpty()
            .filter { !it.url.isNullOrBlank() && it.vipLocked != true }
        val dashStreams = playData.dash.orEmpty()
            .filter { !it.url.isNullOrBlank() && it.vipLocked != true }

        // Fetch public captions/subtitles using the first available stream ID
        val captionStreamId = mp4Streams.firstOrNull()?.id
            ?: dashStreams.firstOrNull()?.id
            ?: hlsStreams.firstOrNull()?.id
        if (!captionStreamId.isNullOrBlank()) {
            runCatching {
                val format = when {
                    mp4Streams.isNotEmpty() -> "MP4"
                    dashStreams.isNotEmpty() -> "DASH"
                    else -> "HLS"
                }
                val capUrl = "$mainUrl/wefeed-h5api-bff/subject/caption" +
                    "?format=$format&id=${encodeParam(captionStreamId)}" +
                    "&subjectId=${encodeParam(payload.subjectId)}" +
                    "&detail_path=${encodeParam(payload.detailPath)}"
                val capResp = app.get(
                    url = capUrl,
                    headers = asciiHeaders(referer = referer, token = cachedToken ?: token),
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
            val headers = buildStreamHeaders(stream, referer)
            callback(
                newExtractorLink(
                    source = name,
                    name = "$name $resLabel$codecTag",
                    url = streamUrl,
                    type = ExtractorLinkType.VIDEO,
                ) {
                    this.referer = referer
                    this.quality = parseQuality(stream.resolutions)
                    this.headers = headers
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
                    this.quality = parseQuality(stream.resolutions)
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
                    this.quality = parseQuality(stream.resolutions)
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
        put("User-Agent", userAgent)
        val signCookie = stream.signCookie?.takeIf { it.isNotBlank() }
        if (signCookie != null) {
            put("Cookie", signCookie)
        }
    }
}
