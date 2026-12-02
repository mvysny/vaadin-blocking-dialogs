/*
 * Copyright 2026 Martin Vysny
 *
 * Licensed under the Apache License, Version 2.0. See the LICENSE file in the
 * project root for the full license text.
 */
package com.example.blockingdialogs;

import com.github.mvysny.vaadinboot.VaadinBoot;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.AriaRole;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.vaadin.addons.dramafinder.AbstractBasePlaywrightIT;
import org.vaadin.addons.dramafinder.ClientSideErrors;
import org.vaadin.addons.dramafinder.RouteNavigation;
import org.vaadin.addons.dramafinder.element.ButtonElement;
import org.vaadin.addons.dramafinder.element.CheckboxElement;
import org.vaadin.addons.dramafinder.element.ConfirmDialogElement;
import org.vaadin.addons.dramafinder.element.DialogElement;
import org.vaadin.addons.dramafinder.element.NotificationElement;
import org.vaadin.addons.dramafinder.element.ProgressBarElement;
import org.vaadin.addons.dramafinder.element.SideNavigationItemElement;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.Objects;
import java.util.regex.Pattern;

import static com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.vaadin.addons.dramafinder.element.query.ElementQueries.find;

/**
 * The demo in Chromium, served by the app of the runner that extends it: what Karibu can't see - the
 * dialog reaching the browser while the code waits, push, the answering click getting through, a
 * reload or a closed tab ending the UI. Each app runs it once, as it runs {@link DemoTest}:
 * <pre>{@code
 * class LoomBrowserTest extends BrowserDemoTest {
 *     @Override
 *     protected VaadinBoot newApp() {
 *         return Main.newApp();
 *     }
 * }
 * }</pre>
 * Tagged {@code browser}, which {@code test} leaves out and {@code browserTest} runs. Every test runs
 * in a session of its own, opening on {@link SaveChangesView}, and fails on a client-side error. A
 * failing test leaves a screenshot and the page's components in {@code build/agent-report/}.
 */
@Tag("browser")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class BrowserDemoTest extends AbstractBasePlaywrightIT {
    @Nullable
    private VaadinBoot app;
    @Nullable
    private ClientSideErrors clientErrors;

    /**
     * @return the app as its {@code main()} configures it, not yet started; this class starts it on
     * a free port, once for all its tests.
     */
    protected abstract VaadinBoot newApp();

    @BeforeAll
    public void startApp() throws Exception {
        app = newApp().localhostOnly().withPort(freePort());
        app.start();
    }

    @AfterAll
    public void stopApp() {
        if (app != null) {
            app.stop("Browser tests done");
        }
    }

    @Override
    public String getUrl() {
        return Objects.requireNonNull(app).getServerURL() + "/";
    }

    @Override
    public String getView() {
        return RouteNavigation.pathOf(SaveChangesView.class);
    }

    @BeforeEach
    public void trackClientErrors() {
        clientErrors = ClientSideErrors.track(page);
    }

    @AfterEach
    public void noClientErrors() {
        Objects.requireNonNull(clientErrors).assertNone();
    }

    @Test
    public void eachAnswerResumesTheBlockedCode() {
        // a UI fiber parked on the request thread renders the dialog but never gets the answer:
        // the browser holds the click back until the request responds
        click(page, "Close");
        confirmDialog(page, "Save changes before closing?").confirm();
        final DialogElement prompt = new DialogElement(page);
        prompt.find(ButtonElement.class).withText("OK").single().click();  // notes.txt, which exists
        confirmDialog(page, "notes.txt exists. Overwrite?").confirm();
        NotificationElement.getByText(page, "Saved notes.txt and closed").assertOpen();
    }

    @Test
    public void virtualThreadsServeTheRequests() {
        // Vaadin Boot's default on JDK 21+: so every UI fiber here is lent by a virtual request thread
        click(page, "Close");
        confirmDialog(page, "Save changes before closing?").cancel();
        assertTrue(RequestThreads.onVirtual() > 0, "no UIDL request reached a virtual thread");
        assertEquals(0, RequestThreads.onPlatform(), "a UIDL request reached a platform thread");
    }

    @Test
    public void theClockTicksWhileADialogIsOpen() {
        // a UI fiber parked holding the session lock freezes it: the ticks queue behind the lock
        click(page, "Close");
        final ConfirmDialogElement dialog = confirmDialog(page, "Save changes before closing?");
        final Locator clock = page.getByTestId("push-clock");
        assertThat(clock).not().hasText(Objects.requireNonNull(clock.textContent()));
        dialog.cancel();
    }

    @Test
    public void aSecondTabWorksWhileADialogIsOpen() {
        click(page, "Close");
        final ConfirmDialogElement dialog = confirmDialog(page, "Save changes before closing?");
        try (BrowserContext context = getBrowser().newContext()) {
            final Page secondTab = secondTab(context, SaveChangesView.class);
            click(secondTab, "Close");
            confirmDialog(secondTab, "Save changes before closing?").reject();
            NotificationElement.getByText(secondTab, "Closed without saving").assertOpen();
        }
        dialog.reject();
        NotificationElement.getByText(page, "Closed without saving").assertOpen();
    }

    @Test
    public void aDialogPerFileDeletesTheAnsweredOnes() {
        navigate(DeleteFilesView.class);
        click(page, "Delete all");
        answerDelete("draft.txt", "Yes");
        answerDelete("ideas.txt", "No");
        answerDelete("notes.txt", "Yes to all");
        NotificationElement.getByText(page, "Deleted 4 files").assertOpen();
    }

    @Test
    public void theImportPushesItsProgress() {
        navigate(ImportView.class);
        click(page, "Import");
        final DialogElement dialog = DialogElement.getByHeaderText(page, "Importing records");
        // the job's thread sets it while the UI fiber is parked; only a push brings it here
        final ProgressBarElement bar = dialog.find(ProgressBarElement.class).single();
        assertThat(bar.getLocator()).hasAttribute("aria-valuenow", Pattern.compile("0\\.\\d+"));
        NotificationElement.getByText(page, "Imported " + ImportView.RECORDS + " records").assertOpen();
        dialog.assertClosed();
    }

    @Test
    public void cancelStopsTheImport() {
        navigate(ImportView.class);
        click(page, "Import");
        DialogElement.getByHeaderText(page, "Importing records").find(ButtonElement.class).withText("Cancel")
                .single().click();
        NotificationElement.getByText(page, "Import cancelled").assertOpen();
    }

    @Test
    public void f5KeepsTheDialogOfAPreservedPage() {
        navigate(RefreshView.class);
        click(page, "Ask, then press F5");
        confirmDialog(page, "Press F5 now, then answer.");
        page.reload();
        confirmDialog(page, "Press F5 now, then answer.").confirm();
        expectFiberLog("F5: answered Yes, in the reloaded UI");
    }

    @Test
    public void yesInABeforeLeaveObserverLeaves() {
        navigate(LeaveView.class);
        SideNavigationItemElement.getByLabel(page, "Delete files").navigate();
        final ConfirmDialogElement dialog = confirmDialog(page, "Leave without saving?");
        // the client router waits for the answer, but not as loading: no indicator while it asks
        assertEquals("connected", page.evaluate("() => window.Vaadin.connectionState.state"));
        dialog.confirm();
        assertAt(DeleteFilesView.class);
        // by name: in dev mode, Vaadin's "App is running in development mode" banner has an h2 too
        assertThat(page.getByRole(AriaRole.HEADING, new Page.GetByRoleOptions().setName("Delete files")
                .setExact(true))).isVisible();
    }

    @Test
    public void noInABeforeLeaveObserverStays() {
        navigate(LeaveView.class);
        SideNavigationItemElement.getByLabel(page, "Delete files").navigate();
        confirmDialog(page, "Leave without saving?").cancel();
        assertAt(LeaveView.class);
        // the client router isn't left waiting: the next click asks again
        SideNavigationItemElement.getByLabel(page, "Delete files").navigate();
        confirmDialog(page, "Leave without saving?").confirm();
        assertAt(DeleteFilesView.class);
    }

    @Test
    public void backAsksBeforeLeavingToo() {
        SideNavigationItemElement.getByLabel(page, "Leave?").navigate();
        assertAt(LeaveView.class);
        page.goBack();
        confirmDialog(page, "Leave without saving?").confirm();
        assertAt(SaveChangesView.class);
    }

    @Test
    public void aClickDuringTheRequestFindsTheDialogOpen() {
        // the client sends on a 0 ms timeout, so the second click fires with the first one's
        // request in flight, and reaches the server once the dialog has made the button inert
        find(page, ButtonElement.class).withText("Close").single().getLocator()
                .evaluate("button => { button.click(); setTimeout(() => button.click()); }");
        confirmDialog(page, "Save changes before closing?").cancel();
        assertThat(find(page, ConfirmDialogElement.class).withAttribute("opened").getLocator()).hasCount(0);
    }

    @Test
    public void aDoubleClickRunsTheActionOnce() {
        navigate(EdgeCasesView.class);
        final ButtonElement save = find(page, ButtonElement.class).withText("Save (double-click me)").single();
        // both clicks in one request, which only disable-on-click splits (R_batched_clicks)
        save.getLocator().dblclick();
        confirmDialog(page, "Saved once: the second click was dropped.").confirm();
        expectFiberLog("Double-click: a click started a UI fiber");
        save.assertEnabled();
    }

    @Test
    public void aValueChangeListenerAsksToo() {
        // a property sync: the value applied first, its change event then run in a UI fiber
        navigate(EdgeCasesView.class);
        final CheckboxElement autoSave = CheckboxElement.getByLabel(page, "Auto-save");
        autoSave.uncheck();
        confirmDialog(page, "Turn off auto-save?").cancel();
        expectFiberLog("Auto-save: kept on");
        autoSave.assertChecked();
        autoSave.uncheck();
        confirmDialog(page, "Turn off auto-save?").confirm();
        expectFiberLog("Auto-save: kept on", "Auto-save: turned off");
        autoSave.assertNotChecked();
    }

    @Test
    public void escapeEndsTheUIFiberQuietly() {
        navigate(EdgeCasesView.class);
        click(page, "Escape without an answer");
        DialogElement.getByHeaderText(page, "Escape").closeWithEscape();
        expectFiberLog("Escape: the dialog closed unanswered, so its wait died", "Escape: finally ran");
        assertEquals(0, find(page, NotificationElement.class).count(), "no error reached the ErrorHandler");
    }

    @Test
    public void anExceptionReachesTheErrorHandler() {
        navigate(EdgeCasesView.class);
        click(page, "Throw after the dialog");
        confirmDialog(page, "Throw an exception now?").confirm();
        NotificationElement.getByText(page, "Error: Thrown by a UI fiber after its dialog").assertOpen();
    }

    @Test
    public void f5EndsTheUIFiberOfAPageNotPreserved() {
        navigate(EdgeCasesView.class);
        click(page, "F5 with a dialog open");
        confirmDialog(page, "Press F5 now: this page is not @PreserveOnRefresh, so the reload ends this UI fiber.");
        page.reload();
        expectFiberLog("F5 here: finally ran");
    }

    @Test
    public void closingTheTabRunsFinally() {
        navigate(EdgeCasesView.class);
        try (BrowserContext context = getBrowser().newContext()) {
            final Page secondTab = secondTab(context, EdgeCasesView.class);
            click(secondTab, "Close the tab with a dialog open");
            confirmDialog(secondTab, "Close this browser tab now, and watch the log in another tab of this page.");
            // as the user closes it: Flow's unload beacon goes on pagehide
            secondTab.waitForClose(() -> secondTab.close(new Page.CloseOptions().setRunBeforeUnload(true)));
        }
        expectFiberLog("Tab close: finally ran");
    }

    private static void click(Page page, String button) {
        find(page, ButtonElement.class).withText(button).single().click();
    }

    /**
     * @return the open confirm dialog, once it asks {@code message}; not the one before it, which
     * stays in the DOM while it animates out.
     */
    private static ConfirmDialogElement confirmDialog(Page page, String message) {
        final ConfirmDialogElement dialog = find(page, ConfirmDialogElement.class).withAttribute("opened").single();
        dialog.assertMessage(message);
        return dialog;
    }

    private void answerDelete(String file, String button) {
        DialogElement.getByHeaderText(page, "Delete " + file + "?").find(ButtonElement.class).withText(button)
                .single().click();
    }

    /**
     * Waits for the page's {@link FiberLogList} to show exactly {@code entries}.
     */
    private void expectFiberLog(String... entries) {
        assertThat(page.getByTestId("fiber-log").locator("li")).hasText(entries);
    }

    /**
     * @param context closed by the caller; a context of its own, since the page's own takes no
     *                second page.
     * @return a second tab of the page's session, at {@code view}.
     */
    private Page secondTab(BrowserContext context, Class<?> view) {
        context.addCookies(page.context().cookies());
        final Page tab = context.newPage();
        RouteNavigation.navigate(tab, getUrl(), view);
        return tab;
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
