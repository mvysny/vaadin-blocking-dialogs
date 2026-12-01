# Thread-locals into UI fibers: carry over what the request's filters set

A listener runs on the request thread, inside the servlet filters' `try` / `finally`, and sees what
they set there. A UI fiber runs each segment on a thread of its own: during a request - the one that
started or last woke it - but never on that request's thread, so it sees none of it.

```
request thread:  Spring's RequestContextFilter sets RequestContextHolder, a logging filter the MDC
                 └─ VaadinServlet → ServerRpcHandler → the listener   ← sees them
                                       └─ UI fiber, on another thread  ← sees none of them
```

Vaadin's own request and response are carried over (`D_request_in_ui_fiber`), and Spring Security
copes through Vaadin Spring's session-backed strategy (`R_access_task_no_request`). The rest isn't:

- Spring's `RequestContextHolder`, which `@SessionScope` and `@RequestScope` bean proxies read: "No
  thread-bound request found". `LocaleContextHolder` likewise.
- The logging MDC: a filter's user or request id missing from the UI fiber's log lines.
- Tracing contexts: the UI fiber's database calls outside the request's span.

Every UI fiber has it today, and so has every `ui.access()` from a background thread in plain
Vaadin; `every-listener-a-ui-fiber.md` would make it every listener's. README's Limits says so.
Split off that idea 2026-12-01, evaluated the same day.

Graduates if built: the why to a `D_`, the hook to doc comments, README's Limits line rewritten to
what is carried over and how an app registers it. Rejected: README's Limits line stays as it is.

## Why build it

For `UIFibers` alone, carrying nothing is defensible: plain `ui.access()` has the same gap, and only
the code after a `confirm()` loses what the filters set. It isn't defensible for
`vaadin-blocking-listeners`: there every listener loses the MDC and the trace, and an app sees that
in its production logs as soon as it adds the jar. So build it before that module is published.
`@SessionScope` and `@RequestScope` are the weakest reason: Vaadin apps mostly use
`@VaadinSessionScope` and `@UIScope`, which read Vaadin's current instances, already carried over.

## Why the app must name what to carry

The servlet API stores per-request data in request attributes, and the data mostly lives there
already: a `@RequestScope` bean is a request attribute, a `@SessionScope` one a session attribute.
The thread-local only points at the current request, for code deep in the stack that has no
request parameter, as Vaadin's own `VaadinRequest.getCurrent()` does. Async servlets have the same
gap: a request continued on another thread brings none of the app's thread-locals. The ecosystem
answered that with propagation libraries, not by giving up thread-locals.

Each filter can set its own, and nothing lists a thread's thread-locals. Copying the request
thread's whole `ThreadLocalMap` by reflection (loom's `--add-opens` already allows it) would also
copy state that belongs to that one thread: a `ReentrantReadWriteLock`'s per-thread hold counts, a
JDBC connection bound to its transaction, the container's own. So whoever owns a thread-local has
to name it.

## The proposal

A hook in the API, not a runner, so every runner carries the same (**One API, any runner**). Decided
2026-12-01, and the app sets it through a static setter on `UIFibers`. Called on the thread that
starts or wakes the UI fiber, it captures what to carry.
On the UI fiber's thread, what it captured opens as an `AutoCloseable`, closed before the next park.
Micrometer and OpenTelemetry already have that shape (`R_context_propagation_accessors`):

```java
() -> { ContextSnapshot s = factory.captureAll(); return s::setThreadLocals; }  // Micrometer
() -> { Context c = Context.current(); return c::makeCurrent; }                  // OpenTelemetry
```

README shows those two. No dependency on context-propagation, and no picking it up when it's on the
classpath either: that's magic to save the app one line. With context-propagation, the Observation
carries itself, and `RequestContextHolder`, `LocaleContextHolder` and the MDC each take one
`registerThreadLocalAccessor` line.

**How it's set.** A static setter on `UIFibers`, not `ServiceLoader`. The runner is an SPI, an
implementation the classpath chooses. The hook is the app's configuration, so it belongs in the app's
own code: `main()`, a `VaadinServiceInitListener`, or a Spring `@Bean` method. A setter takes a
lambda: the one-liners below go straight in, along with their parameters (MDC keys, a factory with
a key predicate) and any Spring beans the lambda captures. `D_spi_exactly_one`'s case against a setter
was that the runner becomes ambiguous; changing a hook only affects later captures, and a value
already captured restores itself. There is one hook, and `null` means carry nothing. An app that
needs two (Micrometer plus a plain OpenTelemetry agent) combines them in its lambda. The cost: the
hook is global for the class loader, so a test that sets it resets it afterwards.

**When.** `D_request_in_ui_fiber`'s reasoning settles it: capture at every wake, from the waker, and
keep nothing between wakes. These thread-locals point at the waker's request or span, so keeping the
last snapshot keeps a request the container has recycled. A background thread that wakes the UI
fiber passes on what it has itself, such as a job's span or its MDC, just as an access task sees no
request. The segment runs inside the waker's request, before its filters' `finally`, so whatever is
restored is still live. That makes the copy Spring's accessor takes for async handling unnecessary.

**Where.** At the request's own sites, alongside `CurrentRequest`: it is captured when the UI fiber
starts (`UIFibers.asUIFiber`) and by the waker (`WakeUp`), bound after a park, and cleared before
one (`UIFibers.awaitAnchored`).

**The cost.** A carried value is the waker's, one segment at a time. A value the UI fiber sets
itself for a carried key doesn't survive a dialog. A scope the UI fiber opens around a `confirm()`,
as in `try (var s = span.makeCurrent()) { confirm(); }`, interleaves wrongly with the per-segment
scopes.

**Test.** In the TCK: a thread-local set on the request thread is seen after `confirm()`, and is
gone after a background thread that has none wakes the UI fiber.

## Open questions

None left; ready to build.
