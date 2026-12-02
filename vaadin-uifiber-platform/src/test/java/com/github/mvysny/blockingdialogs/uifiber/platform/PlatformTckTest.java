/*
 * Copyright 2026 Martin Vysny
 *
 * Licensed under the Apache License, Version 2.0. See the LICENSE file in the
 * project root for the full license text.
 */
package com.github.mvysny.blockingdialogs.uifiber.platform;

import com.github.mvysny.blockingdialogs.uifiber.sessionlock.MockUIFiberServlet;
import com.github.mvysny.blockingdialogs.uifiber.spi.UIFiberRunnerSpi;
import com.github.mvysny.blockingdialogs.uifiber.tck.UIFiberRunnerTck;
import com.github.mvysny.kaributesting.v10.Routes;
import com.github.mvysny.kaributesting.v10.mock.MockVaadinServlet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The TCK on the platform runner, checking after each test that none of its UI fibers' threads
 * outlived it: loom forgives a parked UI fiber nobody wakes - it is garbage - where here it is a
 * leaked thread.
 */
public class PlatformTckTest extends UIFiberRunnerTck {
    private Set<Thread> fibersBefore;

    @BeforeEach
    public void recordFiberThreads() {
        fibersBefore = fiberThreads();
    }

    @AfterEach
    @Override
    public void tearDownVaadin() {
        super.tearDownVaadin();
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        Set<Thread> leaked;
        do {
            leaked = fiberThreads();
            leaked.removeAll(fibersBefore);
        } while (!leaked.isEmpty() && System.nanoTime() < deadline && pause());
        assertEquals(Set.of(), leaked, "UI fiber threads that outlived the test");
    }

    private static Set<Thread> fiberThreads() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.getName().startsWith("blocking-dialogs-ui-fiber-") && t.isAlive())
                .collect(Collectors.toCollection(HashSet::new));
    }

    private static boolean pause() {
        try {
            Thread.sleep(10);
            return true;
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    @Override
    protected MockVaadinServlet createServlet(Routes routes) {
        return new MockUIFiberServlet(routes);
    }

    @Override
    protected Class<? extends UIFiberRunnerSpi> runnerClass() {
        return PlatformUIFiberRunner.class;
    }
}
