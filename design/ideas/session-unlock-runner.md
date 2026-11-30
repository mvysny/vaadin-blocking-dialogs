# A UI fiber runner on platform threads ("session-unlock")

Ported from SB-Emulators' `ideas/blocking-strategy-manual-session-unlock.md` (probed on Vaadin
25.2.6 / JDK 25, 2026-09-01). There it was a knob inside one app; here it becomes the second
implementation of the common API (`D_pluggable_runner`: it implements `UIFiberRunnerSpi`,
`D_spi_split`). The README announces it as `vaadin-uifiber-session-unlock`; Martin calls it "the
platform threads runner" — `Q_module_name`. The measured Vaadin behaviour has already moved to
`design/research.md` — `R_unlock_pushes`, `R_async_push_no_response`; this file keeps the design,
which is not done yet. Brainstormed again 2026-11-30 (feasibility only, no code): no fundamental
blocker found — see "The lending design".

Graduates when the module lands: the founding reasoning goes to a `D_`, the flow to
`design/architecture.md`, the rest to doc comments.

## Whose idea this is

**Matthias Perktold's.** He proposed it and demonstrated it in
[github.com/mperktold/blocking-dialogs](https://github.com/mperktold/blocking-dialogs/), which works
through four approaches and lands on two viable ones — *Release Lock* and *Await Lock*, both below.
Martin's writeup is [Blocking Dialogs in Vaadin: Solution Details](https://mvysny.github.io/vaadin-blocking-dialogs/)
(2023-01-12). The README credits him; keep it that way.

## Why — who it is for

Customers moving to Vaadin 24 on Java 17 (and maybe older), who can't take loom's JDK 24+ floor,
its `--add-opens`, its servlet. So the floor is **Java 17 + Vaadin 24** — Vaadin 24's own floor.

- **Bytecode.** The API and the SPI compile with `--release 17` since 2026-11-30 (they used nothing
  newer than a `record` and `instanceof` patterns); loom and `testapp-loom` stay at 21. This runner
  compiles for 17 too.
- **Tested on Vaadin 25 only** — agreed 2026-11-30. The runner leans on more than push — the
  ultimate `VaadinSession.unlock()` draining and pushing, `ensureAccessQueuePurged`, the client's
  one outstanding request — but all of it dates back to Vaadin 7 / Flow 1.0.
- **Catch: Vaadin 25 needs Java 21** (its upgrade guide), so testing on 25 only means **JDK 17 never
  runs in CI**; the Java 17 claim rests on `--release 17` alone. Accepted: `ReentrantLock` and AQS
  behave alike on 17 and 21.
- **`Q_compile_against_24`** — compile the published modules against the floor Vaadin
  (`compileOnly` Vaadin 24.x) while the tests run on 25: catches a call to a 25-only API at compile
  time, no test matrix. Cheap; not done yet.
- **What could really differ on 24** is the API's, not the runner's: the `@PreserveOnRefresh`
  handling leans on `R_preserve_migration` (dialogs moved by `moveElementsFrom`). If 24 lacks it, a
  dialog's wait dies on F5 (`WaitDiedException`) — degraded, not hung. Worth one look at Flow 24's
  source.
- **Older** — Vaadin 23 on Java 11, 14 on Java 8 (`javax`, more API drift): a separate question,
  not this runner's floor.

## The mechanism (measured 2026-09-01)

The flush to the browser is caused by the session lock reaching hold count 0, not by the request
completing (`R_unlock_pushes`). So an ordinary *platform* thread can release every hold, park on
the answer, and re-take the holds — Matthias's *Release Lock*:

```java
int holds = ((ReentrantLock) session.getLockInstance()).getHoldCount();
for (int i = 0; i < holds; i++) session.unlock();   // the last one flushes + pushes the dialog
try {
    return future.get();                            // park the platform thread
} finally {
    for (int i = 0; i < holds; i++) session.lock(); // re-acquire, continue on the same stack
}
```

**It must not be the request thread.** Parked there, the push arrives but is stamped async, so the
client never ends the request: the spinner spins forever and the answering click is postponed
until the park gives up (`R_async_push_no_response`). So `run(body)` hands the UI fiber to a worker
platform thread and returns; the request responds normally; the worker takes the session lock,
sets the `CurrentInstance`s, runs the UI fiber, and does the unlock/park/relock dance around each
await. That shape is measured and works.

**Keeping one Java stack is load-bearing.** The obvious alternative — two `ui.access(...)` lambdas
around the UI fiber — cannot work, because `if (confirm(…))` must return into the middle of user code.
Holding the lock across the whole UI fiber and dropping it only around the park is what preserves
that stack.

**The framing that makes this a small hack**, and the line worth carrying into the eventual `D_`:
the worker is the ordinary Vaadin "background thread updates the UI under the session lock"
pattern. The one unusual move is holding that lock across the *whole* UI fiber rather than one short
burst — a supported-API shape (`VaadinSession.lock()` / `getLockInstance()` are public), where loom
needs a package-private reflection hack plus `--add-opens`.

*Await Lock*, Matthias's second approach: instead of counting holds, `condition.await()` on a
`Condition` of the session's `ReentrantLock` — AQS releases the whole hold count atomically and
restores it on wake, and runs no `VaadinSession.unlock()`, so it drains nothing and pushes nothing
(`R_unlock_pushes`). The lending design below is built on it.

## The lending design (2026-11-30, unprobed)

The *Release Lock* sketch has the worker push at each park. The current SPI makes that unnecessary:
`runUntilFirstPark` returns at the first park, and a wake-up is an access task
(`D_wake_is_access_task`). So **every segment of a UI fiber is *lent* the session lock by a thread
that holds it and waits**:

- the first segment by `runUntilFirstPark`'s caller — a listener, or the drain of `runLater`'s
  access task;
- each later segment by whichever thread drains the access task that `Completable.complete()` /
  `fail()` queued — a request's ultimate unlock, Karibu's `clientRoundtrip()`, a background thread's
  `session.access`.

The handoff, all on `Condition`s of the session lock itself:

```java
// lender, holding the lock: runUntilFirstPark's caller, or the wake-up's access task
fiber.turn = WORKER;
fiber.workerTurn.signal();                       // the first time: start the worker, which lock()s
while (fiber.turn == WORKER) fiber.lenderTurn.await();  // releases every hold: no drain, no push

// worker, at park(): hand the lock back, wait for the next lend
fiber.turn = LENDER;
fiber.lenderTurn.signal();
while (fiber.turn == LENDER) fiber.workerTurn.await();  // restores the worker's own hold count

// worker, at the end of body: hand back, then release raw - getLockInstance().unlock(),
// never VaadinSession.unlock(), whose ultimate release would drain and push in the gap
```

It is loom's carrier model with a thread handoff instead of a continuation mount. What falls out:

- **The worker really owns the lock** while it runs: `session.hasLock()` is true, Vaadin's
  `checkHasLock()` passes in dev mode — no lock wrapper, no servlet.
- **The worker never drains and never pushes.** The lender's own ultimate unlock does, after the
  segment: the first segment's changes travel in the request's response (`D_input_exclusion` for
  free — the request waits for the first park before responding); a later segment's in the
  drainer's push. Loom pushes after the unmount too, so `Completable.park()`'s "the fiber's changes
  reach the browser by the time it waits" is equally loose for both — its wording may want a tweak.
- **No hold-count bookkeeping**: AQS restores every count, nested `session.lock()`s and nested
  dialogs (`Q_reentrancy`) included. Inline nesting is the API's anyway.
- **A cascade settles in one drain**: a segment's `complete()` of another fiber queues its access
  task, which the same drainer runs after this segment hands back.
- **Request threads may be virtual**: a virtual lender `await()`s on AQS, which unmounts on JDK 21
  too — no monitor in the handoff.
- **IO, `sleep`, a bare `future.get()`** keep the lock, as the SPI demands: the worker owns it.
  Platform threads show in `jstack`, so loom's lock-hold watchdog isn't needed.
- **Karibu stays deterministic** (`Q_karibu_determinism`, below): the test thread drains, so it lends
  and waits; after `_click` + `clientRoundtrip()` the worker is parked or done.

`VaadinSession.unlock()` on 25.3.6 does, at the ultimate release: `runPendingAccessTasks`, push per
`AUTOMATIC` UI, `sessionScopedTransaction = null`, `lastUnlocked = now`; after the real release,
`ensureAccessQueuePurged` if the queue refilled. `lock()` sets `lastLocked`. A raw release skips all
that, harmlessly — the lender's ultimate unlock does it after the segment (`Q_raw_release_state`,
mostly answered).

## What it buys over loom

- **No JDK floor of its own** — a platform thread cannot pin (`R_vt_pinning`); the floor is Vaadin's.
- **No reflection, no `--add-opens`** (`R_vt_scheduler`).
- **No `VirtualThreadAwareLock` routing** — a platform thread that called `session.lock()` genuinely
  holds it (`R_vt_lock_identity`).
- **Request threads may be virtual again** — no `useVirtualThreadsIfAvailable(false)`.
- **Parking inside `synchronized` is safe on every JDK**: the contract test loom gates to JDK 24+
  runs everywhere here.

`@Push` stays mandatory either way.

## Open questions, roughly in the order they bite

Three are already flagged in Matthias's README — browser closed on an open dialog
(`Q_cancellation`), nested blocking and deadlock risk (`Q_reentrancy`), "blocking without virtual
threads is a waste of resources" (`Q_scale_budget`). His "you can either block or make changes to
the UI, but never both" is `Q_modal_gap` from the other end.

- **`Q_handoff_gap`** — the one real cost, and **decided for now: the SPI contract stays tight**
  (2026-11-30) — "until the return nothing reaches the browser and no other request of the session
  runs". Revisit in a later session. The problem: a `ReentrantLock` can't hand ownership to a chosen
  thread, so at each lend and each hand-back the lock is free for an instant.
  - *Who gets in:* a thread already **queued on the lock ahead of the worker** — another tab's
    request, a heartbeat (`HeartbeatHandler` locks the session), a websocket message of another UI —
    goes first, deterministically, not just by a lost race. A background `ui.access` can barge:
    `ensureAccessQueuePurged` is `tryLock(0, SECONDS)`, which barges on the non-fair lock.
  - *What breaks:* that thread's ultimate `VaadinSession.unlock()` drains the access queue and
    pushes the listener's half-done state mid-listener; another UI's request runs between the
    listener and the first segment.
  - *What holds:* **the same UI's next request can't get in** — the browser is still waiting for the
    response of the very request doing the lending (`R_async_push_no_response`, first bullet). So the
    double click of `D_input_exclusion` stays excluded; the push is cosmetic (a flash of half-done
    state; the client orders pushes and responses by sync id).
  - *Options:* (a) loosen the contract to "no other request of the same UI runs; another thread's
    push may carry the half-done state" — and the TCK test with it; (b) an opt-in lock wrapper
    making the worker co-owner while its lender waits, as `VirtualThreadAwareLock` does for loom —
    closes it fully, but brings back the servlet requirement this runner exists to avoid. A fair
    lock doesn't help: queued-ahead threads still go first. Leaning (a).
  - Until decided, the shared suite holds the tight test and this runner fails it.
- **`Q_karibu_determinism`** — dissolved by the lending design, unverified: every segment runs
  inside the test thread's drain, so there is no race between `_click` and the assertion. Karibu's
  per-thread `CurrentInstance`s don't matter either: the API's `asUIFiber` sets the UI on the
  worker, as on loom's virtual thread, and `VaadinRequest.getCurrent()` is `null` in a fiber under
  both. The shared suite (`vaadin-uifiber-tck`) running on this runner is the proof.
- **`Q_modal_gap`** — closed by the lending design: `runLater`'s access task runs in the request's
  ultimate unlock, lends, and waits for the first park before the response; `runUntilPark` waits at
  the call site. Only `Q_handoff_gap` remains of it.
- **`Q_interrupt`** — `Condition.await()` re-takes the lock before throwing
  `InterruptedException`, so an interrupted worker runs on **without a lender**: its segment must
  then drain and push itself at its next park or end, as `VaadinSession.unlock()` would. Or
  `awaitUninterruptibly()` and turn the interrupt into a `fail()` routed through `session.access`.
  Who interrupts: app code, a pool `shutdownNow()`.
- **`Q_thread_leak`** — a parked worker is a GC root, where loom's parked virtual thread is plain
  heap reachable only from the session. A container undeploy that persists sessions rather than
  destroying them (Tomcat's `StandardManager` default) never detaches the anchors: the workers and
  the webapp classloader leak, and Tomcat warns. Fix: a `VaadinServiceInitListener` in
  `META-INF/services` (as loom's `SessionLockCheck`) adding a service-destroy listener that fails
  every parked fiber. A runner-internal registry for shutdown only — check it against
  `D_anchored_wait`'s "no registry, no backstop".
- **`Q_cancellation`** — mostly answered by the anchor model (`D_anchored_wait`): a parked worker is
  released because its future is cancelled when its anchor dies, and it unwinds through
  `WaitDiedException`; session destroy and tab close both reach it (`R_session_destroy_detaches`).
  Left for this runner: a closed `@PreserveOnRefresh` tab is only noticed at heartbeat expiry
  (default ~15 min), and its worker is held until then — price it in `Q_scale_budget`.
- **`Q_stale_after_relock`** — while unlocked, other requests mutate the UI freely; the UI may
  detach, the session may invalidate. On re-lock, rebind the `CurrentInstance`s to the anchor's last
  UI, as `UIFibers.awaitAnchored` already does — shared with loom, not new risk.
- **`Q_reentrancy`** — nested dialogs, and a UI fiber started from inside a UI fiber. Dissolved:
  `Condition.await()` restores hold counts, and the API runs a fiber started inside a fiber inline.
- **`Q_worker_pool`** — who owns the pool: one per session, per UI, or app-wide? Leaning app-wide,
  cached (idle threads die), **unbounded**: a bounded pool, exhausted, blocks `runUntilFirstPark`'s
  caller — a request — forever. WARN past a threshold instead. Name each worker after its fiber
  while it runs one, so a thread dump says which UI a parked worker belongs to. A fiber that never
  parks still costs a handoff — two context switches.
- **`Q_scale_budget`** — one parked platform thread per open dialog per user, held for human
  think-time. Pick and state the number we accept in the README, rather than discovering it.
- **`Q_instrumented_lock`** — Vaadin 25's session lock is an `InstrumentedReentrantLock`
  (`VaadinService.lockSession`), which fires `SessionLockRequested/Acquired/ReleasedEvent` from its
  `lock()` / `tryLock()` / `unlock()` overrides. `Condition.await()` bypasses them, so an app
  listening sees unbalanced events. Minor; Vaadin 24 has no such class **[unverified]**.
- **`Q_module_name`** — `vaadin-uifiber-session-unlock` (README, `D_`s, `live-demo.md`) or something
  saying "platform threads"? The package follows: `com.github.mvysny.blockingdialogs.uifiber.<x>`.
- **`Q_optional_run_until_park`** — the fallback if neither option of `Q_handoff_gap` is acceptable:
  `runUntilFirstPark` an optional SPI capability. Unlikely now.

## Testing

What this runner must pass: a `UIFiberRunnerTck` subclass (`vaadin-uifiber-tck`) runs the SPI
contract and the API's tests, a testapp's `DemoTest` subclass the demo's. Until `Q_handoff_gap` is
decided, the TCK's queued-request tests - `KeepsTheLockTests`, `VirtualDrainerTests` - fail here;
`canParkInsideMonitors()` stays at its default `true`. On top, its own tests: an interrupted park,
the service-destroy cleanup, a virtual lender.

## Re-measuring

The probe was a throwaway `@Route("probe")` in a Vaadin Boot app with `@Push`, dev mode, driven
through a real Firefox via Playwright: button **A** parks the request thread, **B** hands off to a
worker platform thread and parks that, **C** is a non-blocking control; `?transport=` flipped
`ui.getPushConfiguration().setTransport(...)`. Recreate it in the testapp's session-unlock route
if the measurement needs redoing — and probe the lending design there.
