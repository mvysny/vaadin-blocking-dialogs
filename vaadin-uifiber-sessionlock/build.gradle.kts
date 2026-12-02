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
    // Java has no nullable types; every package is @NullMarked
    api(libs.jspecify)

    // the app brings its own Vaadin, 24+: the floor, so that a call newer than that doesn't compile
    compileOnly(libs.vaadin.floor.core)
    compileOnly(libs.jakarta.servlet)

    // MockUIFiberServlet, shared with the runners' and the testapps' tests
    testFixturesApi(libs.karibu.testing)
    testFixturesCompileOnly(libs.vaadin.core)
}

@Suppress("UNCHECKED_CAST")
val configureMavenCentral = ext["configureMavenCentral"] as (artifactId: String, description: String) -> Unit
configureMavenCentral("vaadin-uifiber-sessionlock", "Vaadin Blocking Dialogs: the session lock a UI fiber co-owns, and its servlet")

// the test fixtures are for this repo's own tests; don't publish them to Maven Central
val javaComponent = components["java"] as AdhocComponentWithVariants
javaComponent.withVariantsFromConfiguration(configurations["testFixturesApiElements"]) { skip() }
javaComponent.withVariantsFromConfiguration(configurations["testFixturesRuntimeElements"]) { skip() }
