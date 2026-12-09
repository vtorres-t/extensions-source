import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "RichtoScan"
    versionCode = 6
    contentWarning = ContentWarning.SAFE
    theme = "madara"

    source {
        lang = "es"
        baseUrl = "https://r1.richtoon.top"
    }
}
