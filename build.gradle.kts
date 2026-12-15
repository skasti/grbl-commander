plugins {
    kotlin("jvm") version "2.4.21" apply false
    kotlin("plugin.serialization") version "2.4.21" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21" apply false
    id("org.jetbrains.compose") version "1.9.3" apply false
}

allprojects {
    version = providers.environmentVariable("RELEASE_VERSION")
        .orElse(providers.gradleProperty("appVersion"))
        .get()
}
