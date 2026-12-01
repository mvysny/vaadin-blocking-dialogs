/*
 * Copyright 2026 Martin Vysny
 *
 * Licensed under the Apache License, Version 2.0. See the LICENSE file in the
 * project root for the full license text.
 */
plugins {
    `java-library`
}

dependencies {
    // Java has no nullable types; every package is @NullMarked
    api(libs.jspecify)
    implementation(project(":vaadin-uifiber-spi"))
    implementation(libs.slf4j.api)

    // the app brings its own Vaadin, 24+: the floor, so that a call newer than that doesn't compile
    compileOnly(libs.vaadin.floor.core)
    compileOnly(libs.jakarta.servlet)

    // only RunnerLoader is tested here; the rest runs in vaadin-uifiber-tck, once per runner
    testImplementation(libs.vaadin.core)
    testImplementation(libs.jakarta.servlet)  // VaadinSession, in the SPI's signatures, needs it to load
    testImplementation(libs.junit)
    testImplementation(libs.slf4j.simple)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

@Suppress("UNCHECKED_CAST")
val configureMavenCentral = ext["configureMavenCentral"] as (artifactId: String, description: String) -> Unit
configureMavenCentral("vaadin-blocking-dialogs", "Vaadin Blocking Dialogs: the runner-neutral API, a dialog call that blocks until the user answers")
