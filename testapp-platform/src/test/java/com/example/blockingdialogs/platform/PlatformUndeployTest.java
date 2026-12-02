/*
 * Copyright 2026 Martin Vysny
 *
 * Licensed under the Apache License, Version 2.0. See the LICENSE file in the
 * project root for the full license text.
 */
package com.example.blockingdialogs.platform;

import com.example.blockingdialogs.SaveChangesView;
import com.github.mvysny.vaadinboot.VaadinBoot;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.vaadin.addons.dramafinder.AbstractBasePlaywrightIT;
import org.vaadin.addons.dramafinder.RouteNavigation;
import org.vaadin.addons.dramafinder.element.ButtonElement;
import org.vaadin.addons.dramafinder.element.ConfirmDialogElement;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.List;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.vaadin.addons.dramafinder.element.query.ElementQueries.find;

/**
 * Stopping the server unwinds a UI fiber parked on an open dialog, in a real servlet container:
 * Jetty, through Vaadin Boot, destroys the servlet and its service, and {@code ServiceDestroyCleanup}
 * interrupts the fiber - which nothing else would, as Jetty drops its in-memory sessions on stop
 * rather than destroying them.
 */
@Tag("browser")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class PlatformUndeployTest extends AbstractBasePlaywrightIT {
    private VaadinBoot app;
    private boolean running;

    @BeforeAll
    public void startApp() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            app = Main.newApp().localhostOnly().withPort(socket.getLocalPort());
        }
        app.start();
        running = true;
    }

    @AfterAll
    public void stopApp() {
        if (running) {
            app.stop("Undeploy test done");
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

    @Test
    public void stoppingTheServerEndsAParkedUIFiber() throws InterruptedException {
        find(page, ButtonElement.class).withText("Close").single().click();
        find(page, ConfirmDialogElement.class).withAttribute("opened").single()
                .assertMessage("Save changes before closing?");
        assertEquals(1, fiberThreads().size(), "the UI fiber parked on the dialog");

        app.stop("Undeploy");
        running = false;
        for (Thread fiber : fiberThreads()) {
            fiber.join(10_000);
            assertFalse(fiber.isAlive(), fiber + " outlived the server");
        }
    }

    private static List<Thread> fiberThreads() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.getName().startsWith("blocking-dialogs-ui-fiber-") && t.isAlive())
                .toList();
    }
}
