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

    tasks.withType<Test>().configureEach {
        systemProperty("junit.jupiter.execution.timeout.testable.method.default", "60 s")
        if (providers.environmentVariable("GITHUB_ACTIONS").orNull == "true") {
            testLogging {
                events("started", "passed", "skipped", "failed")
                exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            }
        }
    }
}
