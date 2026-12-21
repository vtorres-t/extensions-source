package eu.kanade.tachiyomi.extension.es.mangacrab

import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.source.KeiSource
import keiyoushi.source.model.MangasPage
import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.SMangaUpdate
import keiyoushi.utils.asJsoup
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.getTurnstileToken
import keiyoushi.utils.long
import keiyoushi.utils.parseAs
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

@Source
abstract class MangaCrab :
    KeiSource(),
    ConfigurableSource {

    private val preferences by getPreferencesLazy()

    private val apiUrl get() = "$baseUrl/api/mv"

    private val mvClientMutex = Mutex()
    private val tokenMutex = Mutex()

    @Volatile
    private var lastScanMark: TimeMark? = null

    @Volatile
    private var tokenState: TokenState? = null

    private class TokenState(val client: String, val value: String, val issuedAt: TimeMark, val ttl: Duration)

    private suspend fun apiGet(url: HttpUrl): Response {
        val mvClient = preferences.getString(PREF_MV_CLIENT, null) ?: fetchMvClient(null)
        try {
            return requestApi(url, mvClient, forceToken = false)
        } catch (e: HttpException) {
            if (e.code != 401 && e.code != 403) throw e
        }
        return requestApi(url, fetchMvClient(mvClient), forceToken = true)
    }

    private suspend fun requestApi(url: HttpUrl, mvClient: String, forceToken: Boolean): Response {
        val token = getToken(mvClient, forceToken)
        return client.get(url, apiHeaders(mvClient, token), Fetch.XHR)
    }

    private class TokenState(
        val client: String,
        val value: String,
        val issuedAt: TimeMark,
        val ttl: Duration,
        val ua: String = "",
        val cookies: String = "",
    )

    private fun apiHeaders(mvClient: String, token: String): Headers {
        val state = tokenState
        return headersBuilder()
            .set(mvClient.substringBefore(':'), mvClient.substringAfter(':'))
            .set(TOKEN_HEADER, token)
            .set("Origin", baseUrl)
            .set("Referer", "$baseUrl/")
            .apply {
                if (state != null && state.ua.isNotEmpty()) set("User-Agent", state.ua)
                if (state != null && state.cookies.isNotEmpty()) set("Cookie", state.cookies)
            }
            .build()
    }

    private suspend fun getToken(mvClient: String, force: Boolean): String = tokenMutex.withLock {
        val cached = tokenState
        if (!force && cached != null && cached.client == mvClient && cached.issuedAt.elapsedNow() < cached.ttl / 2) {
            return cached.value
        }
        val siteKey = preferences.getString(PREF_SITEKEY, null) ?: DEFAULT_SITEKEY
        val solverEndpoint = preferences.getString(PREF_SOLVER_URL, DEFAULT_SOLVER_URL)?.trim().orEmpty()

        if (solverEndpoint.isNotEmpty()) {
            val solved = fetchRemoteTurnstile(
                endpoint = solverEndpoint,
                targetUrl = baseUrl,
                key = siteKey,
                headerName = mvClient.substringBefore(':'),
                headerVal = mvClient.substringAfter(':'),
            )
            val ttl = (solved.expiresIn?.seconds ?: DEFAULT_TOKEN_TTL).coerceAtLeast(30.seconds)
            tokenState = TokenState(
                client = mvClient,
                value = solved.token,
                issuedAt = TimeSource.Monotonic.markNow(),
                ttl = ttl,
                ua = solved.userAgent,
                cookies = solved.cookies,
            )
            return solved.token
        }

        val turnstile = getTurnstileToken(baseUrl, siteKey)
        val headers = headersBuilder()
            .set(mvClient.substringBefore(':'), mvClient.substringAfter(':'))
            .set(CF_HEADER, turnstile)
            .build()

        val dto = client.get("$baseUrl$TOKEN_PATH".toHttpUrl(), headers, Fetch.XHR).parseAs<TokenDto>()
        val ttl = (dto.expiresIn?.seconds ?: DEFAULT_TOKEN_TTL).coerceAtLeast(30.seconds)
        tokenState = TokenState(mvClient, dto.token, TimeSource.Monotonic.markNow(), ttl)
        dto.token
    }

    private suspend fun fetchRemoteTurnstile(
        endpoint: String,
        targetUrl: String,
        key: String,
        headerName: String,
        headerVal: String,
    ): SolverResponseDto {
        val reqUrl = endpoint.toHttpUrl().newBuilder()
            .addQueryParameter("url", targetUrl)
            .addQueryParameter("sitekey", key)
            .addQueryParameter("header_name", headerName)
            .addQueryParameter("header_val", headerVal)
            .build()
        return client.get(reqUrl, Fetch.XHR).parseAs()
    }


    private suspend fun fetchMvClient(stale: String?): String = mvClientMutex.withLock {
        preferences.getString(PREF_MV_CLIENT, null)?.takeIf { it != stale }?.let { return it }
        if (stale != null && lastScanMark?.let { it.elapsedNow() < RESCAN_COOLDOWN } == true) return stale
        lastScanMark = TimeSource.Monotonic.markNow()

        val home = client.get(baseUrl, Fetch.DOCUMENT).asJsoup()
        val scriptUrls = (
            home.select("link[rel=modulepreload]").map { it.absUrl("href") } +
                home.select("script[src]").map { it.absUrl("src") }
            ).filter { it.isNotBlank() }.distinct().take(MAX_SCRIPTS)

        var headerFunction: String? = null
        for (scriptUrl in scriptUrls) {
            val script = client.get(scriptUrl, Fetch.SCRIPT).body.string()
            SITEKEY_REGEX.find(script)?.let {
                preferences.edit().putString(PREF_SITEKEY, it.groupValues[1]).apply()
            }
            headerFunction = headerFunction ?: SPREAD_REGEX.find(script)?.groupValues?.get(1)
            val match = headerFunction?.let { headerRegex(it).find(script) } ?: continue
            val mvClient = "${match.groupValues[1]}:${match.groupValues[2]}"
            preferences.edit().putString(PREF_MV_CLIENT, mvClient).apply()
            return mvClient
        }
        throw Exception("No se encontró el cliente de la API")
    }

    private fun headerRegex(function: String) = Regex(
        """function\s+${Regex.escape(function)}\s*\(\s*\)\s*\{\s*return\s*\{\s*["'`]([^"'`]+)["'`]\s*:\s*["'`]([^"'`]+)["'`]""",
    )

    override suspend fun getPopularMangaList(page: Int): MangasPage = getMangas(page, feed = "discover")

    override suspend fun getLatestMangaList(page: Int): MangasPage = getMangas(page, feed = "updated")

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val genres = filters.firstInstanceOrNull<GenreFilter>()
        return getMangas(
            page = page,
            query = query,
            genres = genres?.included.orEmpty(),
            excludedGenres = genres?.excluded.orEmpty(),
            status = filters.firstInstanceOrNull<StatusFilter>()?.selected.orEmpty(),
            origin = filters.firstInstanceOrNull<OriginFilter>()?.selected.orEmpty(),
            ranking = filters.firstInstanceOrNull<RankingFilter>()?.selected.orEmpty(),
            feed = filters.firstInstanceOrNull<FeedFilter>()?.selected ?: "discover",
        )
    }

    private suspend fun getMangas(
        page: Int,
        query: String = "",
        genres: String = "",
        excludedGenres: String = "",
        status: String = "",
        origin: String = "",
        ranking: String = "",
        feed: String,
    ): MangasPage {
        val url = "$apiUrl/mangas".toHttpUrl().newBuilder()
            .addQueryParameter("page", page.toString())
            .addQueryParameter("per_page", PER_PAGE.toString())
            .addQueryParameter("search", query)
            .apply {
                if (genres.isNotEmpty()) addQueryParameter("genres", genres)
                if (excludedGenres.isNotEmpty()) addQueryParameter("exclude_genres", excludedGenres)
            }
            .addQueryParameter("status", status)
            .addQueryParameter("origin", origin)
            .addQueryParameter("chapter_type", "")
            .addQueryParameter("ranking", ranking)
            .addQueryParameter("feed", feed)
            .addQueryParameter("nsfw", "false")
            .addQueryParameter("nsfw_only", "false")
            .build()

        val dto = apiGet(url).parseAs<MangasDto>()
        return MangasPage(dto.items.map { it.toCleanedSManga() }, dto.pagination.hasNext)
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.topPrivateDomain() != baseUrl.toHttpUrl().topPrivateDomain()) return null
        if (url.pathSegments.getOrNull(0) != "series") return null
        val slug = url.pathSegments.getOrNull(1)?.takeIf { it.isNotEmpty() } ?: return null
        return getMangaDto(slug).toCleanedSManga().apply { initialized = true }
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val slug = getMangaUrl(manga).toHttpUrl().pathSegments[1]
        val savedId = manga.memo["mangaId"]?.long
        val details = if (savedId == null) getMangaDto(slug) else null
        val mangaId = savedId ?: details!!.id
        return SMangaUpdate(
            manga = {
                when {
                    details != null -> details.toCleanedSManga()
                    fetchDetails -> getMangaDto(slug).toCleanedSManga()
                    else -> manga
                }
            },
            chapters = { if (fetchChapters) getChapters(mangaId) else chapters },
        )
    }

    private fun MangaDto.toCleanedSManga(): SManga = toSManga().apply {
        title = title.cleanTitle()
    }

    private suspend fun getMangaDto(slug: String): MangaDto = apiGet("$apiUrl/mangas/by-slug/$slug".toHttpUrl()).parseAs()

    private suspend fun getChapters(mangaId: Long): List<SChapter> {
        val showLocked = preferences.getBoolean(PREF_SHOW_LOCKED, false)
        val url = "$apiUrl/mangas/$mangaId/chapters".toHttpUrl().newBuilder()
            .addQueryParameter("per_page", CHAPTERS_PER_PAGE.toString())
            .build()
        return apiGet(url)
            .parseAs<ChaptersDto>()
            .items
            .filter { showLocked || !it.isLocked }
            .map { it.toSChapter(mangaId) }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val mangaId = chapter.memo["mangaId"]?.long
            ?: throw Exception("Actualiza la lista de capítulos")

        val url = "$apiUrl/mangas/$mangaId/chapter".toHttpUrl().newBuilder()
            .addQueryParameter("chapter_slug", getChapterUrl(chapter).toHttpUrl().pathSegments.last())
            .build()
        val dto = apiGet(url).parseAs<ChapterContentDto>()

        if (dto.isLocked) {
            throw Exception(
                if (dto.scheduleTs == 0L) {
                    "Capítulo VIP bloqueado"
                } else {
                    "Capítulo VIP bloqueado hasta el ${Instant.ofEpochSecond(dto.scheduleTs).atZone(ZoneId.systemDefault()).format(UNLOCK_FORMAT)}"
                },
            )
        }

        val securityHeader = dto.security?.takeIf { it.enabled == 1 }?.header
        val content = dto.content ?: return emptyList()
        if (!content.text.isNullOrEmpty()) throw Exception("Los capítulos de novela no son compatibles")
        return (content.pages + content.images).mapIndexed { index, imageUrl ->
            Page(index, imageUrl = if (securityHeader == null) imageUrl else "$imageUrl#$securityHeader")
        }
    }

    override fun getImageRequest(page: Page): Request {
        val request = super.getImageRequest(page)
        val securityHeader = request.url.fragment ?: return request
        return request.newBuilder().header("fansy", securityHeader).build()
    }

    override val supportsFilterFetching: Boolean get() = true

    override suspend fun fetchFilterData(): JsonElement = apiGet("$apiUrl/mangas/filters".toHttpUrl()).parseAs<JsonElement>()

    override fun getFilterList(data: JsonElement?): FilterList {
        val filters = data?.parseAs<FiltersDto>() ?: return FilterList()
        return FilterList(
            FeedFilter(filters.feeds),
            RankingFilter(filters.rankings),
            StatusFilter(filters.statuses),
            OriginFilter(filters.origins),
            GenreFilter(filters.genres),
        )
    }

    private fun String.cleanTitle(): String {
        var result = this

        if (preferences.getBoolean(CLEAN_ENABLED_PREF, true)) {
            val tags = preferences.getString(
                CLEAN_TAGS_PREF,
                DEFAULT_TAGS,
            )
                ?.split(",")
                ?.map { Regex.escape(it.trim()) }
                ?.filter { it.isNotEmpty() }
                .orEmpty()

            if (tags.isNotEmpty()) {
                val joinedTags = tags.joinToString("|")
                val bracketPattern = Regex("""\s*[\(\[]($joinedTags)[\)\]]\s*""", RegexOption.IGNORE_CASE)
                val dashSuffixPattern = Regex("""\s*[-–—]\s*($joinedTags)\s*$""", RegexOption.IGNORE_CASE)
                result = result
                    .replace(bracketPattern, " ")
                    .replace(dashSuffixPattern, "")
            }
            result = result.trim().trimEnd('.').trim()
        }

        if (preferences.getBoolean(FIX_LEET_PREF, true)) {
            result = result.fixLeetspeak()
        }

        return when (preferences.getString(CASE_MODE_PREF, "title")) {
            "title" -> result.toSpanishTitleCase()
            "sentence" -> result.lowercase(Locale.forLanguageTag("es"))
                .replaceFirstChar { it.titlecase(Locale.forLanguageTag("es")) }
            else -> result
        }
    }

    private fun String.fixLeetspeak(): String {
        val replacements = mapOf('0' to 'o', '1' to 'i', '3' to 'e', '4' to 'a', '5' to 's', '7' to 't')
        return replace(Regex("""\b[\p{L}\d]+\b""")) { match ->
            val word = match.value
            if (word.any { it.isLetter() } && word.any { it.isDigit() }) {
                word.map { replacements[it] ?: it }.joinToString("")
            } else {
                word
            }
        }
    }

    private fun String.toSpanishTitleCase(): String {
        val locale = Locale.forLanguageTag("es")
        val minorWords = setOf("a", "ante", "bajo", "con", "contra", "de", "del", "desde", "el", "en", "entre", "hacia", "hasta", "la", "las", "lo", "los", "o", "para", "por", "según", "sin", "sobre", "tras", "u", "un", "una", "unas", "unos", "y")
        return this.lowercase(locale)
            .split(Regex("""\s+"""))
            .mapIndexed { index, word ->
                if (index == 0 || word !in minorWords) {
                    word.replaceFirstChar { it.titlecase(locale) }
                } else {
                    word
                }
            }
            .joinToString(" ")
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_SHOW_LOCKED
            title = "Mostrar capítulos bloqueados"
            summary = "Muestra con 🔒 los capítulos VIP de acceso anticipado."
            setDefaultValue(false)
        }.also(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = CLEAN_ENABLED_PREF
            title = "Limpiar etiquetas de los títulos"
            summary = "Elimina textos entre paréntesis o corchetes y puntos finales"
            setDefaultValue(true)
        }.also(screen::addPreference)

        EditTextPreference(screen.context).apply {
            key = CLEAN_TAGS_PREF
            title = "Etiquetas a eliminar"
            summary = "Sepáralas por comas (ej. Sin Censura, historia corta)"
            setDefaultValue(DEFAULT_TAGS)
        }.also(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = FIX_LEET_PREF
            title = "Corregir números por letras"
            summary = "Convierte palabras censuradas como POLICI4S en Policias"
            setDefaultValue(true)
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = CASE_MODE_PREF
            title = "Formato de mayúsculas"
            entries = arrayOf("Sin cambios", "Tipo Título (El Juego del Lobo)", "Tipo Oración (El juego del lobo)")
            entryValues = arrayOf("none", "title", "sentence")
            summary = "%s"
            setDefaultValue("sentence")
        }.also(screen::addPreference)

        EditTextPreference(screen.context).apply {
            key = PREF_SOLVER_URL
            title = "URL del Solver Turnstile"
            summary = "Endpoint HTTP local para resolver Turnstile (vacío = nativo)"
            setDefaultValue(DEFAULT_SOLVER_URL)
        }.also(screen::addPreference)
    }

    private companion object {
        const val PER_PAGE = 24
        const val CHAPTERS_PER_PAGE = 5000
        const val PREF_MV_CLIENT = "pref_mv_header"
        const val PREF_SITEKEY = "pref_mv_sitekey"
        const val DEFAULT_SITEKEY = "0x4AAAAAAG3zWUqUIcQtYn2x"
        const val TOKEN_PATH = "/api/mv/token"
        const val TOKEN_HEADER = "x-mv-token"
        const val CF_HEADER = "x-mv-cf"
        val DEFAULT_TOKEN_TTL = 5.minutes
        val RESCAN_COOLDOWN = 2.minutes
        val SITEKEY_REGEX = Regex("""sitekey\s*:\s*[`"']?(0x[A-Za-z0-9_-]{10,})[`"']?""")
        val SPREAD_REGEX = Regex("""\.\.\.([\w$]+)\(\)\s*,\s*["'`]x-mv-cf["'`]""")
        const val MAX_SCRIPTS = 25
        const val PREF_SHOW_LOCKED = "pref_show_locked"
        val UNLOCK_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm", Locale.ROOT)

        private const val CLEAN_ENABLED_PREF = "clean_title_enabled"
        private const val CLEAN_TAGS_PREF = "clean_title_tags"
        private const val FIX_LEET_PREF = "fix_leetspeak_enabled"
        private const val CASE_MODE_PREF = "title_case_mode"
        private const val DEFAULT_TAGS = "Sin Censura, historia corta, Novela, Full Color, continuación"

        private const val PREF_SOLVER_URL = "turnstile_solver_url"
        private const val DEFAULT_SOLVER_URL = "http://192.168.1.190:8192/turnstile"
    }
}
