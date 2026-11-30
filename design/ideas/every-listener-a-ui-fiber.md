# Every listener a UI fiber: wrap each client-to-server invocation automatically

Today a listener that may block starts its UI fiber itself -
`button.addClickListener(e -> UIFibers.runLater(this::save))` - which is tedious, and a forgotten
wrap shows only when the dialog throws "runs no UI fiber". The idea: the library wraps every
client-to-server invocation in a UI fiber, so `if (confirm("Delete?")) delete();` works in any
listener as written. Brainstormed 2026-11-30: no fundamental flaw in the mechanism; the cost is that
every listener moves off the request thread, and with it the request's thread-locals.

Graduates if built: the hook and its gates to a `D_`, the per-invocation flow to doc comments, the
"no wrapping needed" story to README and APPROACHES.md. Rejected: a why-not line in
`D_run_until_park`.

## The hook

Vaadin offers one (`R_rpc_dispatch`): a `UidlRequestHandler` subclass whose `createRpcHandler()`
returns a `ServerRpcHandler` whose `getInvocationHandlers()` wraps every `RpcInvocationHandler`:

- `handle(ui, json)` runs inside `UIFibers.runUntilPark`;
- except `mSync`, handled in two steps - every value applied first, change events after: wrap the
  change-event `Runnable` its `handle()` returns, not `handle()` itself.

No wiring: a `VaadinServiceInitListener` in `META-INF/services` adds it through
`ServiceInitEvent.addRequestHandler()`, which runs ahead of the built-in one. It changes the thread
of every listener in the app, so it is opt-in (`Q_opt_in`).

**`runUntilPark`, not `runLater`.** `runLater` would run every listener after the response's UIDL
is built: every change pushed, an app without `@Push` broken even where nothing parks,
`@ClientCallable` results late. `runUntilPark` runs a listener that never parks to its end before
returning, as today; one that parks gets its dialog into the click's own response. Invocations keep
their order, and `D_input_exclusion` holds.

## What breaks

- **The request's thread-locals.** A UI fiber sees no request
  (`UIFibersTests.aUIFiberHasUIAndSessionButNoRequest`). Today that hits only code a developer
  wrapped; auto-wrapped, it hits every listener and the Vaadin code behind it
  (`R_access_task_no_request`):
  - plain `NavigationAccessControl` sees every router-link click as anonymous. Spring Boot apps are
    fine: Vaadin Spring reads the login from the `VaadinSession`;
  - `AuthenticationContext.logout()` without a request takes a roundtrip and logs out in the
    return-channel listener - a UI fiber itself now, so `doLogout`'s
    `VaadinServletRequest.getCurrent()` throws an NPE;
  - app code: cookies, `VaadinServletRequest.getCurrent()`, Spring's `RequestContextHolder`
    (`@SessionScope` and `@RequestScope` beans), the logging MDC, tracing contexts.

  The prerequisite: `Q_request_binding`.
- **Vaadin's frames park too, not only the app's.** What Vaadin does after the listener returns
  waits for the answer:
  - `UI.browserNavigate` answers the client router only after the `BeforeLeave` observers return
    (`R_rpc_dispatch`): one that parks leaves the client router unanswered until the user answers.
    Vaadin's own tool there is `event.postpone()` (`Q_navigation`).
  - `RpcInvocationEndedEvent` fires at the first park; a failure skips `RpcInvocationFailedEvent`,
    and its `ErrorEvent` loses the `StateNode` the `ErrorHandler` otherwise gets. Fixable: the hook
    reports the failure itself, the node in hand.
  - A component's own event firing is left half-done. A modal bounds that, the UI inert while it is
    open; a park without one - `parkAndAwait` on a progress bar - lets clicks into a `Grid` whose
    selection code is parked mid-event.
- **Explicit calls change meaning.** `runUntilPark(body)` in a listener now runs inline
  (`D_run_until_park`): it returns when `body` ends, not at its first park, so SB-Emulators'
  epilogue waits for the dialog. `runLater` keeps its meaning.
- **Every invocation pays for a UI fiber** - `Grid`'s `setRequestedRange`, an `EAGER` text field, a
  poll: a virtual thread under loom, a handoff to a pool thread under `platform-thread-runner.md`.
  It can't be lazy: a stack already running can't move into a UI fiber.

## What it doesn't reach

- **`@Push(transport = WEBSOCKET)`**: `PushHandler` makes its own `ServerRpcHandler`
  (`R_rpc_dispatch`). Refuse it loudly, as `SessionLockCheck` refuses an unwrapped lock
  (`Q_websocket_gate`).
- **What isn't RPC**: upload and download handlers, a first page load the bootstrap renders eagerly,
  a background thread's `ui.access`, attach and detach fired outside a listener. They keep calling
  `runLater` / `UIFibers.access`, and `checkInUIFiber`'s message still says so.
- **Karibu**: `_click()` fires straight into the element's listeners (`R_rpc_dispatch`), so a test
  wraps nothing. The TCK tests the hook by feeding the handler a hand-made UIDL message; an app's
  tests need a helper running `_click()` inside `runUntilPark` (`Q_karibu`).

## Our own `UI.access()`

`UIFibers.access(ui, body)` already is it, explicitly. A global one means overriding `UI.access` in
a UI subclass, set through the `UI` init parameter. It would reach upload success callbacks, which
Vaadin delivers through `ui.access()` (`R_rpc_dispatch`); but it also turns every signal effect into
a UI fiber, returns a `Future` done once the UI fiber is queued unless reimplemented, and clashes
with an app's own UI subclass. Leaning: keep it explicit.

## Open questions

- **`Q_request_binding`** - which request a UI fiber sees, if any. The prerequisite, and a problem
  today already: `ui.navigate()` inside a UI fiber meets plain `NavigationAccessControl` with no
  request. Answered in `request-in-ui-fibers.md`: the request of whoever started or last woke it.
- **`Q_opt_in`** - its own jar, whose `META-INF/services` entry is the switch, or a flag in the API
  jar? A jar is a dependency choice, as the runner is (`D_spi_exactly_one`).
- **`Q_navigation`** - wrap navigation (`navigation` RPCs and the UI's `ui-navigate` event) or leave
  it out? Needs a browser probe of a parked `BeforeLeaveObserver`: does the client router cope with
  a late answer through a push?
- **`Q_karibu`** - where the `_click()`-inside-`runUntilPark` helper lives: the API's test fixtures,
  or Karibu itself?
- **`Q_websocket_gate`** - refuse `WEBSOCKET` at UI init, reading
  `ui.getPushConfiguration().getTransport()`, or also catch a later `setTransport(WEBSOCKET)`?
