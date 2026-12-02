/*
 * Copyright 2026 Martin Vysny
 *
 * Licensed under the Apache License, Version 2.0. See the LICENSE file in the
 * project root for the full license text.
 */
package com.github.mvysny.blockingdialogs.uifiber.sessionlock;

import com.vaadin.flow.function.DeploymentConfiguration;
import com.vaadin.flow.server.VaadinServlet;
import com.vaadin.flow.server.VaadinServletService;
import com.vaadin.flow.server.WrappedSession;

import java.util.concurrent.locks.Lock;

/**
 * The service of {@link UIFiberVaadinServlet}: its session lock is a {@link UIFiberSessionLock}.
 * Subclass it to customize the service further, and return the subclass from the servlet's
 * {@code createServletService()}.
 */
public class UIFiberVaadinServletService extends VaadinServletService {
    public UIFiberVaadinServletService(VaadinServlet servlet, DeploymentConfiguration deploymentConfiguration) {
        super(servlet, deploymentConfiguration);
    }

    @Override
    protected Lock getSessionLock(WrappedSession wrappedSession) {
        return UIFiberSessionLock.wrap(this, wrappedSession, super.getSessionLock(wrappedSession));
    }
}
