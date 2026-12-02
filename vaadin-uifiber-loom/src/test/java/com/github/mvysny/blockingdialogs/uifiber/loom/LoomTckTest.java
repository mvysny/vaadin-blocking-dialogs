/*
 * Copyright 2026 Martin Vysny
 *
 * Licensed under the Apache License, Version 2.0. See the LICENSE file in the
 * project root for the full license text.
 */
package com.github.mvysny.blockingdialogs.uifiber.loom;

import com.github.mvysny.blockingdialogs.uifiber.sessionlock.MockUIFiberServlet;
import com.github.mvysny.blockingdialogs.uifiber.spi.UIFiberRunnerSpi;
import com.github.mvysny.blockingdialogs.uifiber.tck.UIFiberRunnerTck;
import com.github.mvysny.kaributesting.v10.Routes;
import com.github.mvysny.kaributesting.v10.mock.MockVaadinServlet;

/**
 * The TCK on the loom runner.
 */
public class LoomTckTest extends UIFiberRunnerTck {
    @Override
    protected MockVaadinServlet createServlet(Routes routes) {
        return new MockUIFiberServlet(routes);
    }

    @Override
    protected Class<? extends UIFiberRunnerSpi> runnerClass() {
        return LoomUIFiberRunner.class;
    }

    /**
     * Not on JDK 21-23: there the park pins its carrier - the test thread, holding the session lock -
     * and the test JVM hangs. See {@code R_vt_pinning}.
     */
    @Override
    protected boolean canParkInsideMonitors() {
        return Runtime.version().feature() >= 24;
    }
}
