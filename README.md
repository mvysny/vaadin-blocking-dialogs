# Vaadin Blocking Dialogs

A library that lets Vaadin Flow code block on a dialog - `if (confirm("Delete?")) delete();` - the
way Swing's `JOptionPane` does, instead of splitting the logic into callbacks. The code is suspended
until the user answers while the browser keeps receiving UI updates. How it is suspended is a
pluggable runner: virtual threads, or a platform thread parked with the session lock released.

> **Pre-1.0.** The API is not settled yet and may break between releases.

Read [Vaadin and Blocking Dialogs](https://mvysny.github.io/vaadin-blocking-dialogs/) on why this is
such a hard thing to do in a web framework, and [APPROACHES.md](APPROACHES.md) for every way of
doing it we know of: which work, which don't, and which this library implements.

## Modules

| Artifact | What it is |
|---|---|
| `vaadin-blocking-dialogs` | The runner-neutral API your code is written against. |
| `vaadin-uifiber-spi` | The SPI a runner implements; your code never calls it. |
| `vaadin-uifiber-loom` | The virtual-thread runner, grown out of the [vaadin-loom](https://github.com/mvysny/vaadin-loom) prototype. |
| `vaadin-uifiber-session-unlock` | Planned: parks an ordinary platform thread with the Vaadin session lock released - approach 8 in [APPROACHES.md](APPROACHES.md). |

Group id: `com.github.mvysny.vaadin-blocking-dialogs`. Not published: the `testapp-*` modules, the
demo; and `vaadin-uifiber-tck`, the tests every runner passes.

## Installation

Add the API and exactly one runner to your app, e.g. with Gradle:

```kotlin
dependencies {
    implementation("com.github.mvysny.vaadin-blocking-dialogs:vaadin-blocking-dialogs:0.1")
    implementation("com.github.mvysny.vaadin-blocking-dialogs:vaadin-uifiber-loom:0.1")
}
```

or Maven:

```xml
<dependency>
    <groupId>com.github.mvysny.vaadin-blocking-dialogs</groupId>
    <artifactId>vaadin-blocking-dialogs</artifactId>
    <version>0.1</version>
</dependency>
<dependency>
    <groupId>com.github.mvysny.vaadin-blocking-dialogs</groupId>
    <artifactId>vaadin-uifiber-loom</artifactId>
    <version>0.1</version>
</dependency>
```

Your app brings its own Vaadin, 24 or newer; the library doesn't pull one in. It is compiled
against Vaadin 24 and tested on 25.

## Requirements

Every runner needs `@Push` on your `AppShellConfigurator`; the library assumes it. Without push,
what your code changes while it waits reaches the browser only with the user's next request: a
dialog opened straight from a click may still show, but one opened after a background job doesn't
until the user clicks something.

The loom runner additionally needs:

- **Its servlet**, whose session lock a virtual thread can take. `LoomVaadinServlet` registers
  nowhere by itself; subclass it:
  ```java
  @WebServlet(urlPatterns = "/*", asyncSupported = true)
  public class AppServlet extends LoomVaadinServlet {}
  ```
  An app with a `VaadinService` subclass of its own - Spring's `SpringVaadinServletService` - or a
  mocked service in its UI unit tests routes the session lock through the wrapper instead:
  ```java
  @Override
  protected Lock getSessionLock(WrappedSession wrappedSession) {
      return VirtualThreadAwareLock.wrap(this, wrappedSession, super.getSessionLock(wrappedSession));
  }
  ```
  Without it, every session's first request fails with an `Error` naming the fix.
- **Java 24+ at runtime** (it compiles for Java 21). On Java 21-23 a virtual thread that blocks
  inside a `synchronized` block deadlocks the session - see
  [JEP 491](https://openjdk.org/jeps/491) and [vaadin-loom#2](https://github.com/mvysny/vaadin-loom/issues/2) -
  so the runner refuses to start there, unless you accept the risk with
  `-Dblockingdialogs.uifiber.loom.allowPinningJdk=true`.
- **`--add-opens java.base/java.lang=ALL-UNNAMED`** on the JVM: the runner reflects into the JDK
  to run virtual threads on Vaadin's UI "thread" ([JDK-8308541](https://bugs.openjdk.org/browse/JDK-8308541)).
- **HTTP requests served by platform threads**, not virtual ones - with Vaadin Boot,
  `new VaadinBoot().useVirtualThreadsIfAvailable(false)`. Virtual request threads are not verified
  yet: there a platform thread carries each step of a UI fiber while the request thread waits.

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
- **A servlet filter's thread-locals follow only through a `ThreadLocalCarrier`, and only from a
  request.** Without one they stay behind on the request thread; see
  [Thread-locals that servlet filters set](#thread-locals-that-servlet-filters-set). A UI fiber that a
  background thread starts or wakes gets none, just as it gets no Vaadin request.

## Running the demo

```bash
./gradlew :testapp-loom:run
```

Then open [http://localhost:8080](http://localhost:8080): "Save changes before closing?", a delete
loop with Yes to all, a background import behind a progress dialog, F5 with a dialog open, and
the edge cases - each page shows its own source, blocking beside callbacks, and a "Try this" list
of what to check by hand.

## Credits

The session-unlock runner grows out of [Matthias Perktold's demo](https://github.com/mperktold/blocking-dialogs/),
approaches 2 to 5 in [APPROACHES.md](APPROACHES.md); the loom runner follows the
[vaadin.com blog post](https://vaadin.com/blog/tackling-blocking-dialogs-in-web-applications-with-vaadin).

## License

Licensed under the [Apache License, Version 2.0](LICENSE).
