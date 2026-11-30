# A UI fiber sees the request that started or woke it

Today `VaadinRequest.getCurrent()` and `VaadinResponse.getCurrent()` are `null` in every UI fiber
(`UIFibers`' "One thread" paragraph, pinned by `UIFibersTests.aUIFiberHasUIAndSessionButNoRequest`),
and the app is told to capture request-scoped values before starting one. That can't help Vaadin's
own code: `ui.navigate()` inside a UI fiber meets plain `NavigationAccessControl` with no request,
so the user counts as anonymous and lands on the login view (`R_access_task_no_request`) - before
the first park and after it, on every runner. Spring Boot apps are spared: Vaadin Spring reads the
login from the `VaadinSession`. The gap is the one Vaadin's own `ui.access()` has, which UI fibers
inherit; it is also `every-listener-a-ui-fiber.md`'s prerequisite, where every listener would hit
it.

Decided 2026-11-30: option A, below. Graduates when built: the rule and the options not chosen to a
`D_`, the mechanics to `UIFibers`' doc comments, the TCK test rewritten.

## The rule (A)

A UI fiber sees the request that the code which started it, or last woke it, saw - `null` when that
code had none: a background thread, an access task. So each segment runs inside the very request it
sees:

- `runLater` from a listener in request R starts the UI fiber in R's ultimate unlock, R still being
  handled; `runUntilPark` runs it in R's listener itself;
- a wake from a listener in R - a dialog's OK - resumes the UI fiber in R's drain too
  (`D_wake_is_access_task`);
- for a UIDL request both happen before the response is written (`R_access_task_no_request`), so a
  cookie set there still goes out.

Fixed: `confirm()` then `ui.navigate()`, the common case; `AuthenticationContext.logout()` from a UI
fiber, now without its roundtrip; every router-link click once listeners are auto-wrapped. Not
fixed: a UI fiber woken by a background thread - `parkAndAwait(progress, job)`, then
`ui.navigate(...)` - sees `null`, as a `ui.access()` task does.

The cost: across a park the request changes, R1 before, R2 after - headers, parameters, the remote
address. The user stays the same, being one session. And a UI fiber sees more than a `ui.access()`
task queued beside it: `runLater` is the rest of the listener, so it sees what the listener saw.

## The mechanics

- **Start.** `runLater` and `runUntilPark` capture the request and the response at the call -
  listener code, where Vaadin has them set - and `asUIFiber` sets them beside the UI. A capture in
  an access task finds `null`, since Vaadin clears every `CurrentInstance` there
  (`R_access_task_no_request`): `UIFibers.access` and a background `accessSynchronously` get none,
  for free.
- **Wake.** `newCompletable` wraps the runner's `Completable` once: `complete()` and `fail()` record
  what the waker sees before delegating, and `awaitAnchored` sets it once the park returns, where it
  already re-binds the UI. Every wake passes through the API - `parkAndAwait`'s `whenComplete`,
  `BlockingDialogs`' listeners, `AnchorWatch.end()` - so the SPI stays as it is. The first call
  wins, as the runner's does; both are called holding the session lock, so plain fields guarded by
  it suffice. A future already done completes on the UI fiber itself, which keeps its own request.
- **Inline.** `inline()` restores the caller's instances after `body`; a request a park inside
  re-bound must survive that, as the re-bound UI already does.
- **Never a stale request.** Every resume re-binds, to `null` when the waker had none: a request
  captured before a park is seen after it only if that same request woke the UI fiber.

## Not chosen

- **B, the starting request for the UI fiber's whole life.** Once R ends, the container recycles
  its request object: a later read throws or, on some containers, reads another request.
- **C, the login kept in the `VaadinSession`**, as Vaadin Spring does: a `VaadinRequestInterceptor`
  snapshotting `getUserPrincipal()`, and a `NavigationAccessControl` subclass reading it when there
  is no request. It covers the background wake too, but `isUserInRole` answers one role at a time
  and can't be snapshotted, and it is a security component in a dialogs library that every app
  would have to wire. Its home is Flow: plain `NavigationAccessControl` has the same gap with
  `ui.access()` today. Worth an upstream issue.
- **D, a roundtrip on demand** - Vaadin Spring's logout trick as API: `UIFibers.awaitRequest()`
  parks until the browser sends a request, then resumes inside it, bound by A. It fills the
  background-wake gap, but costs a roundtrip, and the app must know when to call it. Kept for when
  an app needs it.

## The response too

`VaadinResponse` is bound beside the request, decided 2026-11-30: `AuthenticationContext.doLogout`
uses it when there is one, and a UIDL response is still uncommitted during the drain. A response of
another kind may be committed already, and a write there is lost silently - as from any late code.

## Testing

In the TCK, so every runner passes it. First a red test of today's gap: a plain
`NavigationAccessControl`, `MockVaadin.login(...)` (Karibu's way to give its mock request a
principal), a `@PermitAll` route, and `ui.navigate()` to it inside a UI fiber - after a
`confirm()` answered by a click. Then:

- `runLater` and `runUntilPark` from a listener see the listener's request;
- a wake by OK's click re-binds to OK's request. Karibu keeps one mock request current for the
  whole test, so the test sets another one current before the click;
- a wake by a background thread re-binds to `null`;
- `UIFibers.access` from a background thread sees `null`;
- a park inside `runUntilPark`'s inline body leaves the caller with the request that woke it.
