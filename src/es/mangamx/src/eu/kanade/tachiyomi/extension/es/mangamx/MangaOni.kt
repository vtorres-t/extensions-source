package eu.kanade.tachiyomi.extension.es.mangamx

import android.content.SharedPreferences
import android.net.Uri
import android.util.Base64
import androidx.preference.CheckBoxPreference
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.model.Filter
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
import keiyoushi.utils.tryParseDateTime
import kotlinx.serialization.json.JsonElement
import java.nio.charset.Charset
import java.time.format.DateTimeFormatter
import java.util.Locale

@Source
abstract class MangaOni :
    KeiSource(),
    ConfigurableSource {

    private val preferences: SharedPreferences by getPreferencesLazy()

    private val dateFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.US)

    override suspend fun getPopularMangaList(page: Int): MangasPage {
        val document = client.get(
            "$baseUrl/directorio?genero=false&estado=false&filtro=visitas&tipo=false&adulto=${if (hideNSFWContent()) "0" else "false"}&orden=desc&p=$page",
            Fetch.DOCUMENT,
        ).asJsoup()

        val mangas = document.select("#article-div a").map { element ->
            SManga.create().apply {
                setUrlWithoutDomain(element.attr("abs:href"))
                thumbnailUrl = element.select("img").attr("abs:data-src")
                title = element.select("div:eq(1)").text().cleanTitle()
            }
        }

        val hasNextPage = document.selectFirst("ul.pagination a[rel=next]") != null

        return MangasPage(mangas, hasNextPage)
    }

    override suspend fun getLatestMangaList(page: Int): MangasPage {
        val document = client.get("$baseUrl/recientes?p=$page", Fetch.DOCUMENT).asJsoup()

        val mangas = document.select("div._1bJU3").map { element ->
            SManga.create().apply {
                thumbnailUrl = element.select("img").attr("abs:data-src")
                element.selectFirst("a[data-test=latest-update-name]")?.also {
                    title = it.text().cleanTitle()
                    setUrlWithoutDomain(it.attr("abs:href"))
                }
            }
        }

        val hasNextPage = document.selectFirst("ul.pagination a[rel=next]") != null

        return MangasPage(mangas, hasNextPage)
    }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val uri = Uri.parse("$baseUrl/${if (query.isNotBlank()) "buscar" else "directorio"}").buildUpon()

        if (query.isNotBlank()) {
            uri.appendQueryParameter("q", query)
        } else {
            val adultContent = filters.firstInstanceOrNull<AdultContentFilter>()?.toUriPart()
                ?: if (hideNSFWContent()) "0" else "false"
            uri.appendQueryParameter("adulto", adultContent)

            filters.firstInstanceOrNull<StatusFilter>()?.let { uri.appendQueryParameter("estado", it.toUriPart()) }
            filters.firstInstanceOrNull<TypeFilter>()?.let { uri.appendQueryParameter("tipo", it.toUriPart()) }
            filters.firstInstanceOrNull<GenreFilter>()?.let { uri.appendQueryParameter("genero", it.toUriPart()) }
            filters.firstInstanceOrNull<SortBy>()?.let {
                uri.appendQueryParameter("filtro", it.toUriPart())
                uri.appendQueryParameter("orden", if (it.state?.ascending == true) "asc" else "desc")
            }
        }
        uri.appendQueryParameter("p", page.toString())

        val document = client.get(uri.toString(), Fetch.DOCUMENT).asJsoup()

        val mangas = if (document.location().startsWith("$baseUrl/directorio")) {
            document.select("#article-div a").map { element ->
                SManga.create().apply {
                    setUrlWithoutDomain(element.attr("abs:href"))
                    thumbnailUrl = element.select("img").attr("abs:data-src")
                    title = element.select("div:eq(1)").text().cleanTitle()
                }
            }
        } else {
            document.select("#article-div > div").map { element ->
                SManga.create().apply {
                    thumbnailUrl = element.select("img").attr("abs:src")
                    title = (
                        element.select("a").firstOrNull { it.text().isNotBlank() }?.text()
                            ?: throw Exception("Title not found")
                        ).cleanTitle()
                    element.selectFirst("a")?.also {
                        setUrlWithoutDomain(it.attr("abs:href"))
                    }
                }
            }
        }

        val hasNextPage = document.selectFirst("ul.pagination a[rel=next]") != null

        return MangasPage(mangas, hasNextPage)
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val document = client.get(getMangaUrl(manga), Fetch.DOCUMENT).asJsoup()

        val details = manga.apply {
            title = (document.selectFirst("h1")?.text() ?: throw Exception("Title not found")).cleanTitle()
            thumbnailUrl = document.select("img[src*=cover]").attr("abs:src")
            description = document.select("div#sinopsis").lastOrNull()?.ownText()
            author = document.select("div#info-i").text().let {
                if (it.contains("Autor", true)) {
                    it.substringAfter("Autor:").substringBefore("Fecha:").trim()
                } else {
                    "N/A"
                }
            }
            artist = author
            genres = document.select("div#categ a").map { it.text() }
            status = when (document.selectFirst("strong:contains(Estado) + span")?.text()) {
                "En desarrollo" -> SManga.Status.ONGOING
                "Finalizado" -> SManga.Status.COMPLETED
                else -> SManga.Status.UNKNOWN
            }
        }

        val chapterList = document.select("div#c_list a").map { element ->
            SChapter.create().apply {
                name = element.text()
                setUrlWithoutDomain(element.attr("abs:href"))
                chapterNumber = element.select("span").attr("data-num").toFloatOrNull() ?: -1f
                dateUpload = dateFormat.tryParseDateTime(element.select("span").attr("datetime"))
            }
        }

        return SMangaUpdate(details, chapterList)
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val document = client.get(getChapterUrl(chapter), Fetch.DOCUMENT).asJsoup()

        val encoded = document.selectFirst("script:containsData(unicap)")
            ?.data()?.substringAfter("'")?.substringBefore("'")
            ?: throw Exception("unicap not found")
        val drop = encoded.length % 4
        val decoded = Base64.decode(encoded.dropLast(drop), Base64.DEFAULT).toString(Charset.defaultCharset())
        val path = decoded.substringBefore("||")

        return decoded.substringAfter("[").substringBefore("]").split(",").mapIndexed { i, file ->
            Page(i, imageUrl = path + file.removeSurrounding("\""))
        }
    }

    override fun getFilterList(data: JsonElement?): FilterList {
        val filterList = mutableListOf(
            Filter.Header("NOTA: Se ignoran si se usa el buscador"),
            Filter.Separator(),
            SortBy(),
            StatusFilter(),
            TypeFilter(),
            GenreFilter(),
        )

        if (!hideNSFWContent()) {
            filterList.add(AdultContentFilter())
        }
        return FilterList(filterList)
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
        val minorWords = setOf(
            "a", "ante", "bajo", "con", "contra", "de", "del", "desde", "el",
            "en", "entre", "hacia", "hasta", "la", "las", "lo", "los", "o",
            "para", "por", "según", "sin", "sobre", "tras", "u", "un", "una",
            "unas", "unos", "y",
        )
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
        CheckBoxPreference(screen.context).apply {
            key = CONTENT_PREF
            title = CONTENT_PREF_TITLE
            summary = CONTENT_PREF_SUMMARY
            setDefaultValue(CONTENT_PREF_DEFAULT_VALUE)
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

    private fun hideNSFWContent(): Boolean = preferences.getBoolean(CONTENT_PREF, CONTENT_PREF_DEFAULT_VALUE)

    companion object {
        private const val CONTENT_PREF = "showNSFWContent"
        private const val CONTENT_PREF_TITLE = "Ocultar contenido +18"
        private const val CONTENT_PREF_SUMMARY = "Ocultar el contenido erótico en mangas populares y filtros, no funciona en los mangas recientes ni búsquedas textuales."
        private const val CONTENT_PREF_DEFAULT_VALUE = false

        private const val CLEAN_ENABLED_PREF = "clean_title_enabled"
        private const val CLEAN_TAGS_PREF = "clean_title_tags"
        private const val FIX_LEET_PREF = "fix_leetspeak_enabled"
        private const val CASE_MODE_PREF = "title_case_mode"
        private const val DEFAULT_TAGS = "Sin Censura, historia corta, Novela, Full Color, One Shot, A Color, Serie, Manga, WebComic, Cortos, Color, WEB, Serializacion, Fan Colored"
    }
}
