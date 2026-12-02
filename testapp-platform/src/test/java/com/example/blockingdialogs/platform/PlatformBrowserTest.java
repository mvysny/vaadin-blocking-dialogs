/*
 * Copyright 2026 Martin Vysny
 *
 * Licensed under the Apache License, Version 2.0. See the LICENSE file in the
 * project root for the full license text.
 */
package com.example.blockingdialogs.platform;

import com.example.blockingdialogs.BrowserDemoTest;
import com.github.mvysny.vaadinboot.VaadinBoot;

/**
 * The demo in a real browser, on the platform runner.
 */
public class PlatformBrowserTest extends BrowserDemoTest {
    @Override
    protected VaadinBoot newApp() {
        return Main.newApp();
    }
}
