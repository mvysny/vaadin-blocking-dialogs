# Vaadin Blocking Dialogs — AGENTS.md

## What this is

A library that lets Vaadin Flow code block on a dialog - `if (confirm("Delete?")) delete();` - the
way Swing's `JOptionPane` does, instead of splitting the logic into callbacks. The code is suspended
until the user answers while the browser keeps receiving UI updates. How it is suspended is a
pluggable runner: virtual threads on Java 24+, or plain platform threads on Java 17+.

## Promises

- **Blocking code reads like Swing.** A dialog call returns the user's answer on the caller's own stack; never a callback.
- **One API, any runner.** Code written against `vaadin-blocking-dialogs` runs unchanged on every runner; switching is a wiring change. See `D_pluggable_runner`.

## Design docs

| File | Owns | Loaded |
|---|---|---|
| `README.md` | the pitch, the modules, choosing a runner and what each costs, the requirements an app must meet, how it behaves, how to run the demo | — |
| `APPROACHES.md` | every way to block a Vaadin listener on a dialog, for app developers: what happens, how we know, which runner implements it | — |
| `CONTRIBUTING.md` | the release steps | — |
| `AGENTS.md` (this) | promises, invariants, the module map, conventions, commands | every turn |
| `design/architecture.md` | how the pieces compose: the wiring, and a UI fiber's segments through the session lock | lazy |
| `design/decisions.md` | why this and not that — `D_` entries, FAQ-shaped | lazy |
| `design/research.md` | what Vaadin and the JDK actually do — `R_` entries, each claim with provenance | lazy |
| `design/ideas/` | not-yet-acted-on ideas, one per file; deleted on graduation, their nuggets moved to the rows above | lazy |
| doc comments | what one symbol does and why it is shaped so | at the symbol |

Every fact lives in exactly one of these; the others link to it.

## Invariants

- **Vaadin is `compileOnly` in the published modules.** A bundled Vaadin clashes with the app's own version.
- **The published modules compile against Vaadin 24, the floor (`libs.vaadin.floor.core`); their tests run on 25.** A 25-only call then fails to compile. `vaadin-blocking-listeners` alone compiles against 25, which it needs; see `D_vaadin_floor`.
- **Every app and test serving a blocking dialog has `@Push`; the library assumes it.** Without it a change reaches the browser only in a response, so some flows work by accident - a dialog opened straight from a click arrives in that click's - and others stall: one opened after a background job wakes a UI fiber waits for the user's next request; see `R_unlock_pushes`.
- **Every `VaadinService` routes `getSessionLock()` through `UIFiberSessionLock.wrap()`** — the testapps' servlets extend `UIFiberVaadinServlet`, Karibu tests use `MockUIFiberServlet`. Without it each session's first request fails at init (`SessionLockCheck`), since a UI fiber taking the lock would deadlock its session; see `R_vt_lock_identity`.
- **Loom: CI's JDK 21 job passes `-Dblockingdialogs.uifiber.loom.allowPinningJdk=true`**, which the root build forwards to every test JVM; without it the runner refuses to start there (`D_loom_jdk_gate`).
- **Loom: every JVM running it has `--add-opens java.base/java.lang=ALL-UNNAMED`** — tests, `:testapp-loom:run`, the distribution. The scheduler reflection fails without it; see `R_vt_scheduler`.
- **Loom: a test that parks inside `synchronized` runs on JDK 24+ only while CI runs JDK 21** - `@EnabledForJreRange(minVersion = 24)` in loom's own tests, `canParkInsideMonitors()` in the TCK's. On 21-23 it does not fail, it hangs the test JVM; see `R_vt_pinning`.

## Module map

- `vaadin-blocking-dialogs` — the runner-neutral API app code is written against, built on the SPI; Vaadin 24+; published.
- `vaadin-blocking-listeners` — opt-in, on the API alone: runs every listener in a UI fiber, the jar on the classpath the switch; Vaadin 25+, refusing 24 at startup; published.
- `vaadin-uifiber-spi` — `UIFiberRunnerSpi`, what a runner implements and no app calls; published. See `D_spi_split`.
- `vaadin-uifiber-sessionlock` — `UIFiberSessionLock`, the session lock a UI fiber co-owns while another thread holds it on the fiber's behalf, the servlet installing it and `SessionLockCheck`; every runner's `api`; published. Its test fixtures (`MockUIFiberServlet`) are not. See `D_shared_session_lock`.
- `vaadin-uifiber-loom` — the virtual-thread runner, on the SPI and the session lock, ported from `../vaadin-loom`; published.
- `vaadin-uifiber-platform` — the platform-thread runner: each UI fiber a platform thread of its own, run while a thread holding the lock lends it its turn and waits; on the SPI and the session lock; published.
- `vaadin-uifiber-tck` — the tests every runner passes, the SPI's contract, the API's promises and `vaadin-blocking-listeners`' hook: `UIFiberRunnerTck`, which each runner's tests extend once (`LoomTckTest`, `PlatformTckTest`); never published. See `D_demo_per_runner`.
- `testapp-common` — the demo's routes and components on the API and `vaadin-blocking-listeners`, its listeners blocking as written, and in its test fixtures `DemoTest`, every demo test, and `BrowserDemoTest`, the few that need a browser; never published. See `D_demo_per_runner`.
- `testapp-loom` — the demo as a Vaadin Boot app on the loom runner: `Main`, its servlet, `LoomDemoTest extends DemoTest` and `LoomBrowserTest extends BrowserDemoTest`; one app per runner since a classpath holds one (`D_spi_exactly_one`); never published.
- `testapp-platform` — the same on the platform runner: `PlatformDemoTest`, `PlatformBrowserTest`; never published. Both apps serve requests from virtual threads, Vaadin Boot's default, which `BrowserDemoTest` checks.

## Conventions

- **Pure Java, no Kotlin** — production code and tests alike.
- **Java 17 bytecode (`--release 17`, Vaadin 24's floor); loom, the demo and all test code 21; the loom runner needs JDK 24+ at runtime.** CI never runs 17 - the tests' Vaadin 25 needs 21 - so `--release` alone keeps that floor honest; CI's 21 keeps loom's.
- **Tests: JUnit Jupiter + Karibu-Testing through the Java `LocatorJ` API**, in-JVM without a browser; no mocking library. A real browser - DramaFinder over Playwright, `BrowserDemoTest` - only for what crosses the wire, which Karibu can't see: push, the client's request in flight, the RPC path (`R_rpc_dispatch`).
- **Nullability is JSpecify: every package is `@NullMarked`** in its `package-info.java`, so only `@Nullable` is written; a type parameter that admits `null` is `<T extends @Nullable Object>`.
- **Dependency versions live in `gradle/libs.versions.toml`**, never in a module's `build.gradle.kts`.
- **A published module calls `configureMavenCentral("<artifactId>", "<description>")`**; the artifactId is its directory name, the package `com.github.mvysny.blockingdialogs` for `vaadin-blocking-dialogs`, `com.github.mvysny.blockingdialogs.listeners` for `vaadin-blocking-listeners`, `com.github.mvysny.blockingdialogs.uifiber.<x>` for `vaadin-uifiber-<x>`.
- **Every source and build file opens with the Apache 2.0 header, `Copyright 2026 Martin Vysny`** — code ported from vaadin-loom included, its `Vaadin Ltd.` header replaced; copy it from `build.gradle.kts`.
- **The unit a runner runs is a *UI fiber*, never a "block"**, in prose and identifiers (`isInUIFiber`); the `Runnable` handed in is its `body`. See `D_ui_fiber`.
- **Pre-1.0: break APIs freely.**

## Commands

- `./gradlew` — clean + build (the default tasks): every module's tests but the browser ones, and `design/verify_design_tripwires.sh`. CI runs it on push and PR in production mode, JDK 21 and 25 × Oracle, Corretto, Temurin, plus the browser tests, once per runner, and the tripwire as jobs of their own (`.github/workflows/gradle.yml`).
- `./gradlew :testapp-loom:browserTest` (or `:testapp-platform:`) — the demo in headless Chromium (`HEADLESS=false` to watch), installing Playwright's Chromium first; a failure leaves a screenshot in `testapp-<runner>/build/agent-report/`.
- `./gradlew :vaadin-uifiber-loom:test --tests "*SomeTest"` — one test class by pattern.
- `./gradlew :testapp-loom:run` (or `:testapp-platform:`) — the demo in embedded Jetty, http://localhost:8080.
- `./gradlew stage` — the loom demo for production, into `testapp-loom/build/install/`: what v-herd.app's buildpack runs, on the JDK of `system.properties`, before `Procfile` starts it.
- `./gradlew :testapp-loom:measure` (or `:testapp-platform:`) — what a UI fiber costs on that runner, printed: the README's numbers; `-Dmeasure.parked=10000` sets how many park.
- `./gradlew clean build publish closeAndReleaseStagingRepositories` — release to Maven Central; the full steps are in `CONTRIBUTING.md`.

## Skills this project follows

- **Component-oriented:** self-sufficient components that reach services directly, no MVC layers; the `cop` skill has the rules. Read it before designing the demo's components.
- **Karibu-Testing:** browserless Vaadin tests with `MockVaadin`, `_get` / `LocatorJ` lookups; the `karibu-testing` skill has the helpers.
- **Ideas folder:** one idea per file in `design/ideas/`, `Q_` slugs for open questions, deleted once acted on; the `ideas-folder` skill has the graduation procedure.

## Maintenance of this file

Loaded every turn; cap 34 KB. Over it, in this order:
delete what has no home — status, history, class lists, what the code already says; trim
each line to its fact plus one clause and send the explanation home — why →
`design/decisions.md`, how across symbols → `design/architecture.md`, how in one symbol →
its doc comment, what upstream does → `design/research.md`; only then a module's own
`AGENTS.md`, peripheral modules first, never the core. Never paraphrase a lazy entry into a
line here. `design/verify_design_tripwires.sh` checks the cap and the cites.
