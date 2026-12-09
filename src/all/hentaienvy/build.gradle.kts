import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "HentaiEnvy"
    versionCode = 1
    contentWarning = ContentWarning.NSFW
    theme = "galleryadults"

    listOf("en", "es", "all").forEach { language ->
        source {
            lang = language
            baseUrl = "https://hentaienvy.com"
        }
    }
}
