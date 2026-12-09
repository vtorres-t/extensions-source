import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "MangaToon (Limited)"
    versionCode = 4
    contentWarning = ContentWarning.SAFE

    listOf("en", "es").forEach {
        source {
            lang = it
            baseUrl = "https://mangatoon.mobi"
        }
    }
}
