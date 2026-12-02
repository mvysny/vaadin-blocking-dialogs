# Pool the platform runner's UI fiber threads

**On ice** (2026-12-02): the platform runner starts a fresh thread per UI fiber, and keeps doing so
until a real app shows the cost. This file is the option, ready when that happens.

## The gain

Measured with `FiberCostTest` (`./gradlew :testapp-platform:measure`) on an 8-vCPU VM, JDK 25: a UI
fiber that never parks - every click under `vaadin-blocking-listeners` - costs 125-210 µs, nearly
all of it the platform thread's start; a cached pool's submit + get is 20-40 µs, a lend + hand back
between live threads 18 µs. A pool would take a click from ~150 µs to ~40. Memory doesn't change: a
parked fiber holds its thread either way.

## Why it's less of a risk than it looked

Fresh threads were chosen so that a thread-local one fiber leaves behind never reaches the next -
possibly another user's. But a plain Vaadin app's request threads are pooled too, and reused across
users: the risk exists there already, and is kept in check by cleaning up around each request, as
servlet filters do. A UI fiber has the same around it:

- the API restores Vaadin's current instances - `UI.getCurrent()` and friends - when the fiber
  ends (`UIFibers.asUIFiber`);
- `ThreadLocalCarrier`'s snapshot is closed before every park and at the end, putting back what it
  replaced (`D_thread_local_carrier`).

What's left is the app's own thread-local set without a `remove()` - which leaks on a pooled request
thread just the same.

## What a pool needs

- **Unbounded**, cached - idle threads die: a bounded pool, exhausted, blocks `runUntilFirstPark`'s
  caller - a request - for good. A parked fiber holds its thread, so the pool is as large as the
  number of open dialogs anyway.
- **`FiberThread` from the pool's thread factory**, its fiber set per run, so that `interrupt()`
  still queues the lend on the interrupter; an interrupt of an idle pooled thread does nothing.
- **No interrupt status carried over**: `ThreadPoolExecutor` clears it before each task, unless
  stopping; a fiber that ends with the flag set - a value that won over an interrupt - must not hand
  it to the next.
- **The thread's name set per fiber**, so a thread dump still says which fiber a parked thread runs;
  and its context class loader, since a pooled thread keeps whichever its creator had.
- **Shut down at service destroy**, beside interrupting the parked fibers: idle pooled threads hold
  the webapp's class loader too.
- **Inherited thread-locals differ**: a fresh thread inherits the lender's `InheritableThreadLocal`s,
  a pooled one its creator's, whoever that was.

## Open questions

- **`Q_pool_trigger`** - what takes this off ice: a real app's CPU profile showing thread starts, a
  latency complaint, or `vaadin-blocking-listeners` becoming the common setup?
