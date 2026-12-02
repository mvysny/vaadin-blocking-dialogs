/*
 * Copyright 2026 Martin Vysny
 *
 * Licensed under the Apache License, Version 2.0. See the LICENSE file in the
 * project root for the full license text.
 */
plugins {
    `java-library`
    `java-test-fixtures`
}

dependencies {
    api(project(":vaadin-uifiber-spi"))

    // the app brings its own Vaadin, 24+: the floor, so that a call newer than that doesn't compile
    compileOnly(libs.vaadin.floor.core)
    compileOnly(libs.jakarta.servlet)

    // MockVirtualThreadAwareServlet, shared with the testapp's tests
    testFixturesApi(libs.karibu.testing)
    testFixturesCompileOnly(libs.vaadin.core)

    // the TCK every runner passes, PlatformTckTest; and its own tests, through the API as an app does
    testImplementation(project(":vaadin-uifiber-tck"))
    testImplementation(project(":vaadin-blocking-dialogs"))
    testImplementation(libs.vaadin.core)
    testImplementation(libs.junit)
    testImplementation(libs.slf4j.simple)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

@Suppress("UNCHECKED_CAST")
val configureMavenCentral = ext["configureMavenCentral"] as (artifactId: String, description: String) -> Unit
configureMavenCentral("vaadin-uifiber-platform", "Vaadin Blocking Dialogs: the platform-thread UI fiber runner")

// the test fixtures are for this repo's own tests; don't publish them to Maven Central
val javaComponent = components["java"] as AdhocComponentWithVariants
javaComponent.withVariantsFromConfiguration(configurations["testFixturesApiElements"]) { skip() }
javaComponent.withVariantsFromConfiguration(configurations["testFixturesRuntimeElements"]) { skip() }
