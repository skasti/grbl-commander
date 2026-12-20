plugins {
    kotlin("jvm")
    kotlin("plugin.serialization")
    `java-library`
    `java-test-fixtures`
}

kotlin { jvmToolchain(21) }

dependencies {
    // Public core APIs retain the established immutable machine/serial model types.
    api(project(":infrastructure"))
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    testImplementation(kotlin("test-junit5"))
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test { useJUnitPlatform() }

val simulatorTest = sourceSets.create("simulatorTest")
configurations[simulatorTest.implementationConfigurationName].extendsFrom(configurations.testImplementation.get())
configurations[simulatorTest.runtimeOnlyConfigurationName].extendsFrom(configurations.testRuntimeOnly.get())
dependencies {
    add(simulatorTest.implementationConfigurationName, sourceSets.main.get().output)
    add(simulatorTest.implementationConfigurationName, testFixtures(project(":infrastructure")))
}

tasks.register<Test>("simulatorTest") {
    description = "Run core workflows against the grblHAL Simulator."
    group = "verification"
    testClassesDirs = simulatorTest.output.classesDirs
    classpath = simulatorTest.runtimeClasspath
    useJUnitPlatform()
    dependsOn(simulatorTest.classesTaskName)
}

apply(from = rootProject.file("gradle/simulator-test.gradle.kts"))
