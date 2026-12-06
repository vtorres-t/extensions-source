package eu.kanade.tachiyomi.extension.es.taurusfansub

import android.content.SharedPreferences
import android.widget.Toast
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.multisrc.madara.Madara
import eu.kanade.tachiyomi.source.ConfigurableSource
<<<<<<< HEAD
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
=======
>>>>>>> upstream/main
import keiyoushi.annotation.Source
import keiyoushi.network.rateLimit
import keiyoushi.source.model.SChapter
import keiyoushi.utils.getPreferences
import okhttp3.OkHttpClient
import org.jsoup.nodes.Element
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.time.Duration.Companion.seconds

@Source
abstract class TaurusFansub :
    Madara(),
    ConfigurableSource {
    override val supportsPostId = false
    override val chapterDateFormat = DateTimeFormatter.ofPattern("dd/MM/yyyy", Locale.ROOT)

    override fun OkHttpClient.Builder.configureClient() = rateLimit(2, 1.seconds)

    override val chapterMode = ChapterMode.MangaAjax

    override val mangaDetailsSelectorTitle = "h1.post-title"
    override val mangaDetailsSelectorStatus = "div.manga-status span:last-child"
    override val mangaDetailsSelectorDescription = "div.summary__content p"

    private val preferences: SharedPreferences by lazy { getPreferences() }

    override fun archiveManga(element: Element, id: String): SManga? {
        val manga = super.archiveManga(element, id) ?: return null

        val imageElement = element.selectFirst("img.wp-post-image")
            ?: element.selectFirst(".manga__thumb_item img")
            ?: element.selectFirst("img.img-responsive")
            ?: element.selectFirst("img")

        val imageUrl = imageElement?.attr("abs:src")?.takeIf { it.isNotBlank() }
            ?: imageElement?.attr("abs:data-src")
            ?: imageElement?.attr("abs:data-lazy-src")

        if (!imageUrl.isNullOrBlank()) {
            manga.thumbnail_url = imageUrl
        }

        return manga
    }
    override fun chapterListSelector(): String {
        val base = super.chapterListSelector()
        return if (preferences.removePremium) "$base:not(.scheduled)" else base
    }

    override fun chapterFromElement(element: Element, mangaPath: String): SChapter? {
        val url = element.selectFirst(chapterUrlSelector)?.attr("abs:href")?.takeIf(String::isNotBlank)
            ?: return null
        if (!url.startsWith("http", ignoreCase = true)) return null
        return super.chapterFromElement(element, mangaPath)
    }

    override val filterGenresSelector = ".manga-genres"

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        SwitchPreferenceCompat(screen.context).apply {
            key = REMOVE_PREMIUM_CHAPTERS
            title = "Filtrar capítulos de pago"
            summary = "Oculta automáticamente los capítulos que requieren pago."
            setDefaultValue(REMOVE_PREMIUM_CHAPTERS_DEFAULT)
            setOnPreferenceChangeListener { _, _ ->
                Toast.makeText(screen.context, "Para aplicar los cambios, actualiza la lista de capítulos", Toast.LENGTH_LONG).show()
                true
            }
        }.also { screen.addPreference(it) }
    }

    private val SharedPreferences.removePremium
        get() = getBoolean(REMOVE_PREMIUM_CHAPTERS, REMOVE_PREMIUM_CHAPTERS_DEFAULT)

    companion object {
        private const val REMOVE_PREMIUM_CHAPTERS = "removePremiumChapters"
        private const val REMOVE_PREMIUM_CHAPTERS_DEFAULT = true
    }
}
