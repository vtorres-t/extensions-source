package eu.kanade.tachiyomi.extension.es.mangacrab

import android.annotation.SuppressLint
import android.app.Application
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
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
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.long
import keiyoushi.utils.parseAs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import uy.kohesive.injekt.injectLazy
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.coroutines.resume

@Source
abstract class MangaCrab :
    KeiSource(),
    ConfigurableSource {

    private val preferences by getPreferencesLazy()

    private val context: Application by injectLazy()

    private val apiUrl get() = "$baseUrl/api/mv"

    private val mvClientMutex = Mutex()

    @Volatile
    private var sessionAuth: Pair<String, String>? = null

    @Volatile
    private var tokenExpiryMs: Long = 0L

    private suspend fun apiGet(url: HttpUrl): Response {
        val auth = resolveViaWebView(false)
        var res = try {
            client.get(url, apiHeaders(auth), Fetch.XHR)
        } catch (e: HttpException) {
            if (e.code != 403) throw e
            val next = resolveViaWebView(true)
            if (next == auth) throw e
            client.get(url, apiHeaders(next), Fetch.XHR)
        }

        val contentType = res.header("Content-Type").orEmpty()
        if (contentType.contains("text/html", ignoreCase = true) || res.peekBody(16).string().trimStart().startsWith("<")) {
            res.close()
            val refreshed = resolveViaWebView(true)
            res = client.get(url, apiHeaders(refreshed), Fetch.XHR)
        }

        return res
    }

    private fun apiHeaders(auth: Pair<String, String>): Headers = headersBuilder()
        .set(auth.first.substringBefore(':').trim(), auth.first.substringAfter(':').trim())
        .set("x-mv-token", auth.second)
        .set("Accept", "application/json, text/plain, */*")
        .set("Referer", "$baseUrl/")
        .set("Origin", baseUrl)
        .build()

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun resolveViaWebView(forceRefresh: Boolean = false): Pair<String, String> = mvClientMutex.withLock {
        if (!forceRefresh && sessionAuth != null && System.currentTimeMillis() < tokenExpiryMs) {
            return sessionAuth!!
        }

        val captured = withTimeoutOrNull(25_000L) {
            withContext(Dispatchers.Main) {
                suspendCancellableCoroutine<Pair<String, String>?> { cont ->
                    val webView = WebView(context)
                    var finished = false

                    fun finish(result: Pair<String, String>?) {
                        if (finished) return
                        finished = true
                        webView.stopLoading()
                        webView.destroy()
                        if (cont.isActive) cont.resume(result)
                    }

                    webView.settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        userAgentString = headers["User-Agent"]
                    }

                    webView.addJavascriptInterface(
                        object {
                            @JavascriptInterface
                            fun onHeadersCaptured(dynKey: String, dynVal: String, mvToken: String) {
                                Handler(Looper.getMainLooper()).post {
                                    finish("$dynKey:$dynVal" to mvToken)
                                }
                            }
                        },
                        "AndroidBridge",
                    )

                    val hookScript = """
                        (function() {
                            const origFetch = window.fetch;
                            window.fetch = async function(input, init) {
                                try {
                                    const url = typeof input === 'string' ? input : (input && input.url) || '';
                                    const hdrs = (init && init.headers) || (input && input.headers);
                                    if (url.includes('/api/mv/') && hdrs) {
                                        const entries = hdrs instanceof Headers ? Array.from(hdrs.entries()) : Object.entries(hdrs);
                                        let dynK = '', dynV = '', tok = '';
                                        for (const [k, v] of entries) {
                                            const lk = k.toLowerCase();
                                            if (lk === 'x-mv-token') tok = v;
                                            else if (/^[a-z0-9]{8,14}-[a-z]{3,6}$/.test(lk)) { dynK = lk; dynV = v; }
                                        }
                                        if (dynK && dynV && tok && window.AndroidBridge) {
                                            window.AndroidBridge.onHeadersCaptured(dynK, dynV, tok);
                                        }
                                    }
                                } catch (e) {}
                                return origFetch.apply(this, arguments);
                            };
                        })();
                    """.trimIndent()

                    webView.webViewClient = object : WebViewClient() {
                        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                            view?.evaluateJavascript(hookScript, null)
                        }
                    }

                    cont.invokeOnCancellation {
                        Handler(Looper.getMainLooper()).post {
                            if (!finished) {
                                finished = true
                                webView.stopLoading()
                                webView.destroy()
                            }
                        }
                    }

                    webView.loadUrl(baseUrl, headers.toMap())
                }
            }
        } ?: throw Exception("No se pudo obtener el token de sesión (Turnstile / WebView timeout)")

        sessionAuth = captured
        tokenExpiryMs = System.currentTimeMillis() + 30 * 60 * 1000L
        return captured
    }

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
    }

    private companion object {
        const val PER_PAGE = 24
        const val CHAPTERS_PER_PAGE = 5000
        const val PREF_SHOW_LOCKED = "pref_show_locked"
        val UNLOCK_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm", Locale.ROOT)

        private const val CLEAN_ENABLED_PREF = "clean_title_enabled"
        private const val CLEAN_TAGS_PREF = "clean_title_tags"
        private const val FIX_LEET_PREF = "fix_leetspeak_enabled"
        private const val CASE_MODE_PREF = "title_case_mode"
        private const val DEFAULT_TAGS = "Sin Censura, historia corta, Novela, Full Color, continuación"
    }
}
