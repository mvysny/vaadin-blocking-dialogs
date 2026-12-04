# Vaadin Blocking Dialogs

A library that lets Vaadin Flow code block on a dialog - `if (confirm("Delete?")) delete();` - the
way Swing's `JOptionPane` does, instead of splitting the logic into callbacks. The code is suspended
until the user answers while the browser keeps receiving UI updates. How it is suspended is a
pluggable runner: virtual threads on Java 24+, or plain platform threads on Java 17+.

> **Pre-1.0.** The API is not settled yet and may break between releases.

Read [Vaadin and Blocking Dialogs](https://mvysny.github.io/vaadin-blocking-dialogs/) on why this is
such a hard thing to do in a web framework, and [APPROACHES.md](APPROACHES.md) for every way of
doing it we know of: which work, which don't, and which this library implements. Try the demo live
at [vaadin-blocking-dialogs.v-herd.app](https://vaadin-blocking-dialogs.v-herd.app).

## Modules

| Artifact | What it is |
|---|---|
| `vaadin-blocking-dialogs` | The runner-neutral API your code is written against. |
| `vaadin-blocking-listeners` | Optional, Vaadin 25+: runs every listener in a UI fiber, so it may block on a dialog as written. |
| `vaadin-uifiber-spi` | The SPI a runner implements; your code never calls it. |
| `vaadin-uifiber-sessionlock` | The session lock a UI fiber can take, and the servlet that installs it; every runner brings it along. |
| `vaadin-uifiber-loom` | The virtual-thread runner, Java 24+, grown out of the [vaadin-loom](https://github.com/mvysny/vaadin-loom) prototype - approach 6 in [APPROACHES.md](APPROACHES.md). |
| `vaadin-uifiber-platform` | The platform-thread runner, Java 17+: a platform thread per waiting dialog - approach 8 in [APPROACHES.md](APPROACHES.md). |

Group id: `com.github.mvysny.vaadin-blocking-dialogs`. Not published: the `testapp-*` modules, the
demo; and `vaadin-uifiber-tck`, the tests every runner passes.

## Installation

Add the API and exactly one runner to your app - see [Choosing a runner](#choosing-a-runner) - e.g.
with Gradle:

```kotlin
dependencies {
    implementation("com.github.mvysny.vaadin-blocking-dialogs:vaadin-blocking-dialogs:0.2")
    // or vaadin-uifiber-platform
    implementation("com.github.mvysny.vaadin-blocking-dialogs:vaadin-uifiber-loom:0.2")
    // optional: every listener may block as written
    implementation("com.github.mvysny.vaadin-blocking-dialogs:vaadin-blocking-listeners:0.2")
}
```

or Maven:

```xml
<dependency>
    <groupId>com.github.mvysny.vaadin-blocking-dialogs</groupId>
    <artifactId>vaadin-blocking-dialogs</artifactId>
    <version>0.2</version>
</dependency>
<!-- or vaadin-uifiber-platform -->
<dependency>
    <groupId>com.github.mvysny.vaadin-blocking-dialogs</groupId>
    <artifactId>vaadin-uifiber-loom</artifactId>
    <version>0.2</version>
</dependency>
<!-- optional: every listener may block as written -->
<dependency>
    <groupId>com.github.mvysny.vaadin-blocking-dialogs</groupId>
    <artifactId>vaadin-blocking-listeners</artifactId>
    <version>0.2</version>
</dependency>
```

Your app brings its own Vaadin, 24 or newer - 25 for `vaadin-blocking-listeners`; the library
doesn't pull one in. It is compiled against Vaadin 24 and tested on 25.

## Choosing a runner

Your code is the same on either runner; switching is a dependency swap. Take loom if your app runs
on Java 24+ and can take its JVM flag; otherwise take the platform runner, which needs neither but
holds a platform thread per waiting dialog.

| | `vaadin-uifiber-loom` | `vaadin-uifiber-platform` |
|---|---|---|
| Java at runtime | 24+ | 17+ |
| JVM flags | `--add-opens java.base/java.lang=ALL-UNNAMED` | none |
| A waiting dialog holds, beside the heap | about 1 KB | a platform thread: 30-70 KB of stack, and a kernel thread |
| A waiting dialog holds in the heap, the dialog included | 18.5 KB | 15 KB |
| Starting a UI fiber - every click under `vaadin-blocking-listeners` | 1.3 µs | 125-210 µs, a thread start |
| A waiting UI fiber shows in `jstack` | no | yes |

Measured with `./gradlew :testapp-<runner>:measure` on JDK 25 and an 8-vCPU VM, each UI fiber
waiting in `BlockingDialogs.showAndAwait` a few frames below its listener: a simple project's
numbers, so a minimum. A platform thread keeps the deepest stack it reached before it waits, so an
app whose listeners run deep - through Spring's proxies and interceptors - pays more per waiting
dialog. Its 1 MB default stack (`-Xss`) is reserved address space, not memory; the kernel's own
memory per thread comes on top.

## Requirements

Every runner needs `@Push` on your `AppShellConfigurator`; the library assumes it. Without push,
what your code changes while it waits reaches the browser only with the user's next request: a
dialog opened straight from a click may still show, but one opened after a background job doesn't
until the user clicks something.

Every runner also needs its servlet, whose session lock a UI fiber can take while another thread
holds it on the fiber's behalf. `UIFiberVaadinServlet` registers nowhere by itself; subclass it:
```java
@WebServlet(urlPatterns = "/*", asyncSupported = true)
public class AppServlet extends UIFiberVaadinServlet {}
```
An app with a `VaadinService` subclass of its own - Spring's `SpringVaadinServletService` - or a
mocked service in its UI unit tests routes the session lock through the wrapper instead:
```java
@Override
protected Lock getSessionLock(WrappedSession wrappedSession) {
    return UIFiberSessionLock.wrap(this, wrappedSession, super.getSessionLock(wrappedSession));
}
```
Without it, every session's first request fails with an `Error` naming the fix.

HTTP requests may be served by platform or virtual threads, under either runner - checked in
Vaadin Boot's embedded Jetty, which serves them from virtual threads by default.

The loom runner additionally needs:

- **Java 24+ at runtime** (it compiles for Java 21). On Java 21-23 a virtual thread that blocks
  inside a `synchronized` block deadlocks the session - see
  [JEP 491](https://openjdk.org/jeps/491) and [vaadin-loom#2](https://github.com/mvysny/vaadin-loom/issues/2) -
  so the runner refuses to start there, unless you accept the risk with
  `-Dblockingdialogs.uifiber.loom.allowPinningJdk=true`.
- **`--add-opens java.base/java.lang=ALL-UNNAMED`** on the JVM: the runner reflects into the JDK
  to run virtual threads on Vaadin's UI "thread" ([JDK-8308541](https://bugs.openjdk.org/browse/JDK-8308541)).

The platform runner needs nothing more.

`vaadin-blocking-listeners` additionally needs:

- **Vaadin 25+.** On 24 the app fails at startup with an `Error`; there, start each blocking
  listener's UI fiber with `UIFibers.runLater` instead.
- **A push transport other than `WEBSOCKET`**: `WEBSOCKET_XHR`, `@Push`'s default, `LONG_POLLING`
  or `SERVER_SENT_EVENTS`. Once its socket is up, a `WEBSOCKET` client sends the listeners' calls
  past the jar, so `@Push(transport = WEBSOCKET)` fails each UI's first request; the app's own later
  `setTransport(WEBSOCKET)` goes uncaught.

## Usage

Start a *UI fiber* from a listener - UI code that may park until the user answers, the session lock
released meanwhile. Inside it, a dialog call returns the user's answer:

```java
button.addClickListener(e -> UIFibers.runLater(() -> {
    ConfirmDialog dialog = new ConfirmDialog();
    dialog.setText("Delete " + file + "?");
    dialog.setCancelable(true);
    if (BlockingDialogs.showAndAwait(dialog) == ConfirmDialogOutcome.CONFIRM) {
        delete(file);
    }
}));
```

With [`vaadin-blocking-listeners`](#listeners-that-block-as-written) on the classpath, every
listener is a UI fiber already, and the `runLater` goes away.

A UI fiber ends quietly when its dialog goes away unanswered: the user navigates away, closes the tab,
or the session expires. Its `finally` blocks run on the way out.

### Beyond dialogs

Underneath, a UI fiber can wait for any `CompletableFuture`, not only a dialog's answer.
`UIFibers.parkAndAwait(anchor, future)` parks until the future completes. The anchor is the
component the wait belongs to, and the wait dies with it: a Save button waiting on its own progress
bar, or a background job's result shown in a progress dialog. From a background thread,
`UIFibers.accessSynchronously(ui, body)` runs a UI fiber and waits for it, so a job can ask the
user something halfway through. When the listener's own code after the call must see what the UI fiber
did, `UIFibers.runUntilPark(body)` returns once the UI fiber has opened its first dialog, or
ended.

### Thread-locals that servlet filters set

A UI fiber runs during the request but on a thread of its own. So whatever a servlet filter put in a
thread-local stays on the request thread: Spring's `RequestContextHolder` (and with it
`@SessionScope` and `@RequestScope` beans), the logging MDC, a tracing span. Vaadin's own request is
carried over, and Spring Security's login works under Vaadin Spring, which reads it from the
session.

To carry the rest over, set a `ThreadLocalCarrier` once at startup. With Micrometer's
context-propagation:

```java
ContextRegistry registry = ContextRegistry.getInstance();
registry.registerThreadLocalAccessor(new RequestAttributesThreadLocalAccessor());        // Spring's RequestContextHolder
registry.registerThreadLocalAccessor(new Slf4jThreadLocalAccessor("user", "requestId")); // the MDC keys your filter sets
ContextSnapshotFactory snapshots = ContextSnapshotFactory.builder().build();
UIFibers.setThreadLocalCarrier(() -> {
    ContextSnapshot snapshot = snapshots.captureAll();
    return snapshot::setThreadLocals;
});
```

Micrometer's Observation, and with it its tracing, registers itself. Without Micrometer,
OpenTelemetry's `Context` fits the same way:
`() -> { Context context = Context.current(); return context::makeCurrent; }`.

The values carried over are the request's: captured when a listener starts the UI fiber, and again
each time a click wakes it.

## Listeners that block as written

With `vaadin-blocking-listeners` on the classpath, every listener runs in a UI fiber of its own, so
it blocks as written:

```java
button.addClickListener(e -> {
    ConfirmDialog dialog = new ConfirmDialog();
    dialog.setText("Delete " + file + "?");
    dialog.setCancelable(true);
    if (BlockingDialogs.showAndAwait(dialog) == ConfirmDialogOutcome.CONFIRM) {
        delete(file);
    }
});
```

The jar is the switch: Vaadin finds it through `META-INF/services`, under Spring too. It covers
whatever the browser sends - a click, a value change, a `@ClientCallable` method, a navigation - so
a `BeforeLeaveObserver` may ask "Discard your changes?" as well. Each UI fiber runs inside the
request until it ends or first waits, so a listener that never waits still finishes before the
response, as without the jar. It has [requirements](#requirements) of its own.

What it changes, and what it leaves out:

- **What isn't a listener still starts its own UI fiber**, with `UIFibers.runLater`, or
  `UIFibers.access` from a background thread: upload and download handlers, a background thread's
  `ui.access()`, an attach or detach listener fired outside a listener, and a first page load the
  server renders while bootstrapping (`eagerServerLoad`).
- **Every listener needs a `ThreadLocalCarrier`** to see what a servlet filter set - Spring's
  `RequestContextHolder`, the logging MDC; see
  [Thread-locals that servlet filters set](#thread-locals-that-servlet-filters-set). Vaadin's own
  request follows without one.
- **`UIFibers.runUntilPark` in a listener runs `body` inline**: it returns once `body` ends, after
  the user has answered, and what `body` throws reaches the listener. Code after it that must run
  before the dialog shows misses the response that shows it; move it into
  `ui.beforeClientResponse(...)`.
- **A wait without a modal dialog leaves a component's event half-fired.** Vaadin's code that fires
  the listener waits with it: a `Grid` selection listener waiting through `parkAndAwait` on a
  progress bar lets the user click into that `Grid` while its last selection change is half done. A
  modal dialog keeps those clicks out.
- **A UI fiber for every call**, blocking or not: a `Grid` fetching rows as the user scrolls, an
  `EAGER` text field, a poll. Under the loom runner, each is a virtual thread; under the platform
  runner, a platform thread's start ([Choosing a runner](#choosing-a-runner)).
- **A listener's failure reaches the `ErrorHandler` without its component** -
  `ErrorEvent.getComponent()` is empty - and Vaadin's `RpcInvocationFailedEvent` doesn't fire;
  `RpcInvocationEndedEvent` fires once the listener ends or first waits.

### Testing with Karibu

Karibu-Testing calls a listener directly, past the RPC dispatch the jar hooks into. Since 2.8.0 it
can run each simulated user action as a UI fiber, as the jar would. Set that before
`MockVaadin.setup()`, whose first navigation is an action too, and put it back after `tearDown()`,
since it is global:

```java
@BeforeEach
public void setupVaadin() {
    KaribuConfig.setClientInvocationInterceptor((invocation, proceed) -> UIFibers.runUntilPark(proceed));
    MockVaadin.setup(...);
}

@AfterEach
public void tearDownVaadin() {
    MockVaadin.tearDown();
    KaribuConfig.setClientInvocationInterceptor(ClientInvocationInterceptor.DIRECT);
}
```

A click then returns once its listener's dialog is open. Answer it, and
`MockVaadin.clientRoundtrip()` lets the listener carry on:

```java
_click(_get(Button.class, spec -> spec.withText("Delete")));
_fireConfirm(_get(ConfirmDialog.class));
MockVaadin.clientRoundtrip();
```

Set it only with the jar: without it, a listener that blocks without `runLater` passes the tests
and fails in production.

## How it behaves

The same under every runner:

- **A double click runs the action once.** The session handles no other request until the UI fiber
  has opened its first dialog, so a second click finds the dialog already open, and Vaadin ignores
  it as it ignores any click outside a modal dialog. A UI fiber that ends without opening one
  protects nothing, as any listener. Two clicks fast enough to reach the server in one request
  both run, as in any Vaadin app: where that matters, call `button.setDisableOnClick(true)`, and
  `button.setEnabled(true)` in a `finally` once the UI fiber is done.
- **The answer is handled first.** The code after `showAndAwait` runs right after the answering
  click's listener, before the session handles any other request - as Swing runs a modal dialog's
  caller.
- **Only a wait lets go of the session lock** - a dialog's, or `parkAndAwait`'s. In between, a UI
  fiber holds the lock as a listener does, through a JDBC query, a `sleep` or a `Future.get()`, so
  no other request of the session interleaves with it. Waiting for the user any other way freezes
  the session.
- **One thread, one stack.** The code after a dialog runs on the same thread, its thread-locals
  intact - `UI.getCurrent()` included - and `try` / `finally` work as in Swing. The request, and what
  a `ThreadLocalCarrier` carries, are those of the click that answered.
- **Errors go to the session's `ErrorHandler`.** A UI fiber started from a listener sends what it
  throws there, as the listener would.

## Limits

- **A waiting UI fiber does not survive session serialization.** A parked thread can't be serialized,
  so a session with an open blocking dialog loses that dialog's wait under session persistence or
  replication.
- **A tab closed with a dialog waiting on a `@PreserveOnRefresh` route keeps its UI fiber** until
  the session notices the missed heartbeats - about 15 minutes by default: heap under loom, a
  platform thread under the platform runner.
- **A servlet filter's thread-locals follow only through a `ThreadLocalCarrier`, and only from a
  request.** Without one they stay behind on the request thread; see
  [Thread-locals that servlet filters set](#thread-locals-that-servlet-filters-set). A UI fiber that a
  background thread starts or wakes gets none, just as it gets no Vaadin request.

## Running the demo

The loom demo runs live at [vaadin-blocking-dialogs.v-herd.app](https://vaadin-blocking-dialogs.v-herd.app).
To run it locally:

```bash
./gradlew :testapp-loom:run      # or :testapp-platform:run, the same demo on the platform runner
```

Then open [http://localhost:8080](http://localhost:8080): "Save changes before closing?", a delete
loop with Yes to all, a background import behind a progress dialog, F5 with a dialog open, and
the edge cases - each page shows its own source, blocking beside callbacks, and a "Try this" list
of what to check by hand.

`./gradlew stage` builds the loom demo in production mode, as [v-herd.app](https://mvysny.github.io/shepherd-traefik/user/)
does; `testapp-loom/build/install/testapp-loom/bin/testapp-loom` then starts it.

## Credits

The platform runner grows out of [Matthias Perktold's demo](https://github.com/mperktold/blocking-dialogs/),
approaches 2 to 5 in [APPROACHES.md](APPROACHES.md); the loom runner follows the
[vaadin.com blog post](https://vaadin.com/blog/tackling-blocking-dialogs-in-web-applications-with-vaadin).

## License

Licensed under the [Apache License, Version 2.0](LICENSE).
