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
    // on the API alone: it wraps each listener in UIFibers.runUntilPark, whichever the runner
    api(project(":vaadin-blocking-dialogs"))

    // the app brings its own Vaadin; 25+, whose RpcInvocationHandler takes a Jackson JsonNode, so
    // not the other published modules' Vaadin 24 floor
    compileOnly(libs.vaadin.core)
    compileOnly(libs.jakarta.servlet)
}

@Suppress("UNCHECKED_CAST")
val configureMavenCentral = ext["configureMavenCentral"] as (artifactId: String, description: String) -> Unit
configureMavenCentral("vaadin-blocking-listeners", "Vaadin Blocking Dialogs: runs every listener in a UI fiber, so that it may block on a dialog as written")
