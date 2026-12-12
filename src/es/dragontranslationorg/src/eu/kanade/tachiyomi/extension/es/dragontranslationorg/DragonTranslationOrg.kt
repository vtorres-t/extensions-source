package eu.kanade.tachiyomi.extension.es.dragontranslationorg

import android.content.SharedPreferences
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.multisrc.madara.Madara
import eu.kanade.tachiyomi.source.ConfigurableSource
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.model.MangasPage
import keiyoushi.source.model.SChapter
import keiyoushi.utils.asJsoup
import keiyoushi.utils.attrOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.time.format.DateTimeFormatter
import java.util.Locale

@Source
abstract class DragonTranslationOrg :
    Madara(),
    ConfigurableSource {

    override val supportsPostId = false
    override val chapterDateFormat = DateTimeFormatter.ofPattern("MMMM d, yyyy", Locale.forLanguageTag("es"))

    override fun OkHttpClient.Builder.configureClient() = rateLimit(3)

    override suspend fun getLatestMangaList(page: Int): MangasPage {
        val url = "$baseUrl/$mangaSubString/".toHttpUrl().newBuilder().apply {
            if (page > 1) addPathSegments("page/$page/")
            addQueryParameter("m_orderby", "latest")
        }.build()
        val document = client.get(url, Fetch.DOCUMENT).asJsoup()
        return MangasPage(parseArchive(document), document.selectFirst("a.nextpostslink") != null)
    }

    // The site hashes its theme classes, so these use WordPress classes, structure and labels
    override val filterGenresSelector = "body"
    override fun archiveSelector() = "a:has(img.wp-post-image)"
    override val archiveUrlSelector = "a"

    override val mangaDetailsSelectorTitle = ".type-wp-manga h1"
    override val mangaDetailsSelectorStatus = "span:matchesOwn(^Estado$) + span"
    override val mangaDetailsSelectorDescription = "div:has(> p):has(+ button)"
    override val mangaDetailsSelectorThumbnail = "img.wp-post-image"
    override val mangaDetailsSelectorGenre = "div > a[href*=/manga-genre/]"
    override val seriesTypeSelector = "h1 span"
    override val altNameSelector = "span:matchesOwn(^Alternativo$) + span"

    override val pageListParseSelector = "img.wp-manga-chapter-img"

    override fun archiveManga(element: Element, id: String) = super.archiveManga(element, id)?.apply {
        element.attrOrNull("title")?.let { title = it.cleanTitle() }
    }

    override fun parseDetails(document: Document, id: String, preserveUrl: String?) = super.parseDetails(document, id, preserveUrl).apply {
        title = title.cleanTitle()
    }

    override fun parseSearchCards(document: Document) = super.parseSearchCards(document).map { card ->
        SearchCard(card.title.cleanTitle(), card.path, card.thumbnail)
    }

    override fun getChapterUrl(chapter: SChapter) = "$baseUrl${chapter.url}"

    override suspend fun fetchChapters(
        mangaPath: String,
        id: String,
        mangaPage: Document?,
    ) = mangaPage!!.selectFirst("script[type=application/json]:containsData(mangaId)")!!.data()
        .parseAs<ChapterListDto>().items.map { chapterDto ->
            SChapter.create().apply {
                setUrlWithoutDomain(chapterDto.url)
                name = chapterDto.name
                dateUpload = parseChapterDate(chapterDto.ago)
            }
        }

    private val preferences: SharedPreferences by getPreferencesLazy()

    private fun String.cleanTitle(): String {
        var result = this

        if (preferences.getBoolean(CLEAN_ENABLED_PREF, true)) {
            val tags = preferences.getString(CLEAN_TAGS_PREF, DEFAULT_TAGS)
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
        // Solo actúa en palabras que mezclan letras y números (ej. POLICI4S), ignorando números puros (ej. 100)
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

    companion object {
        private const val CLEAN_ENABLED_PREF = "clean_title_enabled"
        private const val CLEAN_TAGS_PREF = "clean_title_tags"
        private const val FIX_LEET_PREF = "fix_leetspeak_enabled"
        private const val CASE_MODE_PREF = "title_case_mode"
        private const val DEFAULT_TAGS = "Sin Censura, historia corta, honeytoons, "
    }
}
