import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "MangaToon (Limited)"
    versionCode = 5
    contentWarning = ContentWarning.SAFE

    listOf("en", "es").forEach {
        source {
            lang = it
            baseUrl = when (it) {
                "fr", "de", "it", "ar" -> "https://$it.mangatoon.mobi"
                else -> "https://mangatoon.mobi"
            }
        }
    }

    deeplink {
        host("mangatoon.mobi")
        host("fr.mangatoon.mobi")
        host("de.mangatoon.mobi")
        host("it.mangatoon.mobi")
        host("ar.mangatoon.mobi")
        host("h5.mangatoon.mobi")
        host("mangatooncom.vn")
        path("/..*")
    }
}
