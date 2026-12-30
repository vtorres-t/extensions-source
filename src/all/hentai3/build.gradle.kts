import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "3Hentai"
    versionCode = 10
    contentWarning = ContentWarning.NSFW

    listOf(
        "all",
        "en",
        "es",
    ).forEach {
        source {
            lang = it
            baseUrl = "https://3hentai.net"
        }
    }

    deeplink {
        path("/d/..*")
    }
}
