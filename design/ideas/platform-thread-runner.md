# A UI fiber runner on platform threads, co-owning a lent session lock

Approach 8 of `APPROACHES.md`: a platform thread *is* the UI fiber, and runs only while a
thread holding the session lock lends it the lock and waits; the session-lock wrapper it shares
with loom - `UIFiberSessionLock`'s pretend mode - makes it the lock's co-owner meanwhile. Loom's guarantees on platform threads, without the continuation machinery: the
"heavy-duty, no hacks" runner. Decided 2026-11-30 over approach 7, whose lock goes free at each
handoff; that one lives on as a possible servlet-free mode in `condition-handoff-mode.md`, which
holds only what differs from this file.

Graduates when the module lands: the founding reasoning to a `D_`, the lend flow to
`design/architecture.md`, the rest to doc comments; APPROACHES.md's row 8 becomes "implemented".
`D_pluggable_runner`'s "a platform thread … needs none of that" needs a rewrite then: this runner
keeps the servlet, shared with loom (`D_shared_session_lock`). The module is `vaadin-uifiber-platform`, package
`com.github.mvysny.blockingdialogs.uifiber.platform` (decided 2026-12-02); the old name
`vaadin-uifiber-session-unlock` becomes it in the README, `D_pluggable_runner`, `D_anchored_wait`,
`D_run_until_park`, `D_loom_holds_the_lock` and `live-demo.md` - nothing here unlocks the session.

## Who it is for

Apps that can't take loom's JDK 24+ floor and its reflection into the JDK - typically customers
moving a Swing app to Vaadin 24 on Java 17. So the floor is **Java 17 + Vaadin 24**, Vaadin 24's
own floor.

- **Bytecode.** The API and the SPI compile with `--release 17`, against Vaadin 24
  (`D_vaadin_floor`); this runner too.
- **Tested on Vaadin 25 only** - agreed 2026-11-30. Vaadin 25 needs Java 21, so JDK 17 never runs
  in CI; the Java 17 claim rests on `--release 17` alone.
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

// worker, at park(): hand back, wait for the next lend - its pretend hold kept meanwhile
fiber.handBack();
fiber.awaitLend();     // complete() queued session.access(() -> fiber.lend(this))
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
- **Request threads may be virtual**: a virtual lender just waits; nothing mounts on it. Verified
  in Vaadin Boot's embedded Jetty by `testapp-platform`'s browser tests; other containers
  unchecked.

Against loom: no JDK floor of its own (a platform thread can't pin, `R_vt_pinning`), no reflection
and no `--add-opens` (`R_vt_scheduler`), parking inside `synchronized` safe on every JDK, a waiting
fiber visible in `jstack`. Kept: the servlet or `getSessionLock()` override, its `SessionLockCheck`,
`@Push`. The cost: one platform thread per open dialog, held while the user thinks - its committed
stack and a kernel thread. Accepted 2026-12-02 as the price, not a number we can promise: a
thread's committed stack is the deepest it went before the park, and that varies with the app -
Spring's proxies and interceptors go deep. The README states the cost measured on a simple
project, as the minimum. No WARN past some count of live fibers, for now.

**A fresh platform thread per UI fiber**, daemon, named like loom's virtual threads: started by
`runUntilFirstPark`, gone when `body` ends. Decided 2026-12-02 over a pool: loom starts a fresh
thread per fiber too, so a thread-local left behind - the app's own, MDC, a missed
`CurrentInstance` cleanup - never reaches the next fiber, where a pooled worker would carry it over,
as a pooled request thread already does. Kept 2026-12-02 after measuring; a pool is on ice in
`platform-runner-thread-pool.md`.
No bound either, so no exhausted pool blocking `runUntilFirstPark`'s caller forever. A start costs
more than the "tens of microseconds" guessed - 125-210 µs measured, below - though still well
under a network round trip; under `vaadin-blocking-listeners` every listener is a fiber, so every
click pays it.

**An interrupt wakes a parked worker as loom's does** (agreed 2026-12-02). The interrupting thread
queues the worker's lend through `session.access` before `interrupt()` returns - a `Thread`
subclass overriding it, as loom's interrupted virtual thread queues its continuation; the lend is
keyed to the `Completable`, so a racing `complete()` queues no second one. The worker waits for
that lend ignoring further interrupts, and throws `InterruptedException` inside the lent window;
the API turns it into a `WaitDiedException`. A value
that arrived meanwhile wins, the flag set again, as `CompletableFuture.get()` does; a flag already
set when `park()` is called throws at once, nothing released. The lender waits out the hand back
ignoring interrupts and sets its own flag again after, as loom's `join()`.

**A parked worker ends with its anchor** (`D_anchored_wait`): its wait fails when the anchor
detaches, and it unwinds through `WaitDiedException`; session destroy and tab close both reach it
(`R_session_destroy_detaches`). A closed `@PreserveOnRefresh` tab is noticed only at heartbeat
expiry (~15 min by default), its worker held until then - accepted 2026-12-02 with no mechanism of
its own: loom waits just as long, paying in heap where this runner pays in a thread.

**Service destroy interrupts every live worker of the service** (agreed 2026-12-02, implemented
the same day: `ServiceDestroyCleanup`). A parked worker is a GC root, where loom's parked virtual
thread is plain heap reachable only from the session; an undeploy that stops without destroying the
sessions detaches no anchor, so the workers and the webapp classloader would leak. Jetty under
Vaadin Boot does exactly that, and Tomcat when it persists sessions (`R_undeploy_sessions`). So a
`VaadinServiceInitListener` in `META-INF/services` (as `SessionLockCheck`) adds a service-destroy
listener that interrupts them and waits up to 5 s for their threads, WARNing with the stack of any
left; the interrupt path above does the rest, the destroying thread lending, as the session lock is
free. That takes a set of live fibers in the runner - `D_anchored_wait` now says why it isn't the
registry it rejects. Not a session hook: session destroy already reaches a worker through its
anchor, and passivation is container-specific, while servlet destroy runs on every undeploy -
first, before Tomcat's session manager stops.

Checked: `PlatformUIFiberRunnerTest.aServiceDestroyUnwindsAParkedFiber` under Karibu, and
`PlatformUndeployTest` on real Jetty - a dialog open in Chromium, the server stopped, the fiber's
thread gone; both fail with the listener unregistered. Tomcat by its source, not by a run.

## The prototype

Agreed 2026-12-02: a quick and dirty prototype first, the lock and the servlet copied from loom. A
fundamental blocker pauses it, and what we learned is written down here; otherwise it gets
refactored afterwards. Done 2026-12-02: the copies moved, renamed, into `vaadin-uifiber-sessionlock`,
which both runners share (`D_shared_session_lock`).

- **Copied, not depended on**: loom compiles with `--release 21`, its `META-INF/services` would put
  a second runner on the classpath (`D_spi_exactly_one`), and its constructor refuses JDK < 24. The
  copy - `VirtualThreadAwareLock`, `LoomVaadinServlet`, its service, `SessionLockCheck` and the test
  fixture `MockVirtualThreadAwareServlet` - changes the package and little else, so a `diff`
  against loom's shows what a shared version must abstract.
- **Scope**: the module `vaadin-uifiber-platform` with `PlatformUIFiberRunner` and a
  `PlatformTckTest` - the TCK is the oracle; then a testapp and its browser test.
- **A blocker** is the TCK failing in a way only an SPI change fixes, or a Vaadin path on the
  worker that loom's pretend mode never met. The lock is an unlikely place for one: loom already
  runs pretend mode on a thread other than the lock's owner - a virtual thread is a different
  `Thread` than its carrier. The risk is the handshake: every lend crosses threads, and a lost hand
  back leaves the lender waiting forever, holding the lock - a frozen session. Engineering, not a
  blocker.

### What it showed (2026-12-02)

- **No blocker.** The TCK passes unchanged on JDK 21 and 25 - the same test cases as loom's,
  `canParkInsideMonitors()` at its default `true`, so on 21 too - and so do `testapp-platform`'s
  Karibu tests and its 17 browser tests. That closes `Q_karibu_determinism`: every segment runs
  inside the test thread's drain.
- **Virtual request threads work**: `testapp-platform` keeps Vaadin Boot's default, Jetty serving
  requests from virtual threads, so every lend in its browser tests came from a virtual lender.
- **The copy needed no change**: the four copied classes are loom's but for `Loom` → `Platform` in
  names and messages - the lock included. Hence the shared module.
- **The pretend hold stays through a park**, left only at the end of `body`: nothing runs on the
  worker between its hand back and the next lend, and the hold's depth survives the park as in
  loom's virtual thread. Leaving it at a park too, as planned, was stricter than needed.
- **The interrupt needs a `Thread` subclass**, `FiberThread`, whose `interrupt()` queues the lend on
  the interrupting thread. Queued by the woken worker instead, it races the interrupter's next
  drain: the TCK's `interruptedParkThrowsWaitDiedExceptionWithTheFlagRestored` roundtrips right
  after `interrupt()`.
- **The handshake** is one turn flag under a `ReentrantLock`: a lend is a stored turn, so one
  arriving before the worker waits is harmless; a lend is claimed per `Completable`, at most once,
  only while the worker is parked on it. `PlatformUIFiberRunnerTest` covers the stale lend of a
  `complete()` before its `park()`, a flag set before the park, and an interrupt racing a value in
  both orders.
- **No TCK test leaves a thread behind**: `PlatformTckTest`'s check passes on every one, and fails
  on an SPI-level park nobody wakes.

Why a lend is keyed to its `Completable`, for `WakeUp`'s doc comment at graduation: no background
thread can complete while the worker runs - `complete()` needs the session lock, the lender holds
it for the whole segment, and a lock-less caller's `session.access` runs at the drain after the
hand back - so only the fiber itself completes before a park, on its own `Completable`. A lend
keyed to the fiber would outlive that park: completing `c1` queues one, `c1.park()` returns at
once, the fiber parks on `c2`, and the stale lend wakes it there with `c2` never completed.

### Measured (2026-12-02)

`./gradlew :testapp-<runner>:measure` runs `FiberCostTest` (`testapp-common`'s test fixtures) on
either runner, under Karibu, in a JVM with a fixed, pre-touched heap and native memory tracking;
`-Dmeasure.parked=` sets the count. Each fiber parks in `BlockingDialogs.showAndAwait` a few frames
below its body - a simple project's baseline, not a budget. On an 8-vCPU VM, JDK 25:

| | platform | loom |
|---|---|---|
| per fiber parked on a dialog, outside the heap | 31-66 KB resident; 38-73 KB stack committed (NMT) | ~1 KB |
| the same, heap live after GC, the dialog included | 15 KB | 18.5 KB |
| address space reserved | 1 MB, the default `-Xss` | - |
| a UI fiber that never parks - a click under `vaadin-blocking-listeners` | 125-210 µs | 1.3 µs |
| a UI fiber parked once and woken | 185-200 µs | 4.7 µs |

- **The committed stack falls with the count** - 66 KB each at 2,000 fibers, 31 KB at 10,000: the
  first fibers run interpreted, in larger frames than the JIT's, and a page once touched stays
  committed. The kernel's own memory per thread comes on top; RSS doesn't show it.
- **Thread start is the time.** A throwaway benchmark on the same machine: a platform thread's
  start + join 140-200 µs, a cached pool's submit + get 20-40 µs, a lend + hand back between two
  live threads 18 µs, a virtual thread's start + join 20 µs. A pool would cut a click to ~40 µs.
  The two runs of the table differ by 70%: the VM is noisy.
- **Loom's 1.3 µs**: its first segment mounts on the caller's own thread, with no switch at all.

Still to do: `testapp-platform`'s browser tests as a CI job beside loom's; the README's section on
this runner, these numbers in it.

## Testing

A `UIFiberRunnerTck` subclass (`vaadin-uifiber-tck`) runs the SPI contract and the API's tests
unchanged - `KeepsTheLockTests` and `VirtualDrainerTests` included, `canParkInsideMonitors()` at its
default `true` on every JDK. A testapp of its own with a `DemoTest` subclass (`D_demo_per_runner`).
On top, its own tests: each `Q_lend_handshake` race, an interrupted park, the service-destroy
cleanup, a virtual lender. An `@AfterEach` in `PlatformTckTest` asserts that no
`blocking-dialogs-ui-fiber-*` thread outlives its test: loom forgives a parked fiber nobody wakes -
it is garbage - where here it is a leaked thread, so the check catches every path a wake-up never
takes. And the cost per parked fiber, measured on the testapp, for the README.

## Probing in a browser

The 2026-09-01 probe (`R_unlock_pushes`, `R_async_push_no_response`) was a throwaway
`@Route("probe")` in a Vaadin Boot app with `@Push`, dev mode, driven through a real Firefox via
Playwright: button **A** parked the request thread (approach 2), **B** handed off to a worker
platform thread and parked that (approach 4), **C** was a non-blocking control; `?transport=`
flipped `ui.getPushConfiguration().setTransport(...)`. For this runner the testapp is the probe:
its `BrowserDemoTest` subclass, plus a double click and both transports.
