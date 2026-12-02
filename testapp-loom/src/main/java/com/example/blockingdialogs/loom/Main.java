/*
 * Copyright 2026 Martin Vysny
 *
 * Licensed under the Apache License, Version 2.0. See the LICENSE file in the
 * project root for the full license text.
 */
package com.example.blockingdialogs.loom;

import com.github.mvysny.vaadinboot.VaadinBoot;

/**
 * Run {@link #main(String[])} to launch the demo in embedded Jetty.
 */
public final class Main {
    public static void main(String[] args) throws Exception {
        newApp().run();
    }

    /**
     * @return the demo, not yet started; the browser tests start it too.
     */
    public static VaadinBoot newApp() {
        // virtual request threads, Vaadin Boot's default: one waits while a platform thread carries the
        // UI fiber's segment
        return new VaadinBoot();
    }
}
