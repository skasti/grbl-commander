plugins {
    kotlin("jvm")
    `java-library`
    `java-test-fixtures`
}

kotlin { jvmToolchain(21) }

dependencies {
    implementation("com.fazecast:jSerialComm:2.11.2")
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    testImplementation(kotlin("test-junit5"))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test { useJUnitPlatform() }

// External simulator tests are opt-in and deliberately excluded from check/test.
val simulatorTest = sourceSets.create("simulatorTest")
configurations[simulatorTest.implementationConfigurationName].extendsFrom(configurations.testImplementation.get())
configurations[simulatorTest.runtimeOnlyConfigurationName].extendsFrom(configurations.testRuntimeOnly.get())
dependencies {
    add(simulatorTest.implementationConfigurationName, sourceSets.main.get().output)
    add(simulatorTest.implementationConfigurationName, sourceSets["testFixtures"].output)
}

tasks.register<Test>("simulatorTest") {
    description = "Run production TCP/session tests against the official grblHAL Simulator (Linux)."
    group = "verification"
    testClassesDirs = simulatorTest.output.classesDirs
    classpath = simulatorTest.runtimeClasspath
    useJUnitPlatform()
    dependsOn(simulatorTest.classesTaskName)
}

apply(from = rootProject.file("gradle/simulator-test.gradle.kts"))
