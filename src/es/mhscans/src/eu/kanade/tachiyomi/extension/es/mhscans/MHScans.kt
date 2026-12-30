package eu.kanade.tachiyomi.extension.es.mhscans

import android.content.SharedPreferences
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.KeiSource
import keiyoushi.source.model.MangasPage
import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.SMangaUpdate
import keiyoushi.utils.asJsoup
import keiyoushi.utils.attrOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonElement
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.time.Duration.Companion.seconds

@Source
abstract class MHScans :
    KeiSource(),
    ConfigurableSource {

    override fun OkHttpClient.Builder.configureClient() = rateLimit(2, 3.seconds) {
        it.host == baseUrl.toHttpUrl().host && !it.encodedPath.startsWith("/uploads/")
    }

    override suspend fun getPopularMangaList(page: Int): MangasPage = getSearchMangaList(page, "", FilterList(SortFilter("views")))

    override suspend fun getLatestMangaList(page: Int): MangasPage = getSearchMangaList(page, "", FilterList(SortFilter("updated")))

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val libraryUrl = "$baseUrl/library".toHttpUrl().newBuilder().apply {
            if (query.isNotBlank()) addQueryParameter("q", query)
            filters.filterIsInstance<SelectFilter>().forEach { filter ->
                filter.selected.takeIf(String::isNotEmpty)?.let { addQueryParameter(filter.param, it) }
            }
            addQueryParameter("page", page.toString())
        }.build()
        val document = client.get(libraryUrl, Fetch.DOCUMENT).asJsoup()

        val mangas = document.select("div.lib-grid > a[href^=/comics/]")
            // novel chapters are text without images, so they always end up as "No pages found"
            .filterNot { it.selectFirst("div.comic-cover ~ span")?.text() == "Novel" }
            .map { element ->
                SManga.create().apply {
                    url = element.absUrl("href").toHttpUrl().pathSegments[1]
                    title = element.selectFirst("p")!!.text().cleanTitle()
                    thumbnailUrl = element.selectFirst("img")?.absUrl("src")
                }
            }
        val hasNextPage = document.selectFirst("nav.lib-pagination a[aria-label=Siguiente]") != null
        return MangasPage(mangas, hasNextPage)
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.host != baseUrl.toHttpUrl().host || url.pathSegments[0] != "comics") return null
        val slug = url.pathSegments.getOrNull(1)?.takeIf(String::isNotEmpty) ?: return null
        return fetchDetails(SManga.create().apply { this.url = slug })
    }

    override fun getMangaUrl(manga: SManga): String = "$baseUrl/comics/${manga.url}"

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate = SMangaUpdate(
        manga = { if (fetchDetails) fetchDetails(manga) else manga },
        chapters = { if (fetchChapters) fetchChapters(manga) else chapters },
    )

    private suspend fun fetchDetails(manga: SManga): SManga {
        val document = client.get(getMangaUrl(manga), Fetch.DOCUMENT).asJsoup()
        val credits = mutableMapOf<String, String>()
        document.select(".comic-credit-box").forEach { box ->
            val label = box.selectFirst(".comic-credit-box__label")?.text().orEmpty().lowercase()
            val value = box.selectFirst(".comic-credit-box__val")?.text().orEmpty()
            if (value.isNotBlank() && value != "—") credits.getOrPut(label) { value }
        }
        return SManga(
            url = manga.url,
            title = (document.selectFirst(".comic-hero-v2__titlebar h1") ?: document.selectFirst("h1"))
                ?.text()?.cleanTitle() ?: manga.title,
            thumbnailUrl = document.selectFirst(".comic-hero-v2__left img.comic-cover__img")?.absUrl("src"),
            author = credits["autor"],
            artist = credits["artista"],
            description = document.selectFirst("#comic-description")?.text(),
            genres = document.select(".comic-chip-row-box--genres .comic-chip, .comic-chip-row-box--tags .comic-chip")
                .map { it.text() }
                .filter(String::isNotBlank)
                .distinct(),
            status = when (document.selectFirst(".comic-meta__status")?.text()?.lowercase()) {
                "en emisión" -> SManga.Status.ONGOING
                "completado" -> SManga.Status.COMPLETED
                "en hiato" -> SManga.Status.ON_HIATUS
                "cancelado", "cancelled" -> SManga.Status.CANCELLED
                else -> SManga.Status.UNKNOWN
            },
            initialized = true,
        )
    }

    private suspend fun fetchChapters(manga: SManga): List<SChapter> = coroutineScope {
        val fetch = Fetch.XHR.from(getMangaUrl(manga))
        val response = client.get("${getMangaUrl(manga)}/chapters?page=1", fetch)
        val totalPages = response.header("X-Pages")?.toIntOrNull() ?: 1
        val firstPage = parseChapters(response.asJsoup())

        firstPage + (2..totalPages).map { page ->
            async { parseChapters(client.get("${getMangaUrl(manga)}/chapters?page=$page", fetch).asJsoup()) }
        }.awaitAll().flatten()
    }

    // paid chapters link to /auth/login without a chapter id until they're bought
    private fun parseChapters(document: Document): List<SChapter> = document.select("a[href^=/leer/][data-chapter-num]").map { element ->
        SChapter(
            url = element.absUrl("href").toHttpUrl().pathSegments[1],
            name = element.attr("data-chapter-label"),
            number = element.attr("data-chapter-num").toDoubleOrNull() ?: Double.NaN,
            dateUpload = element.selectFirst("[data-cl-title] + div > span")?.text().parseChapterDate(),
        )
    }

    private fun String?.parseChapterDate(): Long {
        val clean = this?.lowercase()?.trim() ?: return 0L
        MONTH_FIRST_DATE.find(clean)?.destructured?.let { (month, day, year) ->
            val m = MONTH_NAMES[month.take(3)] ?: return 0L
            return LocalDate.of(year.toInt(), m, day.toInt()).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        }
        ABSOLUTE_DATE.find(clean)?.destructured?.let { (day, month, year) ->
            val m = MONTH_NAMES[month.take(3)] ?: return 0L
            return LocalDate.of(year.toInt(), m, day.toInt()).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        }
        val (qty, unit) = RELATIVE_DATE.find(clean)?.destructured ?: return 0L
        return ZonedDateTime.now().minus(qty.toLong(), unit.toChronoUnit()).toInstant().toEpochMilli()
    }

    override fun getChapterUrl(chapter: SChapter): String = "$baseUrl/leer/${chapter.url}"

    override suspend fun getPageList(chapter: SChapter): List<Page> = client.get(getChapterUrl(chapter), Fetch.DOCUMENT).asJsoup()
        .select("img.page-img")
        .mapIndexed { index, img -> Page(index, imageUrl = img.attrOrNull("abs:data-src") ?: img.absUrl("src")) }

    override val supportsFilterFetching = true

    override suspend fun fetchFilterData(): JsonElement = client.get("$baseUrl/library", Fetch.DOCUMENT).asJsoup()
        .select("a.dd-opt[href*=genre=]")
        .mapNotNull { it.absUrl("href").toHttpUrl().queryParameter("genre") }
        .distinct()
        .toJsonElement()

    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        buildList {
            add(SortFilter())
            add(TypeFilter())
            add(StatusFilter())
            data?.parseAs<List<String>>()?.let { add(GenreFilter(it)) }
        },
    )

    private val preferences: SharedPreferences by getPreferencesLazy()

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

    private fun String.toChronoUnit(): ChronoUnit = when {
        startsWith("min") -> ChronoUnit.MINUTES
        startsWith("h") -> ChronoUnit.HOURS
        startsWith("d") -> ChronoUnit.DAYS
        startsWith("sem") -> ChronoUnit.WEEKS
        startsWith("mes") -> ChronoUnit.MONTHS
        startsWith("a") -> ChronoUnit.YEARS
        else -> ChronoUnit.SECONDS
    }

    companion object {
        private val RELATIVE_DATE = Regex("""hace\s+(\d+)\s+(\p{L}+)""")
        private val ABSOLUTE_DATE = Regex("""(\d{1,2})\s+(?:de\s+)?([a-z]+)\.?\s+(?:de\s+)?(\d{4})""")
        private val MONTH_FIRST_DATE = Regex("""([a-z]{3,})\.?\s+(\d{1,2}),?\s+(\d{4})""")
        private val MONTH_NAMES = mapOf(
            "ene" to 1, "jan" to 1, "feb" to 2, "mar" to 3, "abr" to 4, "apr" to 4,
            "may" to 5, "jun" to 6, "jul" to 7, "ago" to 8, "aug" to 8,
            "sep" to 9, "oct" to 10, "nov" to 11, "dic" to 12, "dec" to 12,
        )

        private const val CLEAN_ENABLED_PREF = "clean_title_enabled"
        private const val CLEAN_TAGS_PREF = "clean_title_tags"
        private const val FIX_LEET_PREF = "fix_leetspeak_enabled"
        private const val CASE_MODE_PREF = "title_case_mode"
        private const val DEFAULT_TAGS = "Sin Censura, historia corta"
    }
}
