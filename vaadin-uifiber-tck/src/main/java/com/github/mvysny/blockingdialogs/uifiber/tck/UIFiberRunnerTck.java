/*
 * Copyright 2026 Martin Vysny
 *
 * Licensed under the Apache License, Version 2.0. See the LICENSE file in the
 * project root for the full license text.
 */
package com.github.mvysny.blockingdialogs.uifiber.tck;

import com.github.mvysny.blockingdialogs.uifiber.spi.UIFiberRunnerSpi;
import com.github.mvysny.kaributesting.v10.MockVaadin;
import com.github.mvysny.kaributesting.v10.Routes;
import com.github.mvysny.kaributesting.v10.mock.MockVaadinServlet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.ServiceLoader;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Every test a UI fiber runner must pass - the SPI's contract and the API's promises - run on the
 * runner of the module that extends it, once per runner from one source:
 * <pre>{@code
 * public class LoomTckTest extends UIFiberRunnerTck {
 *     @Override
 *     protected MockVaadinServlet createServlet(Routes routes) {
 *         return new MockVirtualThreadAwareServlet(routes);
 *     }
 *
 *     @Override
 *     protected Class<? extends UIFiberRunnerSpi> runnerClass() {
 *         return LoomUIFiberRunner.class;
 *     }
 * }
 * }</pre>
 * Each group of tests is an abstract class of its own, run here as a {@code @Nested} inner class;
 * this class's {@code @BeforeEach} sets Karibu up for them. A runner tests what only it does in
 * test classes of its own, beside its subclass.
 * <p>
 * The tests rest on the SPI's promise that a woken UI fiber runs in the session's next drain of
 * access tasks: after {@code MockVaadin.clientRoundtrip()} on the test thread, every UI fiber it
 * woke is parked again or done.
 */
public abstract class UIFiberRunnerTck {
    private static Routes routes;

    /**
     * @return the Karibu servlet the runner needs.
     */
    protected abstract MockVaadinServlet createServlet(Routes routes);

    /**
     * @return the runner the module registers in {@code META-INF/services}, the only one on the
     * classpath.
     */
    protected abstract Class<? extends UIFiberRunnerSpi> runnerClass();

    /**
     * @return whether a UI fiber may park inside {@code synchronized} on this JVM; {@code false} skips
     * the tests that do - they would hang the test JVM rather than fail.
     */
    protected boolean canParkInsideMonitors() {
        return true;
    }

    @BeforeAll
    public static void discoverRoutes() {
        routes = new Routes().autoDiscoverViews(UIFiberRunnerTck.class.getPackageName());
    }

    @BeforeEach
    public void setupVaadin() {
        final MockVaadinServlet servlet = createServlet(routes);
        // the servlet's factory, not MockedUI::new: the UI keeps it, and a dialog is serialized with its UI
        MockVaadin.setup(servlet.getUiFactory(), servlet);
    }

    @AfterEach
    public void tearDownVaadin() {
        MockVaadin.tearDown();
    }

    @Test
    public void isTheRunnerOnTheClasspath() {
        assertEquals(List.of(runnerClass()), ServiceLoader.load(UIFiberRunnerSpi.class).stream()
                .map(ServiceLoader.Provider::type).toList());
    }

    @Nested
    public class Contract extends ContractTests {
        @Override
        protected boolean canParkInsideMonitors() {
            return UIFiberRunnerTck.this.canParkInsideMonitors();
        }
    }

    @Nested
    public class KeepsTheLock extends KeepsTheLockTests {
    }

    @Nested
    public class Resuming extends ResumingTests {
    }

    @Nested
    public class VirtualDrainer extends VirtualDrainerTests {
    }

    @Nested
    public class Fibers extends UIFibersTests {
    }

    @Nested
    public class Dialogs extends BlockingDialogsTests {
    }

    @Nested
    public class CurrentRequest extends CurrentRequestTests {
    }

    @Nested
    public class Carrier extends ThreadLocalCarrierTests {
    }

    @Nested
    public class Listeners extends BlockingListenersTests {
    }
}
