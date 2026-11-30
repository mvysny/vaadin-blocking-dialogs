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
import org.vaadin.addons.dramafinder.element.ConfirmDialogElement;
import org.vaadin.addons.dramafinder.element.DialogElement;
import org.vaadin.addons.dramafinder.element.NotificationElement;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.Objects;

import static com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat;
import static org.vaadin.addons.dramafinder.element.query.ElementQueries.find;

/**
 * The demo in Chromium, served by the app of the runner that extends it: what Karibu can't see - the
 * dialog reaching the browser while the code waits, push, the answering click getting through. Each
 * app runs it once, as it runs {@link DemoTest}:
 * <pre>{@code
 * class LoomBrowserTest extends BrowserDemoTest {
 *     @Override
 *     protected VaadinBoot newApp() {
 *         return Main.newApp();
 *     }
 * }
 * }</pre>
 * Tagged {@code browser}, which {@code test} leaves out and {@code browserTest} runs. Every test
 * opens {@link SaveChangesView} in a session of its own and fails on a client-side error. A failing
 * test leaves a screenshot and the page's components in {@code build/agent-report/}.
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
        // the same session: a context of its own, since the page's own takes no second page, with
        // the page's session cookie
        try (BrowserContext context = getBrowser().newContext()) {
            context.addCookies(page.context().cookies());
            final Page secondTab = context.newPage();
            RouteNavigation.navigate(secondTab, getUrl(), SaveChangesView.class);
            click(secondTab, "Close");
            confirmDialog(secondTab, "Save changes before closing?").reject();
            NotificationElement.getByText(secondTab, "Closed without saving").assertOpen();
        }
        dialog.reject();
        NotificationElement.getByText(page, "Closed without saving").assertOpen();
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

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
