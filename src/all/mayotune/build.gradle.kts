import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "MayoTune"
    versionCode = 2
    contentWarning = ContentWarning.SAFE

    listOf("en").forEach {
        source {
            lang = it
            baseUrl = "https://mayochuu.xyz"
        }
    }
}
