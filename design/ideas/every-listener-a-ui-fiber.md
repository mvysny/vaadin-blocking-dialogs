# Every listener a UI fiber: what's left before the jar ships

`vaadin-blocking-listeners` runs every client-to-server invocation in a UI fiber, so a listener
blocks as written - built and tested 2026-12-01: the why in `D_blocking_listeners`, the flow in
`BlockingListeners`' doc comment, its tests in the TCK's `BlockingListenersTests` and the demo, which
depends on the jar. Left, in this order; then delete this file.

1. **Decide `RpcInvocationFailedEvent`.** `RpcInvocationEndedEvent` fires at the first park; a
   listener's failure reaches the `ErrorHandler`, but `RpcInvocationFailedEvent` never fires and the
   `ErrorEvent` lacks the `StateNode` the `ErrorHandler` otherwise gets (`R_rpc_dispatch`). Fixable:
   the hook reports the failure itself, the node in hand. Or a limit.
2. **Decide Vaadin 24**: the jar needs 25+ (`RpcInvocationHandler` takes Jackson 3's `JsonNode`
   since 25.0), the API 24+. README says 25+, or a 24 variant.
3. **Publish**: `configureMavenCentral`; AGENTS.md's package convention gains
   `com.github.mvysny.blockingdialogs.listeners`, its module line loses "not yet published".
4. **README**: the jar, "listeners block as written"; Vaadin 25+; and the limits that stay:
   - **No pure `WEBSOCKET`**: refused at UI init; the app's own later `setTransport(WEBSOCKET)` goes
     uncaught. `WEBSOCKET_XHR`, `@Push`'s default, `LONG_POLLING` and `SERVER_SENT_EVENTS` work.
   - **What isn't RPC** still calls `runLater` / `UIFibers.access`: upload and download handlers, a
     first page load the bootstrap renders eagerly, a background thread's `ui.access`, attach and
     detach fired outside a listener.
   - **Other libraries' thread-locals** - Spring's `RequestContextHolder`, the logging MDC - follow
     a listener into its UI fiber only through the app's `ThreadLocalCarrier`
     (`D_thread_local_carrier`); Vaadin's request follows on its own (`D_request_in_ui_fiber`).
   - **An explicit `runUntilPark` in a listener runs inline**: its next line runs once the user
     answers, and `body`'s exceptions reach the listener. An epilogue after it, as SB-Emulators'
     (`D_run_until_park`), misses the response that shows the dialog unless it moves into
     `ui.beforeClientResponse`.
   - **A park without a modal leaves a component's event half-done**: `parkAndAwait` on a progress
     bar lets clicks into a `Grid` whose selection code is parked mid-event.
   - **A UI fiber per invocation** - `Grid`'s `setRequestedRange`, an `EAGER` text field, a poll: a
     virtual thread under loom, a handoff to a pool thread under `platform-thread-runner.md`.
   - **Karibu tests** install the interceptor, as `DemoTest` does, saying "only with the listeners
     jar" (`D_karibu_action_ui_fiber`): Karibu 2.8.0+,
     `KaribuConfig.setClientInvocationInterceptor((invocation, proceed) -> UIFibers.runUntilPark(proceed))`
     before `MockVaadin.setup()`, whose first navigation is an invocation too, and `DIRECT` again
     after `tearDown()`, a global; after a dialog's answer, a `clientRoundtrip()` resumes the listener.
5. **APPROACHES.md**: the hook as one more way to block a listener.
