/*
 * Copyright 2026 Martin Vysny
 *
 * Licensed under the Apache License, Version 2.0. See the LICENSE file in the
 * project root for the full license text.
 */
package com.github.mvysny.blockingdialogs.uifiber.loom;

import com.github.mvysny.blockingdialogs.uifiber.sessionlock.MockUIFiberServlet;
import com.github.mvysny.kaributesting.v10.MockVaadin;
import com.github.mvysny.kaributesting.v10.Routes;
import com.github.mvysny.kaributesting.v10.mock.MockedUI;
import com.vaadin.flow.server.VaadinSession;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Karibu on the loom runner, for the loom-only tests; the session-lock choreography they play
 * against it is the TCK's {@code SessionLockTesting}.
 */
final class LoomTests {
    private LoomTests() {
    }

    static final Routes ROUTES = new Routes().autoDiscoverViews("com.github.mvysny.blockingdialogs.uifiber.loom");

    /**
     * Sets up Karibu with the session lock the loom runner needs.
     *
     * @return what the session's error handler gets from now on
     */
    static List<Throwable> setupVaadin() {
        MockVaadin.setup(MockedUI::new, new MockUIFiberServlet(ROUTES));
        final List<Throwable> reportedErrors = new CopyOnWriteArrayList<>();
        VaadinSession.getCurrent().setErrorHandler(event -> reportedErrors.add(event.getThrowable()));
        return reportedErrors;
    }
}
