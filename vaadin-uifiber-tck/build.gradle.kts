/*
 * Copyright 2026 Martin Vysny
 *
 * Licensed under the Apache License, Version 2.0. See the LICENSE file in the
 * project root for the full license text.
 */
plugins {
    `java-library`
}

// test code, run on Vaadin 25 alone, as every module's tests are
java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

// never published: each runner's tests run this suite by extending UIFiberRunnerTck
dependencies {
    // drives the runner through the API, as an app does, and directly through the SPI
    api(project(":vaadin-blocking-dialogs"))
    api(project(":vaadin-uifiber-spi"))
    // and the hook running every listener in a UI fiber, which BlockingListenersTests feeds requests
    implementation(project(":vaadin-blocking-listeners"))
    api(libs.vaadin.core)
    api(libs.karibu.testing)
    api(libs.junit)
    // the secured route of CurrentRequestTests
    implementation(libs.jakarta.annotation)
}
