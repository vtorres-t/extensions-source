import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Luscious"
    versionCode = 11
    contentWarning = ContentWarning.NSFW

    listOf("en", "es", "other", "all").forEach {
        source {
            lang = it
            baseUrl {
                mirrors(
                    "https://www.luscious.net",
                    "https://members.luscious.net",
                )
            }
        }
    }

    deeplink {
        path("/albums/..*")
        path("/pictures/album/..*")
    }
}
