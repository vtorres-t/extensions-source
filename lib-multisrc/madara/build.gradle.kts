plugins {
    alias(kei.plugins.multisrc)
}

dependencies {
    api(project(":lib:i18n"))
    compileOnly("org.jspecify:jspecify:1.0.0")
}

keiyoushi {
    baseVersionCode = 64

    deeplink {
        path("/.*/..*")
    }
}
