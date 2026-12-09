import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Manhuarm"
    versionCode = 1
    contentWarning = ContentWarning.MIXED
    theme = "manhuarm"

    listOf("en", "es").forEach {
        source {
            lang = it
            baseUrl = "https://manhuarmtl.com"
        }
    }
}
