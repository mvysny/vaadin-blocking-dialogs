/*
 * Copyright 2026 Martin Vysny
 *
 * Licensed under the Apache License, Version 2.0. See the LICENSE file in the
 * project root for the full license text.
 */
package com.github.mvysny.blockingdialogs.uifiber.sessionlock;

import com.vaadin.flow.function.DeploymentConfiguration;
import com.vaadin.flow.server.ServiceException;
import com.vaadin.flow.server.VaadinServlet;
import com.vaadin.flow.server.VaadinServletService;

/**
 * A {@link VaadinServlet} with the session lock every UI fiber runner needs, {@link UIFiberSessionLock}.
 * It carries no {@code @WebServlet}, so it never registers itself; the app subclasses it:
 * <pre>{@code
 * @WebServlet(urlPatterns = "/*", asyncSupported = true)
 * public class AppServlet extends UIFiberVaadinServlet {
 * }
 * }</pre>
 * An app with a service class of its own - Spring's {@code SpringVaadinServletService} - routes its
 * {@code getSessionLock()} through {@link UIFiberSessionLock#wrap} instead.
 */
public class UIFiberVaadinServlet extends VaadinServlet {
    @Override
    protected VaadinServletService createServletService(DeploymentConfiguration deploymentConfiguration)
            throws ServiceException {
        final UIFiberVaadinServletService service = new UIFiberVaadinServletService(this, deploymentConfiguration);
        service.init();
        return service;
    }
}
