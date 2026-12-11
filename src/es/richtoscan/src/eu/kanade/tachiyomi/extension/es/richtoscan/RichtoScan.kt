package eu.kanade.tachiyomi.extension.es.richtoscan

import eu.kanade.tachiyomi.multisrc.madara.Madara
import keiyoushi.annotation.Source
import keiyoushi.network.rateLimit
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.util.Locale
import kotlin.time.Duration.Companion.seconds

@Source
abstract class RichtoScan : Madara() {

    override val chapterDateFormat: DateTimeFormatter = DateTimeFormatterBuilder()
        .parseCaseInsensitive()
        .appendPattern("MMMM d, yyyy")
        .toFormatter(Locale.forLanguageTag("es"))

    override fun OkHttpClient.Builder.configureClient() = apply {
        rateLimit(2, 1.seconds)
    }

    override fun chapterListSelector() = "li.wp-manga-chapter:not(.premium-block)"

    override fun chapterFromElement(element: Element, mangaPath: String): SChapter? = super.chapterFromElement(element, mangaPath)?.apply {
        val dateText = element.selectFirst("span.chapter-release-date")?.text()?.trim()
        if (!dateText.isNullOrBlank()) {
            runCatching {
                val parsedDate = LocalDate.parse(dateText, chapterDateFormat)
                dateUpload = parsedDate.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
            }
        }
    }

    private val statusRegex = Regex(
        """(?:\s*[\(\[]\s*(?:FINALIZADO|COMPLETO|COMPLETADO|EN EMISI[OÓ]N|PAUSADO|CANCELADO)\s*[\)\]]|\s+(?:FINALIZADO|COMPLETO|COMPLETADO|EN EMISI[OÓ]N|PAUSADO|CANCELADO))\s*$""",
        RegexOption.IGNORE_CASE,
    )
    private val leetWordRegex = Regex("""\b(?=[A-Za-z0-9]*[A-Za-z])(?=[A-Za-z0-9]*[0-9])[A-Za-z0-9]+\b""")
    private val standaloneFourRegex = Regex("""(?<=[A-Za-z]\s)4(?=\s[A-Za-z])""")

    private val leetMap = mapOf(
        '4' to 'A',
        '3' to 'E',
        '1' to 'I',
        '0' to 'O',
        '5' to 'S',
        '7' to 'T',
        '8' to 'B',
        '2' to 'Z',
    )

    private fun String.cleanLeetTitle(): String {
        val sinEstado = statusRegex.replace(this, "").trim()
        val conPreposicion = standaloneFourRegex.replace(sinEstado, "A")
        return leetWordRegex.replace(conPreposicion) { match ->
            match.value.map { char -> leetMap[char] ?: char }.joinToString("")
        }
    }

    override fun archiveManga(element: Element, id: String): SManga? = super.archiveManga(element, id)?.apply { title = title.cleanLeetTitle() }

    override fun parseSearchCards(document: Document): List<SearchCard> = super.parseSearchCards(document).map { card ->
        SearchCard(card.title.cleanLeetTitle(), card.path, card.thumbnail)
    }

    override fun parseDetails(document: Document, id: String, preserveUrl: String?): SManga = super.parseDetails(document, id, preserveUrl).apply { title = title.cleanLeetTitle() }
}
