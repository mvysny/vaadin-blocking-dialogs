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
  thread-bound request found".
- The logging MDC: a filter's user or request id missing from the UI fiber's log lines.
- Tracing contexts: the UI fiber's database calls outside the request's span.

Every UI fiber has it today, and so has every `ui.access()` from a background thread in plain
Vaadin; `every-listener-a-ui-fiber.md` would make it every listener's. README's Limits says so.
Split off that idea 2026-12-01.

Graduates if built: the why to a `D_`, the hook to doc comments, README's Limits line rewritten to
what is carried over. Rejected: README's Limits line stays as it is.

## The proposal

Snapshot the thread-locals on the thread that starts or wakes the UI fiber, restore them around
the segment that follows, clear them after - as `D_request_in_ui_fiber` does for the request. In
the API, not a runner, so every runner carries the same (**One API, any runner**).

## Open questions

- **`Q_context_propagation`** - who says what to capture: a capture-and-restore hook in the API that
  the app registers, Micrometer's `context-propagation` library (`ContextSnapshot` and its
  `ThreadLocalAccessor`s, which may already cover Spring's and the MDC - unverified), or nobody, as
  README's Limits says today?
- **`Q_snapshot_when`** - at the start only, or at every wake, as the request? A background thread
  waking the UI fiber - a job's result - has none of the request's to give: keep the last snapshot,
  or none, as an access task sees none?
