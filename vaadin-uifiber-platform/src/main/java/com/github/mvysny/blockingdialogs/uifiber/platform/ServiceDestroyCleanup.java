/*
 * Copyright 2026 Martin Vysny
 *
 * Licensed under the Apache License, Version 2.0. See the LICENSE file in the
 * project root for the full license text.
 */
package com.github.mvysny.blockingdialogs.uifiber.platform;

import com.vaadin.flow.server.ServiceInitEvent;
import com.vaadin.flow.server.VaadinService;
import com.vaadin.flow.server.VaadinServiceInitListener;

import java.time.Duration;

/**
 * Unwinds every UI fiber of a service when it's destroyed - an undeploy, a shutdown - so that no
 * parked fiber's thread outlives the app, holding its class loader. A session's destroy already ends
 * its fibers' waits, through their anchors; this is for an undeploy that keeps the sessions instead,
 * persisting them - Tomcat's default - which detaches no anchor. Found by Vaadin through
 * {@code META-INF/services}, on Spring too; the app never registers it.
 */
public final class ServiceDestroyCleanup implements VaadinServiceInitListener {
    /**
     * How long a destroy waits for the interrupted fibers' threads to end.
     */
    static final Duration TIMEOUT = Duration.ofSeconds(5);

    /**
     * Called by {@link java.util.ServiceLoader}.
     */
    public ServiceDestroyCleanup() {
    }

    @Override
    public void serviceInit(ServiceInitEvent event) {
        final VaadinService service = event.getSource();
        service.addServiceDestroyListener(e -> PlatformUIFiberRunner.stopFibersOf(service, TIMEOUT));
    }
}
