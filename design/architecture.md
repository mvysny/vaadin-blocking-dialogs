# Architecture

How the pieces compose - what no single symbol can say and what would be expensive to overturn: the
wiring between the modules, and how a UI fiber's segments pass through the session lock.
**Normative: the code conforms.** Change this file first, then the code. Not here: why
(`decisions.md` - cite the `D_`), what Vaadin and the JDK do (`research.md` - cite the `R_`), one
symbol's behaviour (its doc comment), the module map (`AGENTS.md`).

---

## Wiring

- App code calls `vaadin-blocking-dialogs` alone - `UIFibers`, `BlockingDialogs`. The API wraps
  every SPI call in the runner-neutral half - Vaadin's current instances, the in-fiber flag, the
  anchor watch, the `ErrorHandler` (`D_spi_split`) - and finds the runner through `ServiceLoader`,
  exactly one (`D_spi_exactly_one`).
- A runner implements `UIFiberRunnerSpi` - `runUntilFirstPark`, and the `Completable` a UI fiber
  parks on - on the SPI and `vaadin-uifiber-sessionlock`, never on the API.
- A UI fiber never holds the session lock itself: each of its segments runs while another thread
  holds the lock on its behalf - loom's carrier, the platform runner's lender - and
  `UIFiberSessionLock` makes the fiber that thread's co-owner (`D_shared_session_lock`). The app
  installs it with `UIFiberVaadinServlet` or its own `getSessionLock()` override; `SessionLockCheck`
  fails a session without it.
- Every wake is an access task: `Completable.complete()` queues the woken segment through
  `session.access`, and whichever thread next drains the queue runs it, before the lock is really
  released (`D_wake_is_access_task`).
- `vaadin-blocking-listeners` hooks Flow's RPC dispatch and runs every client invocation through
  `UIFibers.runUntilPark`, on the API alone (`D_blocking_listeners`).

## Flows

**A click that asks, and the click that answers**, on the platform runner (`D_platform_lends_the_lock`):

1. The click's request runs the listener, holding the session lock. `UIFibers.runLater` queues
   `runUntilFirstPark` as an access task, which the request's ultimate unlock drains before it
   really releases the lock (`R_unlock_pushes`). Under `vaadin-blocking-listeners`,
   `UIFibers.runUntilPark` calls `runUntilFirstPark` from the request directly.
2. `PlatformUIFiberRunner.runUntilFirstPark` starts the fiber's thread and lends it its turn: the
   request thread keeps the lock and waits, while the fiber runs as the lock's co-owner.
3. The fiber opens the dialog and parks: `Completable.park()` hands the turn back, and the fiber's
   thread waits for its next lend.
4. The request thread carries on: the drain runs the rest of the queue, then pushes the dialog, and
   only then is the lock really released.
5. The answering click's listener calls `complete()` on the fiber's `Completable`, which queues the
   fiber's next lend as an access task.
6. That request's drain runs it: the request thread lends the fiber its turn and waits while the
   fiber runs from its park to its next park or its end; then the drain goes on, and the push sends
   what the segment changed.

A background thread's `complete()` is the same from step 5, its `session.access` drained by whichever
thread next holds the lock. Loom follows the same steps with a carrier in the lender's place: the
draining thread mounts the fiber's continuation itself, or, being virtual, waits while one of loom's
platform threads mounts it (`D_run_until_park`).

## Where to start reading

`UIFiberRunnerSpi` and `Completable` - all a runner implements, and the contract every runner keeps;
then `UIFibers`, the API built on them.
