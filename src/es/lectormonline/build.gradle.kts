import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "LectorFenix"
    versionCode = 7
    contentWarning = ContentWarning.MIXED
    libVersion = "1.6"

    source {
        lang = "es"
        baseUrl = "https://lectorfenix.com"
        versionId = 2
        id = 4234224579308349686L

        deeplink {
            path("/comics/..*")
        }
    }
}
