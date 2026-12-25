extension {
    name = "extensions/gboard-yandex-t9.rve"
}

android {
    namespace = "dev.jason.gboardpatches.yandext9"

    defaultConfig {
        minSdk = 26
    }

    lint {
        abortOnError = true
        checkReleaseBuilds = false
        checkOnly += "NewApi"
    }
}

tasks.named("syncExtension") {
    dependsOn("lintDebug")
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
