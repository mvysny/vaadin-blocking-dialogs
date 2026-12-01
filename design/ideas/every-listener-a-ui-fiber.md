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
`ServiceInitEvent.addRequestHandler()`, which runs ahead of the built-in one. It overrides no
`VaadinService` method, so it composes with any service subclass - loom's, which overrides
`getSessionLock` alone, and Spring's (`R_service_init_listeners`). It changes the thread
of every listener in the app, so it is opt-in: a jar of its own, on the API alone, whose
`META-INF/services` entry is the switch - a dependency choice, as the runner is
(`D_spi_exactly_one`). Named `vaadin-blocking-listeners`, for what the app gains; not
`vaadin-uifiber-listeners`, since the `uifiber` modules are the runner side.

## The prototype

`vaadin-blocking-listeners` (`BlockingListeners`), on in `testapp-loom`.

- **Step A, 2026-12-01: the demo unchanged**, its listeners still calling `runLater`, now from
  inside a UI fiber. All 13 browser tests and the Karibu suite pass; the listeners run on
  `blocking-dialogs-ui-fiber-N` threads, the inert-dropped double click too.
- **Step B, 2026-12-01: the `runLater` wraps gone** from the demo's listeners, and with them
  `testapp-common` depends on the jar, so every app's demo has it. The Karibu tests click through
  `DemoTesting.click`, `_click()` inside `runUntilPark` (`Q_karibu`). All 37 Karibu and 13 browser
  tests pass; only "Two UI fibers at once" still calls `runLater`, for its inner UI fiber. A click
  helper's failure - Karibu refusing a disabled button - now reaches the `ErrorHandler`, failing the
  test only at its end.
- **Step C, 2026-12-01: a `BeforeLeaveObserver` that asks** - `LeaveView`, "Leave without saving?",
  `event.postpone()` on No - and browser tests clicking away from it (`Q_navigation`). Server-side
  `navigate()` works both ways (Karibu). The client router's, a side-nav click or Back, half works:
  - **Yes navigates**, once answered. But the router waits for `serverConnected` from the moment it
    sends `ui-navigate` (`Flow.js` `flowNavigate`, `loadingStarted()`), so `connectionState` reads
    `loading` all the while the dialog asks: the loading indicator runs, and DramaFinder's
    wait-after-click times out at 30 s. **Fixed:** a `ui-navigate` invocation whose UI fiber parks
    gets `this.serverPaused()` on the UI's wrapper element, as `browserNavigate` sends for a
    postponed navigation; the state reads `connected` while the dialog asks, and Yes still
    navigates.
  - **No strands the router.** A postponed navigation answers `serverPaused`, which stops the
    indicator but resolves nothing; the next side-nav click queues behind it and never asks.
    `ContinueNavigationAction.cancel()` would send `serverConnected(true)`, but only once the Router
    has set its references, after the observer returns: called inside it, `cancel()` just clears the
    postponement, and the navigation goes on - `action = event.postpone(); if (confirm(..))
    action.proceed(); else action.cancel();` leaves the page on No (Karibu, 2026-12-01). Flow
    expects an observer to return before the user answers; a blocking one is ours to bridge.
    Flow knows: vaadin/flow#21472, `event.postpone().cancel()` in the observer, where the
    maintainers lean to a new `event.cancel()` (also #10095); our use case commented there
    2026-12-01. Until a release has it, the fallback: `if (!confirm(..)) event.postpone();`, the
    hook cancelling a navigation whose UI fiber parked and that ended postponed.

  Both are the hook's own: without it no client-router navigation runs in a UI fiber. Today's
  blocking observer - a `ui.navigate()` from a wrapped listener - has no router waiting, and a No's
  left-over postponement is cleared by the next navigation before its observers run
  (`AbstractNavigationStateRenderer.handle`, `clearContinueNavigationAction`).

**`runUntilPark`, not `runLater`.** `runLater` would run every listener after the response's UIDL
is built: every change pushed, an app without `@Push` broken even where nothing parks,
`@ClientCallable` results late. `runUntilPark` runs a listener that never parks to its end before
returning, as today; one that parks gets its dialog into the click's own response. Invocations keep
their order, and `D_input_exclusion` holds.

## What breaks

- **The request's thread-locals.** A UI fiber runs on a thread of its own. Vaadin's request and
  response follow it (`D_request_in_ui_fiber`), so plain `NavigationAccessControl` sees the user on
  a router-link click, and `AuthenticationContext.logout()` finds its request
  (`R_access_task_no_request`). Other libraries' thread-locals don't - Spring's
  `RequestContextHolder`, the logging MDC - a gap every UI fiber has today, in
  `thread-locals-into-ui-fibers.md`. Auto-wrapped, it hits every listener rather than the ones a
  developer chose to wrap.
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
- **An explicit `runUntilPark` takes its inline branch.** A listener now runs in a UI fiber, so
  `runUntilPark(body)` there runs `body` inline to its end, as its javadoc promises: the listener's
  next line runs once the user answers, not at the first park, and `body`'s exceptions reach the
  listener rather than the `ErrorHandler` - a dead wait's too, so it doesn't go on. SB-Emulators' epilogue
  (`D_run_until_park`) then misses the response that shows the dialog, unless it moves into
  `ui.beforeClientResponse`; and Karibu, wrapping nothing, still returns at the first park
  (`Q_karibu`). `runLater` keeps its meaning.
- **Every invocation pays for a UI fiber** - `Grid`'s `setRequestedRange`, an `EAGER` text field, a
  poll: a virtual thread under loom, a handoff to a pool thread under `platform-thread-runner.md`.
  It can't be lazy: a stack already running can't move into a UI fiber.

## What it doesn't reach

- **`@Push(transport = WEBSOCKET)`**: `PushHandler` makes its own `ServerRpcHandler`, while the
  client still sends over XHR until the socket connects (`R_rpc_dispatch`) - some listeners wrapped,
  some not. Refused loudly, as `SessionLockCheck` refuses an unwrapped lock: a `UIInitListener`
  throws on `ui.getPushConfiguration().getTransport()`, by then `@Push`'s (`R_rpc_dispatch`). The
  app's own later `setTransport(WEBSOCKET)` goes uncaught. Every other transport - `WEBSOCKET_XHR`, `@Push`'s default, `LONG_POLLING`, `SERVER_SENT_EVENTS` -
  sends through the hook.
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

- **`Q_navigation`** - wrap navigation (`navigation` RPCs and the UI's `ui-navigate` event) or leave
  it out? Needs a browser probe of a parked `BeforeLeaveObserver`: does the client router cope with
  a late answer through a push?
- **`Q_karibu`** - where the `_click()`-inside-`runUntilPark` helper lives: the API's test fixtures,
  or Karibu itself?
