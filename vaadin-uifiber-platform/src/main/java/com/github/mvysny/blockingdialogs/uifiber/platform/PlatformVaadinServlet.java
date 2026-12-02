/*
 * Copyright 2026 Martin Vysny
 *
 * Licensed under the Apache License, Version 2.0. See the LICENSE file in the
 * project root for the full license text.
 */
package com.github.mvysny.blockingdialogs.uifiber.platform;

import com.vaadin.flow.function.DeploymentConfiguration;
import com.vaadin.flow.server.ServiceException;
import com.vaadin.flow.server.VaadinServlet;
import com.vaadin.flow.server.VaadinServletService;

/**
 * A {@link VaadinServlet} with the session lock the platform runner needs, {@link VirtualThreadAwareLock}.
 * It carries no {@code @WebServlet}, so it never registers itself; the app subclasses it:
 * <pre>{@code
 * @WebServlet(urlPatterns = "/*", asyncSupported = true)
 * public class AppServlet extends PlatformVaadinServlet {
 * }
 * }</pre>
 * An app with a service class of its own - Spring's {@code SpringVaadinServletService} - routes its
 * {@code getSessionLock()} through {@link VirtualThreadAwareLock#wrap} instead.
 */
public class PlatformVaadinServlet extends VaadinServlet {
    @Override
    protected VaadinServletService createServletService(DeploymentConfiguration deploymentConfiguration)
            throws ServiceException {
        final PlatformVaadinServletService service = new PlatformVaadinServletService(this, deploymentConfiguration);
        service.init();
        return service;
    }
}
