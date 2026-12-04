/*
 * Copyright 2026 Martin Vysny
 *
 * Licensed under the Apache License, Version 2.0. See the LICENSE file in the
 * project root for the full license text.
 */
plugins {
    alias(libs.plugins.vaadin)
    application
}

// the demo's Vaadin 25 needs 21, unlike the published modules' 17
java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

// vaadin/flow#24841: the plugin packs the production token only into the build's first Vaadin app,
// and the other starts in development mode and fails. Each app packs its own, then deletes it as the
// plugin does, so that IDE runs stay in development mode.
if (vaadin.effective.productionMode.get()) {
    tasks.jar {
        val cached = layout.buildDirectory.file("cached-flow-build-info.json")
        val token = layout.buildDirectory.file("vaadin-build-frontend/META-INF/VAADIN/config/flow-build-info.json")
        doFirst { cached.get().asFile.copyTo(token.get().asFile, overwrite = true) }
        doLast { token.get().asFile.delete() }
    }
}

dependencies {
    // the demo itself; this module adds only the runner, its servlet and the launcher
    implementation(project(":testapp-common"))
    implementation(project(":vaadin-uifiber-platform"))

    // Vaadin
    implementation(libs.vaadin.core)
    if (!vaadin.effective.productionMode.get()) {
        implementation(libs.vaadin.dev)
    }
    implementation(libs.vaadin.boot)

    // logging: SLF4J API to SLF4J-Simple, configured in src/main/resources/simplelogger.properties
    implementation(libs.slf4j.simple)

    // the demo's tests, run here on the platform runner: PlatformDemoTest extends DemoTest
    testImplementation(testFixtures(project(":testapp-common")))
    testImplementation(testFixtures(project(":vaadin-uifiber-sessionlock")))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

application {
    mainClass = "com.example.blockingdialogs.platform.Main"
}

// The browser tests (BrowserDemoTest) start the app and drive it in Chromium: slow, so `test` leaves
// them out and `browserTest` runs them alone.
tasks.test {
    useJUnitPlatform { excludeTags("browser", "measure") }
}
// Chromium alone, into ~/.cache/ms-playwright
val installBrowser = tasks.register<JavaExec>("installBrowser") {
    description = "Installs the Chromium the browser tests drive."
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass = "com.microsoft.playwright.CLI"
    args("install", "chromium")
}
tasks.register<Test>("browserTest") {
    description = "Runs the demo's tests in a real browser."
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform { includeTags("browser") }
    dependsOn(installBrowser)
    // or DramaFinder's Playwright.create() installs Firefox and WebKit too
    environment("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")
}

// FiberCostTest prints what a UI fiber costs on this runner: alone, in a JVM whose heap is fixed and
// pre-touched, so that the resident set grows only by what the runner allocates outside the heap
tasks.register<Test>("measure") {
    description = "Measures what a UI fiber costs on this runner."
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform { includeTags("measure") }
    jvmArgs("-Xms1g", "-Xmx1g", "-XX:+AlwaysPreTouch", "-XX:NativeMemoryTracking=summary")
    testLogging.showStandardStreams = true
    outputs.upToDateWhen { false }
    // ./gradlew :testapp-<runner>:measure -Dmeasure.parked=10000
    for (count in listOf("measure.parked", "measure.runs")) {
        System.getProperty(count)?.let { systemProperty(count, it) }
    }
}
