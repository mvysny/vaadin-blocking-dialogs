# Browserless testing of blocking code: each Karibu action a UI fiber

With `vaadin-blocking-listeners`, production runs every client-to-server invocation in a UI fiber of
its own. Karibu fires the listeners straight from the test thread, never through the RPC path
(`R_rpc_dispatch`), so a listener that blocks failed with "runs no UI fiber" unless the test wrapped
each action in `runUntilPark` by hand. Split off `every-listener-a-ui-fiber.md`'s `Q_karibu`
2026-12-01.

Without the listeners jar nothing is broken: a listener's own `runLater` queues the UI fiber, and
Karibu's `clientRoundtrip()` drains it.

**Built 2026-12-01** in Karibu 2.8.0
([karibu-testing#217](https://github.com/mvysny/karibu-testing/issues/217)):
`KaribuConfig.clientInvocationInterceptor` runs around each simulated client invocation, and
`MockVaadin.runAsClientInvocation` runs the test's own calls into the app the same way. The demo
installs it in `DemoTest`; no hand wraps are left. Karibu stays unaware of blocking dialogs.

To graduate: the how-to to README beside the listeners jar's own section
(`every-listener-a-ui-fiber.md`'s step 7), the why to a `D_`; then delete this file.

## What a project writes

```java
@BeforeEach
public void setupVaadin() {
    // before setup(): the first navigation is an invocation too
    KaribuConfig.setClientInvocationInterceptor((invocation, proceed) -> UIFibers.runUntilPark(proceed));
    MockVaadin.setup(...);
}

@AfterEach
public void tearDownVaadin() {
    MockVaadin.tearDown();
    KaribuConfig.setClientInvocationInterceptor(ClientInvocationInterceptor.DIRECT);  // a global
}

@Test
public void deleteAsks() {
    _click(_get(Button.class, spec -> spec.withText("Delete")));   // a UI fiber; returns at the dialog
    _fireConfirm(_get(ConfirmDialog.class));
    MockVaadin.clientRoundtrip();                                   // the listener resumes in the drain
    expectNotifications("Deleted");
}
```

## Why one UI fiber per user action, not one per test

Karibu's model: the test runs as if it were a listener, holding the session lock on the test thread,
and waits for background threads by letting the lock go briefly (`clientRoundtrip()` drains the
`ui.access` queue). Production's: each request is handled holding the lock, and each invocation in
it runs as a UI fiber that `runUntilPark` starts from the request thread.

So the test thread plays the request thread, and each Karibu user action is an invocation: its own
UI fiber, started with `runUntilPark` from outside any UI fiber. Returning at the first park, the
dialog is there for the test's next line to answer; and the test thread, in no UI fiber, waits for
background threads as before.

The whole test in one UI fiber, a JUnit `InvocationInterceptor` around each test, doesn't work: the
first blocking listener runs inline in the test's own UI fiber (`D_run_until_park`) and parks it -
the test waits for a dialog that only the test could answer. And a UI fiber lets go of the lock only
by parking, so Karibu's brief let-go breaks.

## Why a hook in Karibu

- **Helpers per project**, as the demo's `DemoTesting.click` was, wrap only what the project
  remembers to; Karibu's own helpers - a grid's, a combo box's, a menu's - and every value change
  slip through.
- **Karibu through the real RPC path**, a UIDL invocation handed to `ServerRpcHandler`, would be
  production's behaviour exactly; but a Karibu rewrite, and the direct call is its whole point.

## What Karibu 2.8.0 does, checked on the demo

The design is Karibu's, in its own `design/decisions.md`; what the demo and a probe confirmed:

- **The test's line fails**: Karibu's own refusals - a disabled button - before the interceptor;
  a failure the action hands to the `ErrorHandler`, as `runUntilPark` does outside a UI fiber,
  thrown from the helper. What fails after the first park fails in a drain, as before.
- **Only what the browser sends as an RPC**: Upload's request-side events run in no UI fiber, as in
  production; its `AllFinishedEvent`, a DOM event in production, in one.
- **A helper on a thread other than the test's is no invocation**: a leftover hand wrap,
  `runUntilPark(() -> _click(button))`, runs as with 2.7.3, the test's F5 a new user action. A
  reload or session close that the hand-wrapped action itself requests is unsupported.
- **The first navigation** runs in a UI fiber, if the interceptor is set before `MockVaadin.setup()`.

## Only with the listeners jar

Without it production runs no listener in a UI fiber, so a project installing `runUntilPark` anyway
gets Karibu tests more lenient than production: a listener blocking without `runLater` passes.

Decided 2026-12-01: the app writes the `runUntilPark` lambda itself, and README shows it in the
listeners jar's section, saying "only with the listeners jar". Not a method of the listeners jar,
which would make the line fail to compile without the jar: an app may not test with Karibu at all,
and the jar would gain an API that only Karibu tests call.

## Open questions

None left.
