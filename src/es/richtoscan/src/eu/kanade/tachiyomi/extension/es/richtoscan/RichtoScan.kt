package eu.kanade.tachiyomi.extension.es.richtoscan

import eu.kanade.tachiyomi.multisrc.madara.Madara
import eu.kanade.tachiyomi.source.model.SChapter
import keiyoushi.annotation.Source
import keiyoushi.network.rateLimit
import okhttp3.OkHttpClient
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
                date_upload = parsedDate.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
            }
        }
    }
}
