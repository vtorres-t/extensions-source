import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "BarManga"
    versionCode = 13
    contentWarning = ContentWarning.MIXED
    theme = "madara"

    source {
        lang = "es"
        baseUrl = "https://archiviumbar.com"
    }
}
