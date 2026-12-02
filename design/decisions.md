# Decisions

Why this project is the way it is and not otherwise — FAQ-shaped: each entry is a question and
its current answer. Rewrite the answer when it changes; delete the entry when nobody asks any
more. An entry is earned by what it would cost to reverse — half the code base — or by research
the next person would otherwise redo (cited as its `R_`). Not an entry: windows → panels
"because that's the trend", this red over that red, `get_foo` over `is_foo?`, the testing library,
the CI host, a version bump — a comment at the site of the choice, or nothing; nothing about
`design/` itself. Cite by slug, `D_<slug>`, never by position; `grep '^## D_' design/decisions.md`
is the index. An entry is as long as its question needs: every road not taken keeps all of its
losing reasons. When you have written an entry, re-read it against the one above for consistency,
and open the doc comments it touches and delete what they already say.

---

## D_pluggable_runner — Why one API over pluggable UI fiber runners rather than one blocking mechanism?

Blocking a Vaadin listener takes two things at once: the code parks until the user answers, and
the session lock is released so the dialog reaches the browser and the answering click can be
processed. Two mechanisms do that, and each pays what the other doesn't. Virtual threads park
without holding a thread, but need JDK 24+ (`R_vt_pinning`) and reflection into the JDK plus
`--add-opens` (`R_vt_scheduler`). A platform thread of its own per UI
fiber needs none of that, but holds a thread per open dialog, and starts one for every UI fiber
(`R_thread_cost`); it runs apart from the request thread, so the request can respond
(`R_async_push_no_response`). Both run a fiber's segment while another thread holds the session
lock on its behalf, through the one wrapper they share (`D_shared_session_lock`). So app code sees
only `vaadin-blocking-dialogs`, and the runner is picked where the app is wired (**One API, any
runner**). Why not loom only: its JDK floor and its reach into JDK internals are what a
conservative line-of-business app cannot take. Why not the platform runner only: it gives up
virtual threads' scale - a parked thread's stack and its kernel thread where loom parks about a
kilobyte - and every click under `vaadin-blocking-listeners` pays a thread start. The cost we carry:
the API is only what every runner can implement — the SPI's two calls (`D_spi_split`) — and a UI
fiber may not lean on what one runner gives for free, such as a bare `future.get()` that loom
tolerates.

## D_anchored_wait — Why does a wait end when its anchor detaches, rather than with an executor scope per UI, session or tab?

A wait belongs to a component — a dialog anchors its own answer — and that component's detach is
the one signal every death of a wait sends: navigating away, closing the dialog, a session destroy
and a tab close all detach it (`R_session_destroy_detaches`). A scope — a registry of parked UI fibers
per UI or session, killed from outside — would duplicate that signal as state both runners keep
in step, so there is none, and no backstop either. The one end no anchor sees is an undeploy, as a
container may stop without destroying the sessions (`R_undeploy_sessions`): the platform runner,
whose parked fibers are threads holding the app's class loader, keeps a set of its own live fibers,
app-wide, and interrupts them at service destroy - a release of what only it holds, not a second
signal ending waits; loom's parked fibers are garbage. The verdict waits for the detaching UI's next
response, because F5 on a `@PreserveOnRefresh` route detaches the view before it re-attaches it
(`R_preserve_migration`). Why not a `VaadinRequestInterceptor.requestEnd` hook for that verdict: it
needs a `VaadinServiceInitListener` shipped in our jar, and still a fallback for a destroy outside a
request. Why no anchorless `parkAndAwait`: a wait that names no owner can only leak. Why no
interrupt at session destroy for a bare park: loom holds the lock through it
(`D_loom_holds_the_lock`), so the destroy never runs, and the lock-hold watchdog has already named
the line. The cost: a
closed `@PreserveOnRefresh` tab is noticed only at heartbeat expiry — free under loom, a held
thread under the platform runner.

## D_spi_exactly_one — Why is the runner found through `ServiceLoader`, exactly one, rather than handed in by the app?

A setter, or a runner the app builds, is global mutable state that apps take up as a wiring
API — and then "which runner runs this UI fiber?" has more than one answer, and every call must route
by runner. With exactly one on the classpath the runner is a dependency choice (**One API, any
runner**), `UIFibers` is statics over it, and none or two is an error on every call. A runner that
needs configuration reads it itself, as SPI providers do. The API's tests run in the TCK, once per
runner (`D_demo_per_runner`). Why not a scripted test runner that plays the user's click inside the park: it never
exercises the real runner, parks included; its one gift, no race between a click and an assertion,
only the background-thread runner needs. The cost: one classpath runs one runner, so demoing both
takes one app per runner.

## D_spi_split — Why does a runner implement an SPI of its own, rather than the interface apps call?

An interface both implemented and called invites every runner to redo the runner-neutral half — the
`CurrentInstance`s, the in-fiber flag (`D_in_fiber_flag`), the `ErrorHandler` routing, the anchor
watch, the inline branch — and to forget a piece of it. So `vaadin-uifiber-spi` holds only what a
runner must do, `runUntilFirstPark` and the `Completable` a fiber parks on (`D_runner_owns_park`);
`vaadin-blocking-dialogs` wraps every SPI call in that half, and a runner depends on the SPI alone.
No `runLater` in the SPI: the access tasks pending at the ultimate unlock run before the lock is
really released (`R_unlock_pushes`), so `runLater` is `session.access(() -> runUntilFirstPark(…))`
on every runner. The name: it runs UI fibers, parking included; `Spi`, as the JCA's `SignatureSpi`
beside `Signature`, because the API depends on it and so it sits in every app's autocomplete. Why not
`…Executor`: `Executor.execute` runs any task, some time, on any thread, and invites
`CompletableFuture.runAsync(…, it)` — both break the lock contract. The cost: a runner's setup
error inside `runLater`'s drain lands in the `ErrorHandler`, not at the call, so a runner checks
its setup at its own earliest point, as `SessionLockCheck` does at session init.

## D_input_exclusion — Why does `runLater` keep the session's other requests out until the UI fiber's first park, rather than just queue the UI fiber?

The double-clicked Save button: the second click must find the first click's dialog already open,
so that Vaadin's server-side modality drops it — Swing's "a modal blocks input from
`setVisible(true)`". Without it every blocking action runs twice on a fast double click. Loom gives it by construction: the UI fiber's
first segment runs inside the click request's ultimate unlock, before the lock is really released
(`R_unlock_pushes`). A runner whose UI fiber starts after the request responds pays for it: the
request waits for the UI fiber's first park or end before responding — short and bounded, unlike the
endless park of `R_async_push_no_response`. Not promised: a first segment that ends without parking
releases the lock like any listener, and a later click runs the listener again. Nor two clicks the
client sends in one request (`R_batched_clicks`): plain Vaadin runs both too, and its
`setDisableOnClick(true)` is the fix, so we document it rather than drop invocations ourselves.

## D_run_until_park — Why `runUntilPark` beside `runLater`, rather than one entry point that returns after the first park?

Code after the call sometimes must see what the UI fiber did. SB-Emulators runs every Swing listener
as a UI fiber, follows it with an epilogue that reconciles state, and its tests read that state
without a Karibu lookup — the only thing draining the access queue after `_click`. Draining it at
the call site starts the UI fiber before the listener returns, which `runLater` doesn't promise: it
works on both runners by accident, and a third might not (**One API, any runner**). Every runner's
`runUntilFirstPark` returns at the first park anyway (`D_input_exclusion`), so the promise costs
none of them anything. Why not make
`runLater` wait: inside a UI fiber it can't — the new UI fiber needs the lock its caller holds — so
`runUntilPark` runs it inline, parks included. A different promise, a different name, as
`UI.accessSynchronously` beside `UI.access`. Why loom mounts the first segment on the caller
(`R_vt_scheduler`) rather than drain: a drain also runs the access tasks queued earlier; and a
virtual caller, which can't mount it - a virtual request thread (`R_jetty_virtual_requests`) - waits
while a platform thread carries the segment, rather than return early. Why check at startup and at every start that the JDK's `start()` submits on the
caller, rather than trust CI's JDKs: on an app's JDK that submits later or elsewhere, the first
segment would run there without the session lock. So it mounts in place only on the starting
thread, elsewhere queues as an access task, late but locked, and the runner throws. Why not run the UI fiber on
the request thread itself, released at each park: the answering click would wait in the browser for
the parked request's response (`R_async_push_no_response`), the call could return only at the
fiber's end, and under Karibu no thread is left to click OK. Why exceptions go to the
`ErrorHandler`, not the caller: the segments after the first park have no caller left. Inline there
always is one, so there they go to it, as from `UI.accessSynchronously`'s inline path; reported
instead, a dead wait would let the caller go on as if `body` had finished. Why not settle the UI fibers it woke before returning: `D_wake_is_access_task`. Why no API
hook before every park for such an epilogue: Vaadin's `ui.beforeClientResponse(...)` already runs
before every UIDL, a push's included (`R_unlock_pushes`), and also sees state changed outside any UI fiber.

## D_two_helpers — Why only two `showAndAwait` helpers, rather than a `confirm(message)`, a Yes/No/Cancel and a text prompt?

Every app builds its own dialogs — texts, themes, button order — so each ready-made helper would
replicate `ConfirmDialog`'s API and still not fit. And Vaadin has no common openable type:
`ConfirmDialog` extends `Component`, not `Dialog`, and `Dialog`, `ConfirmDialog` and `Notification`
each declare their own `open()` / `close()`. So a helper is per type — `Dialog` with the app's own
answer future, `ConfirmDialog` mapped onto `ConfirmDialogOutcome` — and both live in
`BlockingDialogs`, over `UIFibers`, so no runner implements or overrides them. Anything else, a fourth
button or a progress dialog around a job, is the app's own two lines around `parkAndAwait`; the
testapp shows the progress dialog. Why no `awaitInBackground(task)`, a `SwingWorker`: without a
dialog it is one line, `parkAndAwait` on `supplyAsync`, the result on the caller's stack where
Swing's comes to `done()`; with one, the executor, the progress and Cancel are the app's.

## D_cancel_navigation — Why `BlockingDialogs.cancelNavigation(event)`, rather than `postpone().cancel()` or a blocking observer interface of our own?

A blocking `BeforeLeaveObserver` decides before it returns, and there Flow's `cancel()` lets the
navigation through (`R_postponed_navigation`). So the helper postpones, and cancels in
`beforeClientResponse`, once the Router has set the action's references. Why not our own observer
interface - a `boolean canLeave(event)`, the postpone-proceed-cancel dance in a `default`
`beforeLeave()`: it reads cleaner, but it is our shape, and Flow's maintainers lean to a new
`event.cancel()` (vaadin/flow#21472, #10095); the helper mirrors that call, so moving to it is a
one-line change. Why in the API, not `vaadin-blocking-listeners`: an observer runs in a UI fiber
without the hook too, under a `ui.navigate()` from a UI fiber. It also mends #21472's own case, a
`postpone().cancel()` that blocks on nothing.

## D_session_lock_servlet — Why does the session-lock module ship a servlet that registers nowhere, rather than install its session lock by itself?

`getSessionLock()` is a protected method of `VaadinService`, so only a service subclass can wrap the
lock (`R_vt_lock_identity`) — the app must subclass something, and a servlet is what a Vaadin Boot
or plain-servlet app already declares. `UIFiberVaadinServlet` carries no `@WebServlet`, so a library jar
never claims `/*` behind the app's back; the app's one-line subclass does. An app with a service
class of its own, Spring's, calls `UIFiberSessionLock.wrap()` from its override, and the
first request of a session with an unwrapped lock fails at init (`SessionLockCheck`), naming both
fixes. Why does that check register itself through `META-INF/services`, rather than inside the
servlet or `wrap()`: there it runs only where the lock is already wrapped, and a check the app must
register is skipped by the very app that forgot the wrap. Spring finds it too, and one also declared
as a bean just checks twice (`R_service_init_listeners`). It throws an `Error`, since an
`Exception` there is only logged. Why not seed the lock from an
`HttpSessionListener`: it needs the service name up front, loses Vaadin's instrumented lock
(`SessionLockListener`), relies on the container scanning a `@WebListener` in a library jar (Spring
Boot doesn't), and `VaadinSession.refreshLock()` forbids swapping the lock later. Why no published
Karibu fixture: an app may test with Vaadin's own UI unit testing, so the README shows the override
instead.

## D_shared_session_lock — Why do the runners share one session-lock module, rather than a copy each or the lock in the SPI?

A UI fiber never holds the session lock itself: each of its segments runs while another thread
holds it on the fiber's behalf - loom's carrier, the platform runner's lender - so every runner so
far needs the same co-owning wrapper, and the platform runner's prototype ran on a copy of loom's,
unchanged but for names. What makes the wrapper fragile is Vaadin, not the runner: the mirrored
private lock-attribute name, `VaadinSession.unlock()`'s `holdCount == 1` branch, `refreshLock()`'s
fixed instance, the `final` `hasQueuedThreads()`. A Vaadin release that moves one breaks every copy
the same way; one copy is fixed once. An app's servlet is then the same whichever runner it runs
on, so switching runners stays a dependency swap (**One API, any runner**), and both runners' TCKs
run on every build, so a change made for one can't silently break the other. Why not a copy per
runner: two copies of delicate code drift, and each Vaadin-driven fix lands twice. Why not in the
SPI module: that is on every app's classpath through the API, and `SessionLockCheck` there would
refuse an app on a runner that needs no wrapper - one that really hands the lock over, through the
lock's own `Condition`s. The price: the static methods a runner calls - `enterUIFiber()`,
`isUIFiberOf()` and the rest - are public, documented as the runners' alone, as the SPI is.

## D_loom_jdk_gate — Why does loom refuse to start on Java 21-23, rather than warn, or compile for Java 24+?

There a UI fiber parking inside any monitor deadlocks its session for good (`R_vt_pinning`), a
JDK-internal monitor included, so no code review rules it out. A warning or a README line is how
vaadin-loom#2 happened: nobody reads either until the session hangs. So the runner's constructor
throws, naming JEP 491, and every `UIFibers` call repeats it — unless
`-Dblockingdialogs.uifiber.loom.allowPinningJdk=true`, for shops stuck on 21 LTS that accept the risk. CI's
JDK 21 job sets it, so the loom tests still run on the floor we compile for. Why not `--release 24`:
the same protection as a cryptic `UnsupportedClassVersionError`, with no way out. The cost: the gate
is per JVM, so an app that never parks inside a monitor still has to opt in.

## D_ui_fiber — Why call the parkable unit a "UI fiber", rather than a block, a task or a UI thread?

The code a runner runs — one thread for its whole life, holding the session lock except while
parked — needs a noun of its own. "Block" collided with itself: a virtual thread that *blocks*
inside a `synchronized` *block*, `finally` blocks, a modal that blocks input. "Task" is Vaadin's
access task, "coroutine" Kotlin's, "flow" Vaadin's own name, "strand" is already a verb here. "UI
thread" suggests a `java.lang.Thread` per unit, which is loom's shape but not the concept's. A fiber
yields only where it chooses — here, at a park - which holds whether a virtual or a platform thread
backs it; "UI" in front keeps it from reading as Loom's own virtual thread. So always "UI fiber",
in identifiers too (`checkInUIFiber`), and the code handed in is its `body`.

## D_runner_owns_park — Why does the runner make the thing a UI fiber parks on, rather than the fiber parking on the app's `Future`?

A park is where the session lock is released, and releasing it is the runner's craft: loom
unmounts; the platform runner hands its turn back to the thread that lent it the lock
(`D_platform_lends_the_lock`); either way the thread holding the lock carries on, and its ultimate
unlock drains and pushes (`R_unlock_pushes`). So
`UIFiberRunnerSpi.newCompletable` hands out a `Completable` the runner implements, and every
`Completable.park()` releases the lock while nothing else does: IO, a bare `future.get()` and a
`Thread.sleep()` keep it (`D_loom_holds_the_lock`). That also makes the first park, where
`runUntilFirstPark` returns, a real one and never an IO wait. Why not a `CompletableFuture`: its
async callbacks run on arbitrary threads, and `cancel()` / `obtrudeValue()` are wake-ups the runner
never sees. Why not one designated releasing `Completable` per fiber: a fiber parks many times — a
confirm, then a second dialog — and a second park holding the lock would shut out its own
answering click. Why no `Condition` of the session lock for fibers: its `await()` would be a
second releasing park, with no drain and no push; one, if ever needed, is built on a `Completable`.
The cost: a bare park waiting for the user freezes the session, loudly and under every runner alike
(**One API, any runner**).

## D_wake_is_access_task — Why does a woken UI fiber settle in the session's drain, rather than before the waking call returns?

`Completable.complete()` queues the woken fiber as an access task of its session, so it runs to its
next park or end in the drain before the lock is really released (`R_unlock_pushes`): after the
waking listener, before any UIDL and before the next request. That is Swing's promise exactly — a
modal's caller runs after the OK listener returns, before the next event. The drain loops until
the queue is empty, so a cascade — A wakes B, B wakes C — settles in one go; and every wake counts
without a race, since `complete()` holds the lock and a background thread's lands through
`session.access`. For that every real release of the lock drains first, a later `park()` included;
only the first park inside `runUntilFirstPark` leaves it to the caller's own unlock. Why not an SPI
call that settles every woken fiber before returning: stronger than Swing, but every waker must
remember to call it, a plain listener calling `complete()` included. Why not a scope collecting
what a call woke: whether a wake from another thread belongs to it is a race. The cost: a test
asserting straight after `_click` still needs a roundtrip.

## D_in_fiber_flag — Why does the API itself track whether code runs in a UI fiber, rather than ask the runner?

The answer decides whether a call may park, runs inline or would deadlock, and the API gets it
exact by construction: a thread-local its wrapper sets around `body` and clears around each park —
a parked fiber isn't running, and the SPI lets a runner run another fiber on its thread meanwhile. The
runner keeps a flag of its own, since `runUntilFirstPark` must refuse a call from inside a fiber,
but the API doesn't ask it. Asking would leave one source of truth: a runner bug would send the API
down the wrong branch and silence the runner's own check with it — odd behaviour, no exception.
With two flags set independently, a disagreement either way meets the runner's
`IllegalStateException`: `runUntilFirstPark` refuses a caller inside a fiber, `newCompletable()`
and `park()` one outside. Both rest on the SPI's promise that a fiber keeps one thread
from start to end, which the `CurrentInstance`s need anyway. The cost: two thread-locals, and no
runner mounting a raw `Continuation` on whichever carrier is free — which would strand
`UI.getCurrent()` on the old carrier anyway.

## D_loom_holds_the_lock — Why does loom hold a carrier through a UI fiber's IO, rather than let the lock go at every unmount?

A UI fiber unmounts at any blocking call — a socket read, `sleep`, a contended lock — not only at a
park (`R_vt_unmount_ends_segment`). Ending the access task there would break the SPI's "only
`park()` releases the lock": a JDBC call before the first dialog lets the double click in
(`D_input_exclusion`), and one UI fiber is atomic on one runner, interleaved on another. So the
carrier stays in its access task, holding the lock, for the UI fiber's next continuation. That
costs a platform thread per IO wait — what a plain listener and Swing's EDT pay; Vaadin's lock is
thread-owned and the response needs it anyway. Loom's "a park holds no thread" is for waiting on a
human. Accepted, two new deadlocks. A UI fiber waiting on what a parked one holds — a row locked
across a `confirm()` while another tab of the session updates it — waits out the DB's lock
timeout, as on the platform runner, and as Swing with a `DOCUMENT_MODAL` dialog. A Java monitor held
across a park has no timeout, and freezes the session for good where Swing's one EDT would re-enter
it; the fix is the app's: decide under the lock, ask outside it. A UI fiber waiting on
a lock its own carrier holds — a listener inside `synchronized (cache)` calling `runUntilPark`, the
body taking `cache` too — never ends; Swing's EDT would re-enter it, being one thread. The
session lock is spared: `UIFiberSessionLock` makes the UI fiber its carrier's co-owner. Why a
WARN watchdog (`LOCK_HOLD_WARN_SECONDS`) rather than thread dumps: the JVM sees no Java-level
cycle, and the stuck line sits on a virtual thread `jstack` omits.

## D_platform_lends_the_lock — Why does the platform runner run a UI fiber only while a thread holding the session lock lends it its turn, rather than let the fiber take the lock itself?

Each UI fiber is a platform thread of its own that runs only while a thread holding the session lock
lends it its turn and waits (`PlatformUIFiberRunner`), the fiber co-owning the lock meanwhile
(`D_shared_session_lock`). So the lock never goes free between a listener and the fiber's first
segment, nor between a wake and the woken segment, and the SPI's contract holds as written: the
runner passes the TCK unchanged. The fiber never drains and never pushes - the lender's ultimate
unlock does, after the segment. IO, a `sleep` or a bare `future.get()` keep the lock with nothing
added: the lender waits for a park or an end, and a platform thread doesn't unmount, so loom's held
carrier and its watchdog have no counterpart (`D_loom_holds_the_lock`), and a stuck fiber shows in
`jstack`. Any thread can lend, a virtual request thread too. It is loom's own shape when a
virtual thread drains: that one waits, holding the lock, while a platform thread carries the
segment.

Why not let the fiber take the lock itself whenever it wins it, as approaches 4 and 5 of
`APPROACHES.md` do: the click's request responds before the dialog opens, so a double click runs the
action twice (`D_input_exclusion`), and another request may run before the woken code
(`D_wake_is_access_task`). Why not lend through a `Condition` of the session lock, the fiber really
owning it, which needs no servlet (approach 7, weighed 2026-11-30): a `ReentrantLock` can't be
handed to a chosen thread, so at each handoff it is free for an instant. A thread queued ahead of
the fiber - another tab's request, a heartbeat - goes first, a background `ui.access` can barge in,
and its ultimate unlock pushes the listener's half-done state; a fair lock still lets the queued go
first. Shipping that as a servlet-free mode means loosening the SPI's contract.

Why a fresh thread per UI fiber, gone when `body` ends, rather than a pool: a thread-local one fiber
leaves behind - the app's own, the MDC, a missed cleanup - never reaches the next fiber, possibly
another user's. A pooled request thread carries such leftovers too, but loom's fresh virtual threads
don't, and switching runners must not change it (**One API, any runner**). A pool would cut a UI
fiber's start to a fraction of a thread start (`R_thread_cost`), a saving no app has shown to matter
yet; and a bounded pool, once exhausted, would block `runUntilFirstPark`'s caller - a request - for
good.

The cost: a platform thread per open dialog, its stack committed as deep as the code went before it
parked (`R_thread_cost`); a thread start per UI fiber, every click under `vaadin-blocking-listeners`;
and a hand back lost to a bug freezes the session, the lender waiting for good with the lock held.
A parked fiber's thread is a GC root, where loom's is garbage once its session goes - hence the
runner's set of live fibers (`D_anchored_wait`).

## D_demo_per_runner — Why are the demo and every runner-neutral test one shared source, run by an abstract class each runner extends, rather than a copy per runner?

A classpath holds one runner (`D_spi_exactly_one`), so each runner needs its own app and its own
test run; a copy per runner would drift, and a second runner would pass a weaker copy unnoticed.
So the routes live in `testapp-common`, on the API alone (**One API, any runner** made visible),
and each app is `Main`, its servlet and its runner jar. The tests are abstract classes each runner
extends once: the demo's `DemoTest` and `BrowserDemoTest`, in `testapp-common`'s test fixtures,
per app; the SPI's contract and the API's tests, `vaadin-uifiber-tck`'s `UIFiberRunnerTck`, per
runner module, beside its own tests. Their abstract methods return the runner's Karibu servlet, or
the app's `VaadinBoot`; Gradle runs only a
module's own test classes, and JUnit resolves the inherited `@Nested` scenario classes from that
subclass, so every runner runs every test. Why not a JUnit `@Suite` per app plus a `ServiceLoader`
for the servlet: a new dependency, and a missing `META-INF/services` entry fails at run time, where
a missing `createServlet` fails to compile. Why not one subclass per scenario: a runner could
forget one. The cost: the API module tests `RunnerLoader` alone; its other tests run in a runner's.

## D_request_in_ui_fiber — Why does a UI fiber see the request of whoever started or last woke it, rather than none?

Vaadin's own code reads the request, and "capture it before starting the UI fiber" can't reach
that: plain `NavigationAccessControl` takes the user from it, so a `ui.navigate()` after a
`confirm()` met an anonymous user (`R_access_task_no_request`). So `runLater`, `runUntilPark` and
every wake capture the caller's request and response, and the UI fiber binds them for the segment
that follows - which runs inside that very request, a listener's or the drain of the one whose click
woke it; for a UIDL request, before its response is written. Why not the starting request for the
UI fiber's whole life: once it ends, the container recycles it. Why not the login kept in the
`VaadinSession`, as Vaadin Spring does: `isUserInRole` answers one role at a time, and every app
would have to wire a security component from a dialogs library; plain `NavigationAccessControl`
has the same gap with `ui.access()`, so that fix belongs in Flow. Why not a roundtrip on demand, an
`awaitRequest()`: the app must know when to call it - kept for when an app needs one. The cost: the
request changes across a park, and a UI fiber a background thread starts or wakes sees none, as an
access task does.

## D_thread_local_carrier — Why does the app set a capture-and-restore hook through a static setter on `UIFibers`, rather than the library carrying thread-locals itself or finding the hook through `ServiceLoader`?

Whatever a servlet filter sets on the request thread stays there: Spring's `RequestContextHolder`,
the logging MDC, a tracing span. With `vaadin-blocking-listeners`, every listener would lose it.
Nothing lists a thread's thread-locals, and copying the whole map by reflection would also copy what
belongs to that one thread: a `ReentrantReadWriteLock`'s per-thread hold counts, a JDBC connection
bound to its transaction. So whoever owns a thread-local names it. The app's `ThreadLocalCarrier`
captures on one thread and returns a snapshot that opens an `AutoCloseable` on another, which is the
shape of both Micrometer's `ContextSnapshot` and OpenTelemetry's `Context`
(`R_context_propagation_accessors`).

Why not depend on context-propagation, or pick it up from the classpath: that's magic to save the
app one line, and an app on plain OpenTelemetry has no use for it.

Why a static setter, when the runner comes through `ServiceLoader` (`D_spi_exactly_one`): the runner
is an implementation the classpath chooses, but the hook is the app's configuration. As a lambda it
takes its parameters and beans, and the app sets it in `main()` or a `VaadinServiceInitListener`.
`D_spi_exactly_one` rejected a setter for the runner because it would make the runner ambiguous;
changing the hook affects only later captures.

Why capture alongside the request, and only in one (`D_request_in_ui_fiber`): the segment runs
inside that request, so the values are still live. The thread draining an access task may be
serving another session's request, so carrying from there would hand this session's UI fiber
another user's `RequestContextHolder`.

Why log a failing carrier rather than throw: the waker's capture runs before the runner's
`complete()`, so a throw would leave the UI fiber parked for good.

The cost:
- A UI fiber that a background job wakes loses the job's span and MDC.
- A value the UI fiber sets itself for a carried key doesn't survive a park, and a scope it opens
  around a dialog interleaves wrongly with the per-segment scopes.
- The carrier is global to the class loader, so a test that sets one sets `null` back.

## D_karibu_action_ui_fiber — Why does each Karibu user action run as a UI fiber of its own, through Karibu's interceptor, rather than the whole test in one or each action wrapped by hand?

With `vaadin-blocking-listeners` each RPC invocation is a UI fiber that `runUntilPark` starts from
the request thread; Karibu fires listeners from the test thread, past the RPC path
(`R_rpc_dispatch`). So the test thread plays the request thread, with `runUntilPark` as Karibu's
`clientInvocationInterceptor` (`R_karibu_client_invocation`): each user action is its own UI fiber
and returns at its first park, so the dialog is there for the test's next line to answer, and the
test, in no UI fiber, waits for background threads as before. The hook is Karibu's own and knows
nothing of UI fibers (karibu-testing#217), so it makes sense without this library. Why not the
whole test in one UI fiber, a JUnit `InvocationInterceptor`: the first blocking listener runs
inline in the test's own UI fiber (`D_run_until_park`) and parks it, the test waiting for a dialog
only the test could answer; and a UI fiber lets go of the lock only by parking, which breaks
`clientRoundtrip()`'s brief let-go. Why not wrap each action by hand, `runUntilPark(() ->
_click(button))`: a project wraps only what it remembers, and Karibu's own helpers - a grid's, a
combo box's, a menu's - and every value change slip through; and the wrap moves Karibu's refusals
and a listener's failure before its first park into the UI fiber, so they reach the `ErrorHandler`
and fail the test only at its end. Why not Karibu through the real RPC path, a UIDL invocation
handed to `ServerRpcHandler`: production's behaviour exactly, `mSync`'s two steps included, but a
rewrite of Karibu, whose point is the direct call. Why the app writes the lambda, rather than the
listeners jar offering a method so that the line won't compile without the jar: an app may not
test with Karibu at all, and the jar would gain an API that only Karibu tests call. The cost:
installed without the jar, it makes tests more lenient than production - a listener blocking
without `runLater` passes.

## D_blocking_listeners — Why does an opt-in jar run every client invocation in a UI fiber, hooked into Flow's RPC dispatch, rather than each listener calling `runLater`?

Wrapping each listener in `runLater` is tedious, and a forgotten wrap shows only when the dialog
throws "runs no UI fiber"; with the jar, `if (confirm("Delete?")) delete();` works in any listener
as written. Flow's seam is the RPC dispatch (`R_rpc_dispatch`), added through
`ServiceInitEvent.addRequestHandler()` ahead of the built-in handler: it overrides no
`VaadinService` method, so it composes with any service subclass - loom's, which overrides
`getSessionLock` alone, and Spring's (`R_service_init_listeners`). Why `runUntilPark`, not
`runLater`: `runLater` would run every listener after the response's UIDL is built - every change
pushed, an app without `@Push` broken even where nothing parks, `@ClientCallable` results late;
`runUntilPark` keeps the invocations' order and `D_input_exclusion`. Why not wrap only the
listeners that park: a stack already running can't move into a UI fiber, so every invocation pays
for one up front. Why opt-in, the jar's presence the switch as the runner's is
(`D_spi_exactly_one`): it moves every listener of the app off the request thread, and the request's
thread-locals other than Vaadin's stay behind unless the app sets a carrier
(`D_thread_local_carrier`). Why refuse
`@Push(transport = WEBSOCKET)` rather than wrap what still arrives over XHR before its socket
connects (`R_rpc_dispatch`): some listeners would run in a UI fiber and others not, so it fails
loudly at UI init, as `SessionLockCheck` refuses an unwrapped lock; the app's own later
`setTransport(WEBSOCKET)` goes uncaught. Why not our own `UI.access()`, a UI subclass set through
the `UI` init parameter: it would reach upload success callbacks, which Vaadin delivers through
`ui.access()`, but it also turns every signal effect into a UI fiber, returns a `Future` done once
the UI fiber is queued unless reimplemented, and clashes with the app's own UI subclass;
`UIFibers.access(ui, body)` is it, explicitly. The cost: a UI fiber per invocation - `Grid`'s
`setRequestedRange`, an `EAGER` text field, a poll; Vaadin's own frames park too - the client
router's navigation while an observer asks, and a component's event, half-fired until the answer
unless a modal makes the UI inert; and an explicit `runUntilPark` in a listener runs
inline (`D_run_until_park`), so an epilogue after it misses the response that shows the dialog
unless it moves into `ui.beforeClientResponse`. Why a listener's failure fires no
`RpcInvocationFailedEvent` and reaches the `ErrorHandler` without its component: it goes there as
any UI fiber's, the same wherever it throws (`D_run_until_park`). Rethrown on the request thread
when it came before the first park, the same `throw` would be reported two ways, depending on
whether a dialog ran first; fired from the UI fiber, the event would arrive off the request thread,
and after a park past `RpcInvocationEndedEvent`, both against its contract (`R_rpc_dispatch`). The
ended event, at the first park, still times what the events are for: the session lock held.

## D_vaadin_floor — Why do the API, the SPI and the runners run on Vaadin 24 while `vaadin-blocking-listeners` needs 25, checked by compiling against 24 rather than testing on it?

Vaadin 24 on Java 17 is where a Swing app moving to the web often lands, and they need nothing
25 adds: a `ConfirmDialog` the app closes is noticed through its `opened` property, which both
have, not 25's `ClosedEvent` (`R_confirm_dialog_close`). The listeners jar needs 25 twice over:
its `RpcInvocationHandler` takes Jackson 3's `JsonNode`, elemental's `JsonObject` on 24, and it
pauses the client router through `UIInternals.getWrapperElement()`, 25 only. A 24 variant is a
second copy of the hook on another JSON API that no test runs; a 24 app wraps its blocking
listeners in `runLater` instead. On 24 the jar fails the startup, naming that way out, as it
refuses `WEBSOCKET` (`D_blocking_listeners`), rather than leave it to a linkage error later. Why
compile against 24 rather than test on it: every test, the TCK and the demo run on 25 alone -
Vaadin 25 needs Java 21, and the TCK covers the listeners jar too, so a run on 24 means a TCK
without it. Compiling against the floor fails on a 25-only call - it caught `addClosedListener` -
and the tests on 25 fail on a 24 API that 25 dropped. Neither catches 24 behaving differently at
runtime, so where the API leans on how Vaadin behaves, 24's source is read too
(`R_preserve_migration`).
