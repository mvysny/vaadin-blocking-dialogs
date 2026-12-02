/*
 * Copyright 2026 Martin Vysny
 *
 * Licensed under the Apache License, Version 2.0. See the LICENSE file in the
 * project root for the full license text.
 */
plugins {
    `java-library`
}

// virtual threads: Java 21, unlike the rest of the project's 17
java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

dependencies {
    api(project(":vaadin-uifiber-spi"))
    // the session lock a UI fiber co-owns, and the servlet that installs it - the app subclasses it
    api(project(":vaadin-uifiber-sessionlock"))
    implementation(libs.slf4j.api)

    // the app brings its own Vaadin, 24+: the floor, so that a call newer than that doesn't compile
    compileOnly(libs.vaadin.floor.core)
    compileOnly(libs.jakarta.servlet)

    // the TCK every runner passes, LoomTckTest; and its own tests, through the API as an app does
    testImplementation(project(":vaadin-uifiber-tck"))
    testImplementation(project(":vaadin-blocking-dialogs"))
    testImplementation(testFixtures(project(":vaadin-uifiber-sessionlock")))
    testImplementation(libs.vaadin.core)
    testImplementation(libs.junit)
    testImplementation(libs.slf4j.simple)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// LoomUtils reflects into java.lang.VirtualThread and ThreadBuilders$VirtualThreadBuilder (JDK-8308541)
tasks.withType<Test> {
    jvmArgs(listOf("--add-opens", "java.base/java.lang=ALL-UNNAMED"))
}

@Suppress("UNCHECKED_CAST")
val configureMavenCentral = ext["configureMavenCentral"] as (artifactId: String, description: String) -> Unit
configureMavenCentral("vaadin-uifiber-loom", "Vaadin Blocking Dialogs: the virtual-thread UI fiber runner")

