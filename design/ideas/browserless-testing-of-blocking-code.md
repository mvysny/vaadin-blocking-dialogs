# Browserless testing of blocking code: each Karibu action a UI fiber

With `vaadin-blocking-listeners`, production runs every client-to-server invocation in a UI fiber of
its own. Karibu fires the listeners straight from the test thread, never through the RPC path
(`R_rpc_dispatch`), so a listener that blocks fails with "runs no UI fiber" - after `_click()`,
`_setValue()`, a grid selection, an upload, a router link, or the test's own `UI.navigate()`. The
demo patches clicks by hand (`DemoTesting.click`, `_click()` inside `runUntilPark`) and navigation
(`LeaveTests.leaveFor`); value changes and the rest aren't covered. Split off
`every-listener-a-ui-fiber.md`'s `Q_karibu` 2026-12-01.

Without the listeners jar nothing is broken: a listener's own `runLater` queues the UI fiber, and
Karibu's `clientRoundtrip()` drains it.

Karibu stays unaware of blocking dialogs: whatever it gains must make sense without them.

Graduates if built: the how-to to README, the why to a `D_`, Karibu's side to Karibu itself.
Rejected: README says which Karibu helpers need wrapping, by hand.

## What a project would write

```java
@Test
public void deleteAsks() {
    _click(_get(Button.class, spec -> spec.withText("Delete")));   // a UI fiber; returns at the dialog
    _fireConfirm(_get(ConfirmDialog.class));
    MockVaadin.clientRoundtrip();                                   // the listener resumes in the drain
    expectNotifications("Deleted");
}
```

The same as today with `runLater`, minus the wraps - set up once per project (`Q_karibu_install`).

## Where the UI fiber goes: one per user action, not one per test

Karibu's model: the test runs as if it were a listener, holding the session lock on the test thread,
and waits for background threads by letting the lock go briefly (`clientRoundtrip()` drains the
`ui.access` queue). Production's: each request is handled holding the lock, and each invocation in
it runs as a UI fiber that `runUntilPark` starts from the request thread.

So the test thread plays the request thread, and each Karibu user action is an invocation: its own
UI fiber, started with `runUntilPark` from outside any UI fiber. Returning at the first park, the
dialog is there for the test's next line to answer; and the test thread, in no UI fiber, waits for
background threads as before.

Why not the whole test in one UI fiber, a JUnit `InvocationInterceptor` around each test: the first
blocking listener runs inline in the test's own UI fiber (`D_run_until_park`) and parks it - the test
waits for a dialog that only the test could answer. And a UI fiber lets go of the lock only by
parking, so Karibu's brief let-go breaks.

## Where Karibu fires listeners (2.7.3)

- `Element._fireDomEvent` - `_click()`, `_fireDomEvent()`.
- `Component._fireEvent`, `ComponentUtil.fireEvent` - `ConfirmDialog`, `Grid`, `Upload`, `ComboBox`,
  menus, `LoginForm`, `MessageInput`.
- `HasValue._setValue` / `_value` - the component's own `setValue(value, false, fromClient)`.
- `RouterLink._click()` - `UI.navigate()`.

`TestingLifecycleHook` has nothing around an action: `awaitBeforeLookup` / `awaitAfterLookup`,
`getAllChildren`, `getLabel`, `handlePendingJavascriptInvocations`. And the test's own calls into the
app - `UI.navigate()`, a view's method - pass no Karibu code at all.

## Options

1. **Helpers per project**, as `DemoTesting.click`: wraps what the project remembers to; Karibu's own
   helpers - a grid's, a combo box's, an upload's - and every value change slip through.
2. **A generic hook in Karibu around each simulated user action** - say `KaribuConfig`'s action
   interceptor, by default running the action as is - at the four places above, after Karibu's own
   checks. Karibu learns nothing about blocking dialogs; a project with the listeners jar sets it to
   `runUntilPark`.
3. **Karibu through the real RPC path**, a UIDL invocation handed to `ServerRpcHandler`: production's
   behaviour exactly, `mSync`'s two steps included; but a Karibu rewrite, and the direct call is its
   whole point.

Leaning: 2.

## Details for 2

- **Exceptions.** Outside a UI fiber `runUntilPark` hands them to the `ErrorHandler`, and Vaadin's
  default one only logs, so a listener failing would pass the test. Karibu throws at the test's
  line, and should keep doing so: the interceptor rethrows what failed before the first park. What
  fails after it fails in a drain, where Karibu's `runUIQueue` already fails the roundtrip, unless
  `propagateExceptionToHandler`.
- **Karibu's own refusals** - a disabled button - stay outside the interceptor, at the test's line.
- **`mSync`'s two steps** don't matter: Karibu's `_setValue` is one value, applied and announced in
  one action.
- **Answering a dialog** wakes the parked UI fiber, which resumes in the next drain
  (`D_wake_is_access_task`): the test calls `clientRoundtrip()`, as today.
- **The test's own calls into the app** stay manual: `UIFibers.runUntilPark(() -> ui.navigate(X))`.

## Open questions

- **`Q_karibu_hook`** - the hook's shape: a `Runnable` interceptor in `KaribuConfig`, or a
  `TestingLifecycleHook` method? Which helpers count as a user action - every `_fire*`, `_click`,
  `_setValue`, `_upload`, `RouterLink._click`?
- **`Q_karibu_install`** - how a project turns it on: a line in its Karibu setup, as README shows;
  or a JUnit extension - shipped where, since the listeners jar mustn't depend on Karibu?
- **`Q_karibu_exceptions`** - who rethrows what failed before the first park: the interceptor the
  project installs, or a `UIFibers` method for exactly this?
- **`Q_karibu_until`** - until Karibu has the hook: the demo's helpers only, or a published set?
