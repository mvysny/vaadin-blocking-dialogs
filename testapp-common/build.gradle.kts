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

// Java 21, unlike the published modules' 17: the demo runs on Vaadin 25 alone, and its background
// jobs run on virtual threads, which wake UI fibers from a virtual thread
java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

dependencies {
    // the demo is written against the runner-neutral API alone; each app adds its runner
    api(project(":vaadin-blocking-dialogs"))
    // and its listeners block as written: this jar runs each in a UI fiber, in every app
    api(project(":vaadin-blocking-listeners"))
    api(libs.vaadin.core)
    compileOnly(libs.jakarta.servlet)  // each app's servlet container brings it
    implementation(libs.slf4j.api)

    // DemoTest, the scenario tests every app runs by extending it on its own runner
    testFixturesApi(libs.karibu.testing)
    testFixturesApi(libs.junit)
    // BrowserDemoTest, the tests every app runs in a real browser against itself
    testFixturesApi(libs.playwright)
    testFixturesApi(libs.dramafinder)
    testFixturesApi(libs.vaadin.boot)
}

// the demo's own sources, shown on its pages by SourceCode
tasks.processResources {
    from("src/main/java") {
        include("**/*.java")
        into("demo-sources")
    }
}
