import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "NamiComi"
    versionCode = 3
    contentWarning = ContentWarning.SAFE

    listOf(
        "en",
        "es-419",
        "es",
    ).forEach {
        source {
            lang = it
            baseUrl = "https://namicomi.com"
        }
    }

    deeplink {
        path("/.*/title/..*")
    }
}
