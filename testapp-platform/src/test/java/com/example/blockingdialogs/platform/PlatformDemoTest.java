/*
 * Copyright 2026 Martin Vysny
 *
 * Licensed under the Apache License, Version 2.0. See the LICENSE file in the
 * project root for the full license text.
 */
package com.example.blockingdialogs.platform;

import com.example.blockingdialogs.DemoTest;
import com.github.mvysny.blockingdialogs.uifiber.platform.MockVirtualThreadAwareServlet;
import com.github.mvysny.kaributesting.v10.Routes;
import com.github.mvysny.kaributesting.v10.mock.MockVaadinServlet;

/**
 * The demo's tests, on the platform runner.
 */
public class PlatformDemoTest extends DemoTest {
    @Override
    protected MockVaadinServlet createServlet(Routes routes) {
        return new MockVirtualThreadAwareServlet(routes);
    }
}
