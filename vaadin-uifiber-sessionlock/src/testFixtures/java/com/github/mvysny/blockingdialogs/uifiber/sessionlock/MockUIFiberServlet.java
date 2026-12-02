/*
 * Copyright 2026 Martin Vysny
 *
 * Licensed under the Apache License, Version 2.0. See the LICENSE file in the
 * project root for the full license text.
 */
package com.github.mvysny.blockingdialogs.uifiber.sessionlock;

import com.github.mvysny.kaributesting.v10.Routes;
import com.github.mvysny.kaributesting.v10.mock.MockService;
import com.github.mvysny.kaributesting.v10.mock.MockVaadinServlet;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.function.DeploymentConfiguration;
import com.vaadin.flow.server.ServiceException;
import com.vaadin.flow.server.VaadinServlet;
import com.vaadin.flow.server.VaadinServletService;
import com.vaadin.flow.server.WrappedSession;
import kotlin.jvm.functions.Function0;

import java.util.concurrent.locks.Lock;

/**
 * Karibu's counterpart of {@link UIFiberVaadinServlet}, which every UI fiber runner needs:
 * <pre>{@code
 * MockVaadin.setup(MockedUI::new, new MockUIFiberServlet(routes));
 * }</pre>
 */
public class MockUIFiberServlet extends MockVaadinServlet {
    public MockUIFiberServlet(Routes routes) {
        super(routes);
    }

    @Override
    protected VaadinServletService createServletService(DeploymentConfiguration deploymentConfiguration) {
        final VaadinServletService service = new Service(this, deploymentConfiguration, getUiFactory());
        try {
            service.init();
        } catch (ServiceException e) {
            throw new RuntimeException(e);
        }
        getRoutes().register(service.getContext());
        return service;
    }

    private static class Service extends MockService {
        Service(VaadinServlet servlet, DeploymentConfiguration deploymentConfiguration,
                Function0<? extends UI> uiFactory) {
            super(servlet, deploymentConfiguration, uiFactory);
        }

        @Override
        protected Lock getSessionLock(WrappedSession wrappedSession) {
            return UIFiberSessionLock.wrap(this, wrappedSession, super.getSessionLock(wrappedSession));
        }
    }
}
