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

**`runUntilPark`, not `runLater`.** `runLater` would run every listener after the response's UIDL
is built: every change pushed, an app without `@Push` broken even where nothing parks,
`@ClientCallable` results late. `runUntilPark` runs a listener that never parks to its end before
returning, as today; one that parks gets its dialog into the click's own response. Invocations keep
their order, and `D_input_exclusion` holds.

## The prototype

`vaadin-blocking-listeners` (`BlockingListeners`), on in `testapp-loom`.

- **Step A, 2026-12-01: the demo unchanged**, its listeners still calling `runLater`, now from
  inside a UI fiber. All 13 browser tests and the Karibu suite pass; the listeners run on
  `blocking-dialogs-ui-fiber-N` threads, the inert-dropped double click too.
- **Step B, 2026-12-01: the `runLater` wraps gone** from the demo's listeners, and with them
  `testapp-common` depends on the jar, so every app's demo has it. The Karibu tests click through
  `DemoTesting.click`, `_click()` inside `runUntilPark`, since replaced by Karibu 2.8.0's interceptor
  (`D_karibu_action_ui_fiber`). All 37 Karibu and 13 browser tests pass; only "Two UI
  fibers at once" still calls `runLater`, for its inner UI fiber. A click helper's failure - Karibu
  refusing a disabled button - then reached the `ErrorHandler`, failing the test only at its end;
  with the interceptor it fails at the test's line again.
- **Step C, 2026-12-01: a `BeforeLeaveObserver` that asks** - `LeaveView`'s "Leave without
  saving?", left by a server-side `navigate()` (Karibu) and by a menu click or Back (browser). All
  work, after two fixes for what a blocking observer upsets (`R_postponed_navigation`):
  - **The loading indicator ran until the user answered**, the client router waiting from
    `ui-navigate` on. The hook now sends `serverPaused()` when a `ui-navigate` invocation's UI fiber
    parks, as `browserNavigate` does for a postponed navigation. The hook's own: without it no
    client-router navigation runs in a UI fiber.
  - **No couldn't cancel.** `postpone()` alone strands the client router; `postpone()`, then
    `cancel()` after the dialog, leaves the page. Hence `BlockingDialogs.cancelNavigation(event)`
    (`D_cancel_navigation`), in the API since a `ui.navigate()` from a UI fiber needs it too, until
    Flow has an `event.cancel()` - vaadin/flow#21472, our use case commented there 2026-12-01.
  - The No browser test takes 9 s: a cancelled client navigation leaves a flag set that DramaFinder
    waits 2 s on after each action.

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
    Handled - step C: the hook pauses the router, `cancelNavigation` cancels.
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
  `ui.beforeClientResponse`; and a Karibu action still returns at the first park, its interceptor's
  `runUntilPark` started outside any UI fiber (`D_karibu_action_ui_fiber`). `runLater` keeps its
  meaning.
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
  wraps nothing. The TCK tests the hook by sending it UIDL requests (`BlockingListenersTests`); an
  app's tests install Karibu 2.8.0's `clientInvocationInterceptor`, running each action in
  `runUntilPark` (`D_karibu_action_ui_fiber`).

## Our own `UI.access()`

`UIFibers.access(ui, body)` already is it, explicitly. A global one means overriding `UI.access` in
a UI subclass, set through the `UI` init parameter. It would reach upload success callbacks, which
Vaadin delivers through `ui.access()` (`R_rpc_dispatch`); but it also turns every signal effect into
a UI fiber, returns a `Future` done once the UI fiber is queued unless reimplemented, and clashes
with an app's own UI subclass. Leaning: keep it explicit.

## To graduate

The mechanism is proven (the prototype above); left, in this order:

1. ~~**Test `mSync`**~~ - done 2026-12-01: Edge cases' "Auto-save" checkbox asks before turning
   off, its value a property sync; a browser test and two Karibu ones. The
   browser test fails with the `mSync` branch unwrapped.
2. ~~**Test the hook itself, per runner**~~ - done 2026-12-01: the TCK's `BlockingListenersTests`
   sends UIDL requests through the service's request handlers - an event, a parking one, two
   property syncs in one request, values applied first and each change event its own UI fiber - and
   fires a `UIInitEvent` at a `WEBSOCKET` UI.
3. **Decide `RpcInvocationFailedEvent`**: a listener's failure reaches the `ErrorHandler`, but the
   event never fires and the `ErrorEvent` lacks the `StateNode`. The hook reporting it, or a limit.
4. **Decide Vaadin 24**: the jar needs 25+ (`RpcInvocationHandler` takes Jackson 3's `JsonNode`
   since 25.0), the API 24+. README says 25+, or a 24 variant.
5. **Publish**: `configureMavenCentral`; AGENTS.md's package convention gains
   `com.github.mvysny.blockingdialogs.listeners`, its module line loses "not yet published".
6. **A `D_`**: why the RPC dispatch, `runUntilPark` not `runLater`, an opt-in jar, `WEBSOCKET`
   refused, the router paused; why not our own `UI.access()`.
7. **README**: the jar, "listeners block as written"; Vaadin 25+, no pure `WEBSOCKET`; the limits
   that stay - what isn't RPC still calls `runLater` / `UIFibers.access`, an explicit `runUntilPark`
   runs inline, a UI fiber per invocation, a park without a modal leaves a component's event
   half-done. And how Karibu tests install the interceptor, as `DemoTest` does, saying "only with
   the listeners jar" (`D_karibu_action_ui_fiber`): Karibu 2.8.0+,
   `KaribuConfig.setClientInvocationInterceptor((invocation, proceed) -> UIFibers.runUntilPark(proceed))`
   before `MockVaadin.setup()`, whose first navigation is an invocation too, and `DIRECT` again after
   `tearDown()`, a global; after a dialog's answer, a `clientRoundtrip()` resumes the listener.
8. **APPROACHES.md**: the hook as one more way to block a listener.

Then delete this file. Not blockers, documented limits: the thread-locals (an idea of its own),
SB-Emulators' epilogue, the per-invocation cost.

## Open questions

None left.
