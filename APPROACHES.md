# Blocking a Vaadin listener: the approaches

Every way we know of to make a Vaadin Flow listener wait for a dialog's answer -
`if (confirm("Delete?")) delete();` - what each one does, whether it works, how we know, and which
runner of this library implements it. Most are not implemented: of the nine, this library ships
two. On top of either, an opt-in jar lets approach 1's code run
[as written](#writing-approach-1-on-top-vaadin-blocking-listeners).

Vaadin's own way is not to block at all: the dialog's listeners carry the logic on. That is the
right way for new code. Blocking is for code that can't take it - typically a Swing application
being ported, where every caller of every dialog would have to turn into a callback too.

## What blocking has to get right

A listener runs on an HTTP request thread, holding the Vaadin session lock. Vaadin sends the UI's
changes to the browser in the request's response, or pushes them (`@Push`) when the session lock
is fully released; and the browser sends the next click only once the previous request has its
response. Waiting for a dialog there must get three things right:

1. **Shown** - the dialog reaches the browser while the code waits.
2. **Answered** - the click on OK reaches the server and wakes the code.
3. **Prevents rapid actions** - a quick next click can't slip in where Swing's modal dialog
   wouldn't let it. Before the dialog opens: a double click finds the dialog already open, so Vaadin
   ignores the second click as it ignores any click outside a modal dialog, rather than start the
   action twice. After OK: the code after the dialog runs right after OK's listener, before the
   session handles any other request - a quick next click included.

The first two decide whether it works at all; the third whether Swing code can be ported onto it
safely. Every approach below that works needs `@Push`.

## The approaches

| # | Approach | Shown | Answered | Prevents rapid actions | Held while waiting | Catch | Runner |
|---|---|---|---|---|---|---|---|
| 1 | Block in the listener | no | no | - | an HTTP thread and the session lock | the session hangs | - |
| 2 | Unlock, then block in the listener | yes | **no** | - | an HTTP thread | the browser holds the click back | - |
| 3 | Pool thread, `ui.access()` around each UI change | yes | yes | no | a pool thread | code blocks or touches the UI, never both | - |
| 4 | Pool thread holds the lock, unlocks to block | yes | yes | no | a pool thread | counts the lock's holds | - |
| 5 | Pool thread awaits a `Condition` of the lock | yes | yes | no | a pool thread | the blocking is built into each dialog | - |
| 6 | Virtual thread, run as access tasks | yes | yes | yes | nothing: heap | Java 24+, `--add-opens`, a servlet | `vaadin-uifiber-loom` |
| 7 | Pool thread, lent the lock through a `Condition` | yes | yes | yes | a pool thread | another tab's request can slip in at a handoff | idea |
| 8 | A thread of its own, co-owner of the lock its caller lends | yes | yes | yes | a platform thread | a servlet | `vaadin-uifiber-platform` |
| 9 | Kotlin coroutines | yes | yes | ? | nothing: heap | Kotlin; `suspend` all the way up | out of scope |

Each section below ends with how we know: measured in a browser, read in the source of Vaadin or
the JDK, reasoned from the code, or taken from someone else's demo. The evidence itself is in
[`design/research.md`](design/research.md), under the `R_` names cited.

### 1. Block in the listener

```java
button.addClickListener(e -> {
    if (confirm("Delete?")) delete();   // confirm() opens a dialog and joins its future
});
```

The request thread waits holding the session lock. The dialog would reach the browser in the
response, which is never written, or in a push when the lock is released, which never happens; and
OK's request couldn't take the lock anyway. The session hangs for good.

*How we know:* Vaadin's source - changes go out when the lock is released (`R_unlock_pushes`).
Matthias Perktold's demo starts here too, as *Deadlock*.

### 2. Unlock, then block in the listener

The approach as Matthias first described it in 2023, written up in the last section of
[Vaadin And The Problem of Blocking Dialogs](https://mvysny.github.io/vaadin-blocking-dialogs/):
the listener releases every hold of the session lock - it is reentrant - then blocks, and once
answered takes the lock again and carries on, on the same stack.

```java
int holds = ((ReentrantLock) session.getLockInstance()).getHoldCount();
for (int i = 0; i < holds; i++) session.unlock();   // the last one pushes the dialog
try {
    answer = future.get();
} finally {
    for (int i = 0; i < holds; i++) session.lock();
}
```

The dialog does reach the browser: the last unlock pushes it, and the browser paints it. The answer
never comes back. The browser keeps one request in flight, and the listener's request is still in
flight - only a response ends it, and a push is not a response. So the loading indicator spins on,
and the click on OK waits in the browser ("Postpone sending invocations to server because of active
request" in its console) for a response that is waiting for that click. `WEBSOCKET` and
`WEBSOCKET_XHR` behave the same. Faking the response with a non-async push ends the request in the
browser, but the real response still follows, and the browser then throws.

Even if the click got through, every open dialog would hold an HTTP thread; enough of them, and the
servlet container stops answering anyone.

Whether some older Vaadin let the click through, we haven't checked. Matthias's demo, published in
2024, blocks on a pool thread from its first commit - approaches 3 to 5.

*How we know:* measured 2026-09-01 on Vaadin 25.2.6 in Firefox, and read in the Flow client's
source (`R_async_push_no_response`).

### 3. Pool thread, `ui.access()` around each UI change

Matthias's *No Lock*. The listener hands its code to a pool thread and returns. The pool thread
holds no lock, so it may block; each UI change goes into `ui.access()`, whose release pushes it.

```java
button.addClickListener(e -> executor.execute(() -> {
    CompletableFuture<String> name = askName(ui);   // ui.access(dialog::open) inside
    String answer = name.join();                    // no lock held: fine
    ui.access(() -> Notification.show("Hi, " + answer));
}));
```

It works, but in Matthias's words, "you can either block or make changes to the UI, but never
both": code holding the lock must not block, and code that blocks must not touch the UI. Swing code
mixes the two on every line, so porting it means splitting it - the very rewrite blocking was meant
to spare. Nor does it prevent rapid actions: the click's request responds before the pool thread
opens the dialog, so a fast double click starts the action twice; and the code after `join()` runs
whenever `ui.access()` gets the lock, possibly after a quick next click.

*How we know:* it is Vaadin's documented pattern for background threads, and Matthias's demo; the
rapid-action claims are reasoned from the code, not measured.

### 4. Pool thread holds the lock, unlocks to block

Matthias's *Release Lock*: approach 2's unlock, block, lock again, moved onto a pool thread that
holds the session lock for the whole code - `ui.accessSynchronously()` around it. The code reads
like Swing again, one stack and UI changes anywhere, and as the HTTP thread has responded, the
click on OK gets through.

```java
button.addClickListener(e -> executor.execute(() -> ui.accessSynchronously(() -> {
    String name = blockingWait(askName());   // unlock every hold, join(), lock again
    Notification.show("Hi, " + name);
})));
```

The catch: the pool thread is on its own. It takes the lock whenever it wins it, and nobody waits
for it.

- The click's request responds before the pool thread opens the dialog, so a fast double click
  starts the action twice.
- OK's request completes the future and finishes. The woken code then competes for the lock with
  every other thread - another request may run first - and its changes go out in a push of their
  own.
- In a browserless test, the assertion after a click races the pool thread.
- It counts holds on the lock, which must be a `ReentrantLock`. Matthias: "If this sounds like an
  ugly hack, that's because it is. But it works."

*How we know:* the push at the last unlock, and a pool thread parking while the click arrives as an
ordinary request, were measured 2026-09-01 on Vaadin 25.2.6 (`R_unlock_pushes`,
`R_async_push_no_response`); the rapid-action claims are reasoned from the code.

### 5. Pool thread awaits a `Condition` of the lock

Matthias's *Await Lock*: as 4, but the wait is `await()` on a `Condition` of the session lock,
which releases every hold and takes them all back on waking - no counting. OK's listener calls
`signal()`.

```java
Condition answered = session.getLockInstance().newCondition();
dialog.open();
ui.push();                          // await() releases the lock without pushing
answered.awaitUninterruptibly();    // OK's listener calls answered.signal()
```

`await()` releases the lock through the JDK's lock machinery and never runs Vaadin's unlock, so
nothing gets pushed - hence `ui.push()` first. The pool thread is on its own as in 4, with the same
gaps for rapid actions. And, as Matthias points out, the blocking is built into each dialog: a
dialog can no longer hand out a future and leave it to its caller whether to block on it.

*How we know:* Vaadin's source for the missing push (`R_unlock_pushes`); that `ui.push()` makes up
for it is Matthias's demo, not measured by us.

### 6. Virtual thread, run as access tasks - `vaadin-uifiber-loom`

The code runs on a virtual thread whose every step - from the start to the first wait, from one
wait to the next - runs as one of the session's access tasks, on whichever thread holds the lock.
A wait unmounts the virtual thread: the access task ends, and the session's ordinary unlock pushes
the dialog. The click on OK queues the next step as an access task, which OK's own request runs
before it lets go of the lock. The first step runs inside the click's own request, so the session
handles nothing else until the dialog is open. IO or `sleep` inside a step keep the lock, as in a
listener.

So it prevents rapid actions, and nothing is held while the user thinks: a waiting virtual thread
is a heap object. The price is paid in the JDK:

- **Java 24+.** Before [JEP 491](https://openjdk.org/jeps/491) a virtual thread waiting inside
  `synchronized` pins its carrier, which deadlocks the session (`R_vt_pinning`); the runner refuses
  to start on Java 21-23 unless told to accept the risk.
- **`--add-opens java.base/java.lang=ALL-UNNAMED`.** No public API runs a virtual thread on a
  scheduler of our own (`R_vt_scheduler`).
- **A servlet**, or a `getSessionLock()` override: the lock is owned by the thread carrying the
  virtual thread, and the virtual thread must count as its co-owner (`R_vt_lock_identity`).

HTTP requests may run on virtual threads: a continuation can't mount on one, so a platform thread
carries the step while the virtual request thread waits, holding the lock.

*How we know:* the test suite every runner must pass, loom's own tests, and the demo clicked
through in Chromium, its requests served by virtual threads (`R_jetty_virtual_requests`). The
[README](README.md#requirements) has the setup.

### 7. Pool thread, lent the lock through a `Condition` - an idea

Approach 4's pool thread, with approach 6's guard against rapid actions. The pool thread runs only
while a thread holding the session lock *lends* it the lock and waits: the click's request for the
first step, the request that answers for each later one. The lender `await()`s a `Condition` of the lock, the pool
thread takes the lock and runs to its next wait, then hands the lock back, and the lender carries
on. The pool thread never pushes; the lender's ordinary unlock does, as in 6. No servlet, and no
JDK floor of its own.

The gap: a `ReentrantLock` can't be handed to a chosen thread, so at each handoff the lock is free
for an instant. The same tab's quick next click still can't get in - the browser is still waiting
for the lender's response - so rapid actions are prevented. But a thread already waiting for the
lock - another tab's request, a heartbeat - goes first, and its unlock may push half-done changes
to the browser.

*How we know:* a design, neither built nor probed.

### 8. A thread of its own, co-owner of the lock its caller lends - `vaadin-uifiber-platform`

As 7, but the lender keeps the lock and just waits, and a session-lock wrapper makes the code's
thread the lock's co-owner meanwhile - the wrapper loom uses for its virtual threads. The lock
never goes free between steps, so nothing gets in between them at all - not even 7's other tab.
Each piece of blocking code gets a platform thread of its own, started for it and gone when it
ends, so nothing it leaves in a thread-local reaches the next. Loom runs this very shape when the
thread running its access task is itself virtual: a platform thread carries the step while the
virtual thread waits, holding the lock.

Against 6: no JDK floor of its own beyond the API's Java 17, no `--add-opens`, nothing pins, and a
waiting dialog shows in `jstack`. It keeps 6's servlet.
The cost is one platform thread per open dialog, held while the user thinks - and for a tab closed
on a `@PreserveOnRefresh` route, until the session notices the missed heartbeats, about 15 minutes
by default - and a thread start for every piece of blocking code. HTTP threads are held only while
a step runs, as by any listener.

*How we know:* the test suite every runner must pass, the runner's own tests, and the demo clicked
through in Chromium, its requests served by virtual threads (`R_jetty_virtual_requests`). The
[README](README.md#choosing-a-runner) has what it costs.

### 9. Kotlin coroutines

The Kotlin compiler turns a `suspend` function into a state machine that can stop at a suspension
point and resume later, a dispatcher running each piece in `ui.access()`. It works on any JVM. But
only a `suspend` function suspends: a plain blocking call - JDBC, `Thread.sleep()` - blocks its
thread as usual, and every caller of a suspending dialog must be `suspend` itself, up to the
listener. Out of scope here: this library is for Java code. See
[Vaadin and Kotlin Coroutines](https://mvysny.github.io/vaadin-and-kotlin-coroutines/).

*How we know:* not examined here; whether it prevents rapid actions depends on the dispatcher.

## Writing approach 1 on top: `vaadin-blocking-listeners`

Approaches 3 to 8 all take the code out of the listener, which hands it to another thread and
returns - with this library, `UIFibers.runLater(() -> ...)` around each listener that may block.
Forget one, and its dialog fails at run time.

`vaadin-blocking-listeners` hands off every listener itself, so approach 1's code works as written:

```java
button.addClickListener(e -> {
    if (confirm("Delete?")) delete();   // already in a UI fiber
});
```

It hooks Flow's RPC dispatch, where everything the browser sends arrives - a click, a value change,
a `@ClientCallable` method, a navigation - and runs each in a UI fiber, inside the request until it
ends or first waits. So it rides on whichever runner the app has, approach 6 or 8, and keeps that
runner's guard against rapid actions.

Why every listener, rather than only those that block: a stack already running can't move to
another thread, so a listener must be in a UI fiber before it knows whether it will block. The cost
is a UI fiber for every call the browser sends, Vaadin 25+, and no plain `WEBSOCKET` push; the
[README](README.md#listeners-that-block-as-written) has the rest.

*How we know:* the test suite every runner must pass sends UIDL requests through the hook, and the
demo's listeners, written without `runLater`, are clicked in a browser (`R_rpc_dispatch`).

## Credits

Approaches 1 and 3 to 5 come from [Matthias Perktold's demo](https://github.com/mperktold/blocking-dialogs/),
whose README walks through them, and approach 2 is how he first described the idea; 7 and 8 grow
out of them.
Approach 6 grew out of [vaadin-loom](https://github.com/mvysny/vaadin-loom).
