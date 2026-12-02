# Loom: a virtual thread that wakes a UI fiber waits out its segment

A continuation reaching a *virtual* drainer runs on a platform thread while the drainer waits,
holding the session lock (`LoomUIFiberRunner.SessionCarrier.mount`; `VirtualDrainerTests` shows it
for a fiber start, a wake-up, a cascade and `runUntilPark`). For a virtual request thread that is
what it should do, checked in a browser (`R_jetty_virtual_requests`): its request waits for the
segment anyway. A virtual thread that only wakes a fiber is another matter.

Why it matters to SB-Emulators, read from its code and JDK 25's sources, not run: a foreign virtual
thread waking a parked fiber while the lock is free drains the queue itself, and on Linux JDK 25's
pollers are virtual (`Poller.Mode.VTHREAD_POLLERS`), so a fiber resumed after IO may be drained by
one.

## Open questions

- `Q_poller_submit` — a virtual poller that unparks a fiber now waits out a whole UI segment,
  holding up IO for other sockets. Route a submit made from a virtual thread that isn't one of our
  fibers through a platform thread's `session.access`, so a poller never takes the session lock?
  Our own fibers submit directly, their pretend lock only queuing. Unmeasured.

Graduates into `mount()`'s doc comment and a `D_` if a measurement shows the stall; deleted if not.
