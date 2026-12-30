import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Toomics"
    versionCode = 3
    contentWarning = ContentWarning.NSFW

    // Ids from when the sources were named "Toomics (Only free chapters)"
    mapOf(
        "en" to 7004582542854505662L,
        "es-419" to 7362369816539610504L,
        "es" to 4863693274136077953L,
    ).forEach { (langCode, sourceId) ->
        source {
            lang = langCode
            baseUrl = "https://global.toomics.com"
            id = sourceId
        }
    }

    listOf("ja", "ko", "th").forEach { langCode ->
        source {
            lang = langCode
            baseUrl = "https://global.toomics.com"
        }
    }

    deeplink {
        path("/.*/webtoon/episode/toon/..*")
        path("/.*/webtoon/detail/code/..*")
    }
}

dependencies {
    implementation(project(":lib:i18n"))
}
