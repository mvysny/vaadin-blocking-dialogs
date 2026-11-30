# A UI fiber runner on platform threads, co-owning a lent session lock

Approach 8 of `APPROACHES.md`: a pool platform thread *is* the UI fiber, and runs only while a
thread holding the session lock lends it the lock and waits; a session-lock wrapper - loom's
`VirtualThreadAwareLock` pretend mode, keyed to the worker - makes it the lock's co-owner
meanwhile. Loom's guarantees on platform threads, without the continuation machinery: the
"heavy-duty, no hacks" runner. Decided 2026-11-30 over approach 7, whose lock goes free at each
handoff; that one lives on as a possible servlet-free mode in `condition-handoff-mode.md`, which
holds only what differs from this file.

Graduates when the module lands: the founding reasoning to a `D_`, the lend flow to
`design/architecture.md`, the rest to doc comments; APPROACHES.md's row 8 becomes "implemented".
`D_pluggable_runner`'s "a platform thread … needs none of that" needs a rewrite then: this runner
keeps loom's servlet.

## Who it is for

Apps that can't take loom's JDK 24+ floor and its reflection into the JDK - typically customers
moving a Swing app to Vaadin 24 on Java 17. So the floor is **Java 17 + Vaadin 24**, Vaadin 24's
own floor.

- **Bytecode.** The API and the SPI compile with `--release 17` since 2026-11-30; this runner too.
- **Tested on Vaadin 25 only** - agreed 2026-11-30. Vaadin 25 needs Java 21, so JDK 17 never runs
  in CI; the Java 17 claim rests on `--release 17` alone.
- **`Q_compile_against_24`** - compile the published modules against the floor Vaadin
  (`compileOnly` Vaadin 24.x) while the tests run on 25: catches a call to a 25-only API at compile
  time, no test matrix. Cheap; not done yet.
- **What could really differ on 24** is the API's, not the runner's: the `@PreserveOnRefresh`
  handling leans on `R_preserve_migration` (dialogs moved by `moveElementsFrom`). If 24 lacks it, a
  dialog's wait dies on F5 (`WaitDiedException`) - degraded, not hung. Worth one look at Flow 24's
  source.
- **Older** - Vaadin 23 on Java 11, 14 on Java 8 (`javax`, more API drift): a separate question,
  not this runner's floor.

## The design

Every segment of a UI fiber is *lent* the session lock by a thread that holds it and waits:

- the first segment by `runUntilFirstPark`'s caller - a listener, or the drain of `runLater`'s
  access task;
- each later segment by whichever thread drains the access task that `Completable.complete()` /
  `fail()` queued (`D_wake_is_access_task`) - a request's ultimate unlock, Karibu's
  `clientRoundtrip()`, a background thread's `session.access`.

The lender keeps the lock, hands the worker its turn, and waits until the worker parks or ends.
Meanwhile the wrapper treats the worker as co-owner: `lock()` / `unlock()` count pretend holds,
`isHeldByCurrentThread()` answers `true`, `getHoldCount()` reports two more so the worker's
`VaadinSession.unlock()` never takes the ultimate-release branch - loom's pretend mode exactly.

```java
// lender, holding the lock: runUntilFirstPark's caller, or the wake-up's access task
fiber.lend();          // the worker's turn: it enters pretend mode and runs
fiber.awaitHandBack(); // returns once the worker parks or ends; the lock held throughout

// worker, at park(): leave pretend mode, hand back, wait for the next lend
exitPretendMode();
fiber.handBack();
fiber.awaitLend();     // complete() queued session.access(fiber::lendAndAwaitHandBack)
```

It is loom's `SessionCarrier.mount` on a virtual drainer - `runAsync(() -> carry(continuation),
CARRIERS).join()` - with the worker being the fiber itself rather than the carrier of its
continuation; `VirtualDrainerTests` already exercise that shape under loom. What falls out:

- **The lock never goes free between segments.** No other thread - another tab's request, a
  heartbeat, a barging `ui.access` - runs between a listener and the fiber's first segment, or
  between a wake-up and the woken segment. The SPI's contract holds as written.
- **The worker never drains and never pushes.** The lender's own ultimate unlock does, after the
  segment: a later segment's changes travel in the drainer's push. Loom pushes after the unmount
  too, so `Completable.park()`'s "the fiber's changes reach the browser by the time it waits" is
  equally loose for both - its wording may want a tweak.
- **IO, `sleep`, a bare `future.get()`** keep the lock, as the SPI demands: the lender waits for a
  park or an end, nothing else. No handoff queue and no `LockHoldWatchdog` - a platform thread
  doesn't unmount on IO, and `jstack` shows it.
- **Nested `session.lock()`s** in the worker count pretend holds, as under loom; a fiber started
  inside a fiber runs inline (the API's).
- **A cascade settles in one drain**: a segment's `complete()` of another fiber queues its access
  task, which the same drainer runs after this segment hands back.
- **Vaadin's `SessionLock*Event`s stay balanced**: a pretend hold fires nothing, as under loom.
- **Request threads may be virtual**: a virtual lender just waits; nothing mounts on it. Unverified
  in a real container, as for loom (`loom-on-virtual-request-threads.md`).

Against loom: no JDK floor of its own (a platform thread can't pin, `R_vt_pinning`), no reflection
and no `--add-opens` (`R_vt_scheduler`), parking inside `synchronized` safe on every JDK, a waiting
fiber visible in `jstack`. Kept: the servlet or `getSessionLock()` override, its `SessionLockCheck`,
`@Push`. The cost: one platform thread per open dialog, held while the user thinks.

## Open questions

- **`Q_lock_sharing`** - the wrapper is loom's, keyed to a platform worker instead of a virtual
  thread. Copy it (pre-1.0; two copies drift), extract a small published module both runners
  depend on, or move it into the SPI module (then on every app's classpath, while the SPI is what a
  runner implements, `D_spi_split`)? If shared, the servlet can be too: an app switching runners
  would keep its servlet - **One API, any runner** reaching the wiring.
- **`Q_lend_handshake`** - the races to get right, best as one small state machine with a test per
  race:
  - the worker must leave pretend mode *before* handing back, at a park and at the end of `body`:
    the lender may release the lock the moment it is back, and a worker still pretending would run
    as co-owner of a lock nobody holds;
  - `complete()` before `park()` - a background thread completing while the fiber still runs:
    `park()` then returns at once, and the lend its `complete()` queued must find nothing to lend
    and do nothing.
- **`Q_interrupt`** - the worker parks on its own wake-up, not on the session lock, so an interrupt
  wakes it without a lender, and it must not run on. Either park uninterruptibly and turn the
  interrupt into a `fail()` routed through `session.access`, or catch it in `park()`, queue its own
  lend and wait for it, then throw inside the lent window - as loom's interrupted virtual thread
  resumes through an access task. Who interrupts: app code, a pool's `shutdownNow()`.
- **`Q_thread_leak`** - a parked worker is a GC root, where loom's parked virtual thread is plain
  heap reachable only from the session. A container undeploy that persists sessions rather than
  destroying them (Tomcat's `StandardManager` default) never detaches the anchors: the workers and
  the webapp classloader leak, and Tomcat warns. Fix: a `VaadinServiceInitListener` in
  `META-INF/services` (as loom's `SessionLockCheck`) adding a service-destroy listener that fails
  every parked fiber. A runner-internal registry for shutdown only - check it against
  `D_anchored_wait`'s "no registry, no backstop".
- **`Q_cancellation`** - mostly answered by the anchor model (`D_anchored_wait`): a parked worker
  is released because its future is cancelled when its anchor dies, and it unwinds through
  `WaitDiedException`; session destroy and tab close both reach it (`R_session_destroy_detaches`).
  Left: a closed `@PreserveOnRefresh` tab is noticed only at heartbeat expiry (~15 min by default),
  its worker held until then - price it in `Q_scale_budget`.
- **`Q_worker_pool`** - one pool per session, per UI, or app-wide? Leaning app-wide, cached (idle
  threads die), **unbounded**: a bounded pool, exhausted, blocks `runUntilFirstPark`'s caller - a
  request - forever. WARN past a threshold instead. Name each worker after its fiber while it runs
  one, so a thread dump says which UI a parked worker belongs to. A fiber that never parks still
  costs a handoff - two context switches.
- **`Q_scale_budget`** - one parked platform thread per open dialog per user, held for human
  think-time: its committed stack and a kernel thread. Pick and state the number we accept in the
  README, rather than discovering it.
- **`Q_karibu_determinism`** - dissolved by the design, unverified: every segment runs inside the
  test thread's drain, so after `_click` + `clientRoundtrip()` the worker is parked or done. The
  TCK running on this runner is the proof.
- **`Q_module_name`** - `vaadin-uifiber-session-unlock` (README, `D_pluggable_runner`,
  `D_anchored_wait`, `D_run_until_park`, `D_loom_holds_the_lock`, `live-demo.md`) no longer fits:
  nothing here unlocks the session. Martin calls it "the platform threads runner":
  `vaadin-uifiber-platform`? `-threads`? The package follows,
  `com.github.mvysny.blockingdialogs.uifiber.<x>`.

## Testing

A `UIFiberRunnerTck` subclass (`vaadin-uifiber-tck`) runs the SPI contract and the API's tests
unchanged - `KeepsTheLockTests` and `VirtualDrainerTests` included, `canParkInsideMonitors()` at its
default `true` on every JDK. A testapp of its own with a `DemoTest` subclass (`D_demo_per_runner`).
On top, its own tests: each `Q_lend_handshake` race, an interrupted park, the service-destroy
cleanup, a virtual lender.

## Probing in a browser

The 2026-09-01 probe (`R_unlock_pushes`, `R_async_push_no_response`) was a throwaway
`@Route("probe")` in a Vaadin Boot app with `@Push`, dev mode, driven through a real Firefox via
Playwright: button **A** parked the request thread (approach 2), **B** handed off to a worker
platform thread and parked that (approach 4), **C** was a non-blocking control; `?transport=`
flipped `ui.getPushConfiguration().setTransport(...)`. For this runner the testapp is the probe:
the demo's routes in a real browser, plus a double click, a second tab, and both transports.
