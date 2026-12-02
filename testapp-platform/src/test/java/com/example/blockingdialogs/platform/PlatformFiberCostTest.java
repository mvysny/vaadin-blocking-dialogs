/*
 * Copyright 2026 Martin Vysny
 *
 * Licensed under the Apache License, Version 2.0. See the LICENSE file in the
 * project root for the full license text.
 */
package com.example.blockingdialogs.platform;

import com.example.blockingdialogs.FiberCostTest;
import com.github.mvysny.blockingdialogs.uifiber.sessionlock.MockUIFiberServlet;
import com.github.mvysny.kaributesting.v10.Routes;
import com.github.mvysny.kaributesting.v10.mock.MockVaadinServlet;

/**
 * What a UI fiber costs on the platform runner.
 */
public class PlatformFiberCostTest extends FiberCostTest {
    @Override
    protected MockVaadinServlet createServlet(Routes routes) {
        return new MockUIFiberServlet(routes);
    }
}
