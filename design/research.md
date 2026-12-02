# Research — the stack: Vaadin Flow's session lock and push, and the JDK's virtual threads

What the things we don't own actually do. About *them*, never us: a sentence starting "we chose"
is a `D_`. `## R_<slug> — <title>`, one claim per bullet, one provenance marker per claim —
**[docs]**, **[src]**, **[verified <date>, <version>]**, **[unverified]** (a hypothesis; a design
built on it says so). A claim is earned by its provenance, or by having cost real work to find
out. Checked against Vaadin 25.2 and JDK 21 / 24 / 25; a version-sensitive claim names the version
it was seen on. Cite by slug, `R_<slug>`, never by position; `grep '^## R_' design/research.md` is
the index. When you have written an entry, re-read it against the one above for consistency; a
marker already says where a claim came from, so the prose doesn't repeat it.

---

## R_unlock_pushes — `VaadinSession.unlock()`: the ultimate release flushes and pushes

- UI changes reach the browser when the session lock drops to hold count 0, not when the request
  completes: the ultimate `VaadinSession.unlock()` runs the pending `UI.access()` tasks, then calls
  `ui.push()` on every UI whose push mode is `AUTOMATIC`. **[src, Vaadin 25.2.6]**
- A platform thread that calls `unlock()` `getHoldCount()` times in the middle of a listener gets
  its pending changes, an open dialog included, pushed to the browser. **[verified 2026-09-01,
  Vaadin 25.2.6, JDK 25]**
- `Condition.await()` on the session's `ReentrantLock` releases the whole hold count through AQS,
  never running `VaadinSession.unlock()` — so it drains nothing and pushes nothing. **[src]**
- Calling `ui.push()` just before `await()` makes up for it (the lock is still held there, and
  `push()` drains the access queue itself). **[unverified]**
- Without `@Push` nothing is pushed; the changes wait for the client's next request. **[src]**
- The pending tasks and the push both run *before* `getLockInstance().unlock()` really releases
  the lock, so a request queued on the lock sees their effects — an `access` task that opens a modal
  dialog has it open before the next request is handled. **[src, Vaadin 25.3.0]**
- A push's UIDL runs the pending `ui.beforeClientResponse(...)` executions, just as a response's
  does: `AtmospherePushConnection` and the request both go through `UidlWriter.createUidl`, whose
  `encodeChanges` calls `StateTree.runExecutionsBeforeClientResponse()` first. **[src, Vaadin 25.3.0]**
- `session.access()` from a thread that finds the lock free takes it and releases it at once
  (`ensureAccessQueuePurged`), so that thread drains the whole queue — a background thread can end
  up running other threads' access tasks. **[src, Vaadin 25.3.0]**

## R_async_push_no_response — Flow's client: an async push never ends a request

- The client keeps one request outstanding: `MessageSender.sendInvocationsToServer` postpones
  while `RequestResponseTracker.hasActiveRequest()`. **[src, Vaadin 25.2.6]**
- Only `MessageHandler.endRequestIfResponse` clears it, and only for a message without
  `meta.async`; `ui.push()` always sends `createUidl(ui, async=true)`. `stopLoading()` sits in the
  same branch. **[src]**
- Parking the *request* thread after a manual unlock: the dialog renders, but the loading indicator
  spins forever and the click waits in the browser ("Postpone sending invocations to server because
  of active request") until the parked request responds. Same on `WEBSOCKET` and `WEBSOCKET_XHR`.
  **[verified 2026-09-01, Vaadin 25.2.6, Firefox]**
- Handing the listener's code to a worker platform thread works: the request responds normally,
  the worker locks, opens the dialog, unlocks and parks; the click arrives as an ordinary request,
  no spinner, and the worker resumes on its own stack. **[verified 2026-09-01, Vaadin 25.2.6]**
- Pushing with `async=false` to fake a response breaks later: the parked request's real response
  still arrives, and the client's `endRequest()` with no request active throws
  `IllegalStateException`. **[src]**

## R_vt_pinning — JDK 21-23: a virtual thread parked inside a monitor pins its carrier

- Before JEP 491 (JDK 24) a virtual thread that parks while holding a monitor cannot unmount; it
  falls through to `parkOnCarrierThread()` and blocks its carrier. **[docs]**
- With the carrier inside `UI.access()` holding the session lock, that is a deterministic deadlock:
  no response, no dialog, the session stuck for good. Any monitor above the park triggers it,
  JDK-internal ones included (`AbstractPreferences.put()` is `synchronized`). **[verified, Temurin
  21.0.11 hangs; Temurin 24.0.2 and OpenJDK 25.0.4 work — vaadin-loom#2]**
- `-Djdk.tracePinnedThreads=full` prints the pinning stack on 21-23; JDK 24 removed the flag.
  **[docs]**

## R_vt_scheduler — running virtual threads on a scheduler of our own

- No public API sets a virtual thread's scheduler (JDK-8308541); the package-private
  `java.lang.ThreadBuilders$VirtualThreadBuilder(Executor)` constructor does, through
  `setAccessible` and `--add-opens java.base/java.lang=ALL-UNNAMED`. **[src]**
- The hack works on Oracle OpenJDK, Corretto and Temurin 21 / 24 / 25. **[verified, vaadin-loom's CI
  matrix]**
- A continuation cannot run on a virtual carrier: `WrongThreadException` at
  `VirtualThread.runContinuation`. **[verified, vaadin-loom]**
- `start()` on a platform thread hands the first continuation to the scheduler synchronously
  (`submitRunContinuation` → `scheduler.execute`), and nothing after it assumes it hasn't run: the
  scheduler may run it right there, and `start()` returns at its first unmount or end. **[src, JBR
  25.0.4; verified, `LoomUIFiberRunnerTest`]**
- The same from a virtual thread: `start()` calls `scheduler.execute` on the caller. So does an
  unpark, on the unparking thread. **[verified, JBR 25.0.4, `VirtualDrainerTests`]**
- `Thread.ofVirtual()` inside such a thread inherits its scheduler; `Thread.ofPlatform()` and
  `new Thread()` don't. **[verified, JDK 25, vaadin-loom]**
- `ExecutorService.shutdownNow()` interrupts parked virtual threads, and the interrupt unparks them
  through the scheduler — which is called during close, and from `jcmd Thread.dump_to_file`.
  **[verified, vaadin-loom#1]**

## R_vt_lock_identity — `ReentrantLock` on a virtual thread whose carrier holds it

- `ReentrantLock` keys ownership on `Thread` identity, so a virtual thread mounted inside its
  carrier's `UI.access()` sees `isHeldByCurrentThread() == false`. **[src]**
- The virtual thread can never take that lock itself. With a carrier that ends its access task at
  every unmount, trying recurses until `StackOverflowError`: every release unparks it, which
  resubmits its continuation through `ui.access()`, whose `unlock()` releases again. **[verified,
  vaadin-loom#3]**
- With a carrier that waits out the unmount holding the lock, trying deadlocks the session.
  **[verified 2026-09-25, JBR 25.0.4 — `LoomSessionLockTest`]**
- `hasQueuedThreads()` and friends are `final`, so a delegating wrapper reports an empty queue;
  `VaadinService.isUIActive()` loses the grace period it grants a UI whose lock has waiters. **[src]**
- The session lock is stored under the attribute `getServiceName() + ".lock"`
  (`getLockAttributeName()` is private), created under `synchronized (VaadinService.class)`, and
  `VaadinSession.refreshLock()` asserts the instance never changes. **[src]**

## R_preserve_migration — F5 on a `@PreserveOnRefresh` route: dialogs move at once, the view later

- `AbstractNavigationStateRenderer.disconnectElements` removes the preserved chain's root from the
  old UI, moves the old UI's other children to the new one (`moveElementsFrom`), then calls
  `prevUi.close()`; the chain re-attaches later in that navigation. **[src, Vaadin 25.3.0 and Flow
  24.10.19, the same code]**
- Each moved child (dialog, notification) is detached, then appended to the new UI in the same
  call; its attach listeners see `isInitialAttach() == true`. **[src, Vaadin 25.3.0 and Flow
  24.10.19, the same code]**
- With a push connection, `UI.close()` runs the pending access tasks: a `session.access` queued on
  detach runs inside `disconnectElements`, and sees a moved dialog attached, the chain detached.
  **[verified 2026-09-24, Vaadin 25.3.0, Karibu 2.7.3]**
- `UI.close()` is the same code in Flow 24.10.19. **[src]**
- When the window name is not known yet, the navigation first fetches it in a round trip; until
  then the chain stays on the old UI. **[src, Vaadin 25.3.0]**
- The unload beacon does not close the old UI of a preserved view, so a closed tab of a preserved
  route lingers until the missed-heartbeat timeout (`R_session_destroy_detaches`), a UI fiber
  parked in it too. **[unverified in a browser; Karibu 2.7.3's `MockBrowser.closeTab` models it]**
- Karibu 2.7.1+ reproduces this order in `MockPage.reload()` (karibu-testing#207). **[docs]**

## R_session_destroy_detaches — session destroy detaches every UI's tree

- `VaadinService.fireSessionDestroy` runs as a `session.access` task: per UI `ui.close()`, then
  `session.removeUI(ui)` → `UIInternals.setSession(null)` → the UI root node's `setParent(null)`, so
  detach listeners fire for the whole tree; then the destroy listeners. **[src, Vaadin 25.3.0]**
- A `session.access` queued from such a detach listener runs in the same pass:
  `runPendingAccessTasks` polls the queue until it is empty. **[src, Vaadin 25.3.0]**
- A closed tab reaches `removeUI` too, via `removeClosedUIs` — at once on the unload beacon,
  otherwise after the missed-heartbeat timeout (3 × the 5-minute default interval). **[docs]**
- `removeClosedUIs` removes each closed UI inside its own `ui.accessSynchronously`, so detach
  listeners see the closing UI as `UI.getCurrent()`, whichever tab's request reaps it. **[src, Vaadin
  25.3.0]**

## R_undeploy_sessions — stopping a webapp: the servlets go first, and the sessions may never be destroyed

- Tomcat's `StandardContext.stopInternal` stops the servlets - `VaadinServlet.destroy()`, so the
  `VaadinService`'s destroy listeners - before the filters, the session manager, the application
  listeners and the class loader: at service destroy every session is still live, its lock usable.
  **[src, Tomcat 11.0.29]**
- Tomcat's `StandardManager` persists sessions on stop only with a `pathname`, `null` by default:
  then it passivates and serializes each, and expires it with `expire(false)`, which fires no
  `sessionDestroyed` and no `valueUnbound` - so Vaadin never destroys the session. Without a
  `pathname` it `expire()`s each with notification, after the servlets are gone. **[src, Tomcat
  11.0.29]**
- Jetty, as Vaadin Boot 13.8 runs it, stops without destroying the sessions: a UI fiber parked on a
  dialog stays parked past the server's stop. **[verified 2026-12-02, Jetty 12.1.15 —
  `PlatformUndeployTest` with `ServiceDestroyCleanup` unregistered]**

## R_thread_cost — what a platform thread costs to start, and to keep parked

- Starting a platform thread and joining it takes 140-200 µs; a cached `ThreadPoolExecutor`'s
  `submit()` + `get()` 20-40 µs; a virtual thread's start + join 20 µs; a turn passed to a live
  platform thread and back 18 µs. Runs on the VM differed
  by up to 70%. **[verified 2026-12-02, JDK 25, an 8-vCPU VM, a throwaway benchmark]**
- A parked platform thread keeps committed the deepest stack it reached before the park: a stack
  page once touched stays committed. **[verified 2026-12-02, JDK 25, native memory tracking]**
- The committed stack per parked thread falls with the count - 66 KB each at 2,000 parked threads,
  31 KB at 10,000, each parked a few frames below a Vaadin listener. **[verified 2026-12-02, JDK
  25, native memory tracking, `FiberCostTest`]**
- The fall is the JIT's: the first threads run their frames interpreted, which are larger than
  compiled ones. **[unverified]**
- Of the default `-Xss`, 1 MB, only what is touched is committed; the rest is reserved address
  space. **[verified 2026-12-02, JDK 25, native memory tracking]**

## R_jetty_virtual_requests — Vaadin Boot's Jetty serves every UIDL request on a virtual thread

- Vaadin Boot by default, on JDK 21+, hands Jetty's `QueuedThreadPool` a
  `newVirtualThreadPerTaskExecutor()` as its virtual-threads executor;
  `useVirtualThreadsIfAvailable(false)` leaves it out. **[src, Vaadin Boot 13.8]**
- So configured, Jetty served every UIDL request of the demo's browser tests - each click, each
  value change, with `@Push` over `WEBSOCKET_XHR` - on a virtual thread. **[verified 2026-12-02,
  Jetty 12.1.15, Vaadin 25.3.7, JBR 25.0.4 — `RequestThreads` in `BrowserDemoTest`]**

## R_vt_unmount_ends_segment — loom: every unmount returns a virtual thread's continuation to its carrier, not only a park

- `VirtualThread.runContinuation` returns at *any* unmount — a socket read (a JDBC query),
  `Thread.sleep`, `Thread.yield`, a park — with `afterYield` / `afterDone` already run, so the
  thread's state is settled by then. **[src, JDK 21 and 25]**
- So a carrier that runs it as a `session.access` task and returns with it drops the session lock
  mid-IO: another request ran between two statements, a second thread took the lock mid-read, and
  a double click got in before the first dialog. **[verified 2026-09-24, Vaadin 25.3.0, Karibu
  2.7.3, JBR 25.0.4 — the probe that became `KeepsTheLockTests`]**
- The wake-up comes through the same scheduler, from the waking thread — or from the carrier
  itself, inside the returning `runContinuation`, when an unpark beats the park (`afterYield`) and
  on every `Thread.yield()`. **[src, JDK 25]**
- `Thread.getStackTrace()` of an unmounted virtual thread on a scheduler of our own returns its
  suspended stack. **[verified 2026-09-25, JBR 25.0.4 — `LockHoldWatchdogTest`]**
- `jstack` / `jcmd Thread.print` list platform threads only; virtual threads take
  `jcmd <pid> Thread.dump_to_file`. **[docs, JEP 444]**
- A contended `ReentrantLock`, `BlockingQueue.take()` and `synchronized` on JDK 24+ unmount too;
  file IO does not (the JDK pins the carrier for it). **[unverified]**

## R_service_init_listeners — `VaadinServiceInitListener`: ServiceLoader finds it under Spring too; a session listener's throw is only logged

- `DefaultInstantiator.getServiceInitListeners()` is `ServiceLoader.load(VaadinServiceInitListener
  .class, service.getClassLoader())`. **[src, Vaadin 25.2.6; flow 2.4 alike]**
- `SpringInstantiator` returns those first, then every `VaadinServiceInitListener` bean, then a
  bridge that publishes `ServiceInitEvent` to `@EventListener`s. **[src, vaadin-spring 25.2.7; the
  same concat since 12.0, Vaadin 14]**
- A class both in `META-INF/services` and a `@Component` is two instances, both getting
  `serviceInit()`; the ServiceLoader one isn't Spring-managed, its `@Autowired` fields `null`. No
  code path drops a session listener because the file exists. **[src, flow 2.4 and 25.2.6]**
- In a Spring Boot fat jar the service's classloader sees `BOOT-INF/lib`, so a library jar's
  `META-INF/services` is found. **[unverified]**
- `SpringVaadinServletService` overrides no request-handler method, so a listener's
  `addRequestHandler()` lands ahead of the built-in handlers as without Spring. **[src, vaadin-spring
  25.4.0-beta2]**
- A `SessionInitListener` that throws doesn't fail the session: the exception goes to
  `session.getErrorHandler()` (`DefaultErrorHandler` logs it), and the session and the remaining
  listeners carry on. **[src, Vaadin 25.2.6 `onVaadinSessionStarted`; 25.3.0 through
  `VaadinServiceEventBus.fireEvent(event, sessionErrorHandler(session))`]**
- An `Error` gets past both that catch and `handleRequest`'s, so the request fails. The session is
  stored before the listeners run, so the next request of that HTTP session finds it and skips
  them. **[src, Vaadin 25.3.0]**
- Karibu's `MockVaadin.setup()` fires the session init listeners itself, without that catch, so
  there the throw fails `setup()`. **[src, Karibu 2.7.3]**

## R_rpc_dispatch — how a UIDL request reaches a listener, and where it can be wrapped

- `ServerRpcHandler.handleInvocations` applies every `mSync` property value of a request first,
  then fires their change events, then handles the other invocations in order. Each is bracketed by
  `RpcInvocationStartedEvent` / `EndedEvent`; a throw goes to the `ErrorHandler` as an `ErrorEvent`
  carrying the invocation's `StateNode`. **[src, Vaadin 25.3.7]**
- One invocation's started, failed (only on a throw, new in 25.3) and ended events fire on one
  thread, in that order, so a listener may time it in a `ThreadLocal`; they report the time spent
  holding the session lock. **[src, Vaadin 25.3.9]**
- `ServerRpcHandler.getInvocationHandlers()`, documented as overridable, and
  `UidlRequestHandler.createRpcHandler()` are protected. **[src]**
- Request handlers added through `ServiceInitEvent.addRequestHandler()` run before the built-in
  ones: `VaadinService.init` appends them, then reverses the list. **[src]**
- With `@Push(transport = WEBSOCKET)` client messages arrive in `PushHandler`'s private
  `receiveCallback`, which calls `new ServerRpcHandler()` itself. **[src]**
- The client picks per message: the socket once connected over `websocket` without
  `alwaysXhrToServer`, else an XHR to `UidlRequestHandler` - so `WEBSOCKET` before its socket
  connects or after a fallback, and always `WEBSOCKET_XHR` (the default), `LONG_POLLING` and 25.3's
  `SERVER_SENT_EVENTS`. **[src]**
- `@Push`'s transport is set before `UIInitEvent` fires. **[src]**
- `UI.browserNavigate` answers the client router (`serverConnected` / `serverPaused`) only once
  `renderViewForRoute`, and every `BeforeLeave` / `BeforeEnter` observer with it, has returned. **[src]**
- A modal makes the UI element inert (`UIInternals.updateInert`), and `AbstractRpcInvocationHandler`
  drops an invocation on an inert node unless its listener `allowInert()`s. **[src]**
- `InMemoryUploadHandler`, `AbstractFileUploadHandler` and `ElementEffect` call `ui.access()`
  themselves. **[src]**
- Karibu's `_click()` fires the DOM event straight into the element's `ElementListenerMap`, never
  through `ServerRpcHandler`. **[src, Karibu 2.7.3]**

## R_karibu_client_invocation — Karibu 2.8.0: a hook around each simulated user action

- `KaribuConfig.clientInvocationInterceptor` runs around each action the browser would send as an
  RPC - a DOM event, a component event or value from the client, a router link, a grid selection,
  a UI's first navigation unless the server loads it eagerly - after Karibu's own checks: a disabled
  button still fails at `_click()`. **[src, Karibu 2.8.0]**
- Upload's request-side `StartedEvent` and `SucceededEvent` run outside it, its `AllFinishedEvent`
  inside. **[verified 2026-12-01, Karibu 2.8.0, Vaadin 25.3.7]**
- With any interceptor but `DIRECT`, a failure the action hands to the session's `ErrorHandler` -
  as `runUntilPark` does outside a UI fiber - is thrown from the helper. **[verified 2026-12-01]**
- A helper called on a thread other than the one that ran `MockVaadin.setup()` - inside a
  hand-made `runUntilPark(() -> _click(button))` - is no invocation, and runs its action as 2.7.3
  did; a reload or session close that action requests is unsupported. **[src; the demo's F5 tests
  pass so, verified 2026-12-01]**
- `MockVaadin.runAsClientInvocation(action)` runs the test's own call into the app through the
  interceptor. **[src]**

## R_batched_clicks — two clicks in one request: the modal the first opens can't drop the second

- Flow's client sends its queued invocations on a 0 ms timeout (`ServerRpcQueue.flush`,
  `TrackingScheduler.scheduleDeferred`): clicks fired before it runs share one request. **[src,
  Vaadin 25.3.7]**
- Inertness is resolved only as the response is written - `InertData` caches it in
  `collectChanges` - so an invocation later in the request that opened a modal still runs. **[src]**
- Playwright's `dblclick()` fires both clicks before that timeout: both listeners ran, 3 ms apart on
  one request thread, and two dialogs opened. A click fired after it, the request in flight, waits
  in the client and is dropped as inert. **[verified 2026-12-01, Vaadin 25.3.7, Playwright 1.65.1's
  Chromium]**

## R_confirm_dialog_close — `ConfirmDialog`: how each way of closing reaches the server, on Vaadin 24 and 25

- Escape dispatches `cancel`, then sets `opened = false` - with the Cancel button shown or hidden,
  unless `noCloseOnEsc`. Each button does the same with its own event; an outside click doesn't
  close it. **[src, `@vaadin/confirm-dialog` 24.10.11 and 25.3.7]**
- Flow's `CancelEvent`, `ConfirmEvent` and `RejectEvent` are `@DomEvent`s of those names. **[src,
  Vaadin 24.10.15 and 25.3.7]**
- Vaadin 25 syncs `opened` from the client - `isOpened()` is `@Synchronize("opened-changed")` - so
  a click's `opened = false` arrives as an `mSync`, its change user-originated and handled ahead of
  the click's own event (`R_rpc_dispatch`). **[src, Vaadin 25.3.7]**
- Vaadin 24 doesn't sync it: the dialog's own `opened-changed` DOM listener, filtered to `false`,
  calls `close()` after the click's event, so that change is not user-originated. **[src, Vaadin
  24.10.15]**
- `ConfirmDialog.ClosedEvent` - the `closed` DOM event, after the closing animation - is new in 25.
  The auto-added dialog leaves the UI at `closed` on 25, at the server's `opened = false` on 24
  (`OverlayAutoAddController`). **[src, Vaadin 24.10.15 and 25.3.7]**

## R_postponed_navigation — `BeforeLeaveEvent.postpone()`: its action works only once the observer has returned

- `postpone()` only stores a new `ContinueNavigationAction` in the event;
  `AbstractNavigationStateRenderer.executeBeforeLeaveNavigation` hands it its references,
  `setReferences(this, event)`, once `beforeLeave()` has returned still postponed. **[src, Vaadin
  25.3.7]**
- Without them, `proceed()` and `cancel()` both only clear the postponement, so the navigation goes
  ahead: `cancel()` inside a blocking observer left the page. **[verified 2026-12-01, Vaadin 25.3.7,
  Karibu]**
- With them, `cancel()` sends the client router `serverConnected(true)` and the user stays;
  `proceed()` sends `serverConnected(false)` and resumes the navigation. **[src]**
- The client router shows loading from sending `ui-navigate` until `serverConnected` or
  `serverPaused` (`Flow.js`, `flowNavigate`). `UI.browserNavigate` sends one once the observers
  return: for a postponed navigation `serverPaused`, which stops the indicator and leaves the
  navigation pending. **[src]**
- The next navigation clears a left-over postponement before its observers run (`handle()`,
  `clearContinueNavigationAction`). **[src]**
- A prevented client navigation leaves `window.Vaadin.Flow.navigation` set - only `fireNavigated()`,
  after a completed one, deletes it - so DramaFinder waits its 2 s navigation timeout after every
  action until the next completed navigation. **[src, `Flow.tsx`; verified 2026-12-01, DramaFinder
  2.2.4]**

## R_access_task_no_request — an access task sees no request; who copes with that

- `VaadinService.runPendingAccessTasks` calls `CurrentInstance.clearAll()`, then
  `setCurrent(session)`, before each task: `VaadinRequest.getCurrent()` is `null` in every
  `UI.access()` task, even one a request thread drains at its own ultimate unlock. **[src, Vaadin
  25.3.7]**
- `NavigationAccessControl.beforeEnter` reads `VaadinRequest.getCurrent()`; with `null` there is no
  principal and no role, so the user counts as anonymous: a protected target forwards to the login
  view or reroutes to an error. Its javadoc names the case, "e.g. in a background thread". **[src]**
- `RouteConfiguration.getRegisteredAccessibleMenuRoutes` filters by `VaadinRequest.getCurrent()`
  the same way. **[src]**
- Vaadin Spring copes: `SpringNavigationAccessControl` falls back to `SecurityContextHolder`, and
  Spring Boot's `SpringSecurityAutoConfiguration` installs `VaadinAwareSecurityContextHolderStrategy`
  globally, which reads the context from `VaadinSession.getCurrent()`'s HTTP session. **[src,
  vaadin-spring 25.4-SNAPSHOT]**
- `AuthenticationContext.logout()` with no request forces a client roundtrip and logs out in the
  return-channel listener, since `doLogout` dereferences `VaadinServletRequest.getCurrent()`. **[src,
  vaadin-spring 25.4-SNAPSHOT]**
- A UIDL response is written after the handler's `session.unlock()`
  (`isReadAndWriteOutsideSessionLock()`), so it is still uncommitted while that unlock drains the
  access tasks. **[src, Vaadin 25.3.7]**

## R_context_propagation_accessors — Micrometer's context-propagation: which thread-locals have an accessor, and which register themselves

- `ContextRegistry.getInstance()` registers every `ThreadLocalAccessor` that `ServiceLoader` finds;
  the app adds any other with `registerThreadLocalAccessor(accessor)`. **[src, context-propagation
  main after 1.2.1]**
- `ContextSnapshotFactory.builder().build().captureAll()` reads every registered accessor on the
  calling thread; the snapshot's `setThreadLocals()` sets them on another and returns a `Scope`, an
  `AutoCloseable`. The static `ContextSnapshot.captureAll()` is deprecated. **[src]**
- Closing that `Scope` puts back each value it replaced, or removes the key if there was none.
  **[docs, `ContextSnapshot.Scope`'s javadoc]**
- Two accessors register themselves through a `META-INF/services` file: Micrometer's
  `ObservationThreadLocalAccessor`, the current `Observation` **[src, micrometer-observation
  1.18.0]**, and Spring Security's `SecurityContextHolderThreadLocalAccessor` **[src,
  spring-security-core 7.2.0]**.
- Spring's own don't: spring-web's `RequestAttributesThreadLocalAccessor` (since 6.2), for
  `RequestContextHolder`, and spring-context's `LocaleContextThreadLocalAccessor`, for
  `LocaleContextHolder`, have no services file. **[src, Spring 7.1.0]**
- Nor does Spring Boot register them: no class in Boot 4.2.0's `spring-boot`,
  `spring-boot-autoconfigure`, `spring-boot-webmvc` or `spring-boot-servlet` names either one. Its
  Micrometer modules weren't checked. **[src, Spring Boot 4.2.0]**
- `RequestAttributesThreadLocalAccessor.getValue()` wraps the request in
  `SnapshotServletRequestAttributes`, which copies the request's attributes when it is captured. A
  request-scope read falls back to that copy once the request is no longer active, as it isn't in
  async handling after the first dispatch exits. **[src, spring-web 7.1.0]**
- The MDC's `Slf4jThreadLocalAccessor(String... keys)` (since 1.1.1) carries the named MDC keys, or
  the whole MDC if no key is named. It has no no-arg constructor, so `ServiceLoader` can't create it
  and the app has to register it. Its javadoc says to use it only when no other accessor touches the
  MDC or those keys. **[src, context-propagation main after 1.2.1]**
