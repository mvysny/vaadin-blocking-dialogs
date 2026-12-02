# A servlet-free mode: the session lock lent through a `Condition`

Approach 7 of `APPROACHES.md`: the platform runner (`vaadin-uifiber-platform`), but the lender
really releases the session lock and the worker really takes it, through `Condition`s of the
session lock itself - so no lock wrapper and no servlet. For an app to which the servlet, or the
`getSessionLock()` override, is a step too far. Only what differs from that runner is here;
everything else - the lend, a thread per UI fiber, the service-destroy cleanup, cancellation,
scale, the Java 17 floor - is shared and lives in `D_platform_lends_the_lock`,
`design/architecture.md` and `PlatformUIFiberRunner`.

Graduates as its mode (or a runner of its own) into a `D_` and its configuration's doc comment;
rejected, as a sharper why-not clause in `D_platform_lends_the_lock`, which already says why the
runner doesn't hand the lock over this way.

## The handoff

```java
// lender, holding the lock: runUntilFirstPark's caller, or the wake-up's access task
fiber.turn = WORKER;
fiber.workerTurn.signal();                              // the first time: start the worker, which lock()s
while (fiber.turn == WORKER) fiber.lenderTurn.await();  // releases every hold: no drain, no push

// worker, at park(): hand the lock back, wait for the next lend
fiber.turn = LENDER;
fiber.lenderTurn.signal();
while (fiber.turn == LENDER) fiber.workerTurn.await();  // restores the worker's own hold count

// worker, at the end of body: hand back, then release raw - getLockInstance().unlock(),
// never VaadinSession.unlock(), whose ultimate release would drain and push in the gap
```

What differs from co-owning:

- **The worker really owns the lock**: `session.hasLock()` is true and Vaadin's `checkHasLock()`
  passes with no wrapper, so no servlet and no `SessionLockCheck`.
- **AQS keeps the hold counts**: `await()` releases every hold and restores it on waking, nested
  `session.lock()`s included - no pretend counting.
- **A virtual lender** `await()`s on AQS, which unmounts on JDK 21 too: no monitor in the handoff.
- **The lock goes free at every handoff** - `Q_handoff_gap`.

## Open questions

- **`Q_handoff_gap`** - the price. A `ReentrantLock` can't hand ownership to a chosen thread, so at
  each lend and each hand-back the lock is free for an instant.
  - *Who gets in:* a thread already **queued on the lock ahead of the worker** - another tab's
    request, a heartbeat (`HeartbeatHandler` locks the session), a websocket message of another UI -
    goes first, deterministically, not just by a lost race. A background `ui.access` can barge:
    `ensureAccessQueuePurged` is `tryLock(0, SECONDS)`, which barges on the non-fair lock.
  - *What breaks:* that thread's ultimate `VaadinSession.unlock()` drains the access queue and
    pushes the listener's half-done state mid-listener; another UI's request runs between the
    listener and the first segment.
  - *What holds:* **the same UI's next request can't get in** - the browser is still waiting for
    the response of the very request doing the lending (`R_async_push_no_response`). So rapid
    actions stay prevented (`D_input_exclusion`); the push is cosmetic, a flash of half-done state
    the client orders by sync id.
  - A fair lock doesn't help: queued-ahead threads still go first.
  - The SPI contract stays tight - "until the return nothing reaches the browser and no other
    request of the session runs" (decided 2026-11-30). Shipping this mode means loosening it to "no
    other request of the same UI runs; another thread's push may carry the half-done state", and
    `KeepsTheLockTests` / `VirtualDrainerTests` with it; or exempting the mode from those suites;
    or not shipping it.
- **`Q_knob_or_runner`** - a configuration knob of the platform-thread runner (one codebase, one
  testapp), or a runner of its own (its own module and testapp, `D_demo_per_runner`)? A runner reads
  its own configuration (`D_spi_exactly_one`). If a knob: explicit, never detected from whether the
  lock is wrapped - detection would turn a forgotten servlet into a silent downgrade, where
  `SessionLockCheck` fails loudly. The platform runner brings `vaadin-uifiber-sessionlock` along, so
  a knob also has its `SessionLockCheck` stand down; a runner of its own just doesn't depend on it.
- **`Q_instrumented_lock`** - Vaadin 25's session lock is an `InstrumentedReentrantLock`
  (`VaadinService.lockSession`), which fires `SessionLockRequested/Acquired/ReleasedEvent` from its
  `lock()` / `tryLock()` / `unlock()` overrides. `Condition.await()` bypasses them, so an app
  listening sees unbalanced events. Minor; Vaadin 24 has no such class **[unverified]**.
- **`Q_raw_release_state`** - mostly answered. `VaadinSession.unlock()` on 25.3.6 does, at the
  ultimate release: `runPendingAccessTasks`, push per `AUTOMATIC` UI,
  `sessionScopedTransaction = null`, `lastUnlocked = now`; after the real release,
  `ensureAccessQueuePurged` if the queue refilled. `lock()` sets `lastLocked`. The worker's raw
  release at its end skips all that, harmlessly: the lender's ultimate unlock does it after the
  segment.
- **`Q_interrupt`** (this mode's form) - `Condition.await()` re-takes the lock before throwing
  `InterruptedException`, so an interrupted worker runs on **without a lender**: its segment must
  then drain and push itself at its next park or end, as `VaadinSession.unlock()` would. Or
  `awaitUninterruptibly()`, and the interrupt turned into a `fail()` routed through
  `session.access`, as in the co-owning design.
