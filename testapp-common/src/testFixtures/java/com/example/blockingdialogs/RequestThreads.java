/*
 * Copyright 2026 Martin Vysny
 *
 * Licensed under the Apache License, Version 2.0. See the LICENSE file in the
 * project root for the full license text.
 */
package com.example.blockingdialogs;

import com.vaadin.flow.server.ServiceInitEvent;
import com.vaadin.flow.server.VaadinRequest;
import com.vaadin.flow.server.VaadinRequestInterceptor;
import com.vaadin.flow.server.VaadinResponse;
import com.vaadin.flow.server.VaadinServiceInitListener;
import com.vaadin.flow.server.VaadinSession;
import com.vaadin.flow.shared.ApplicationConstants;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Counts the UIDL requests - a click, a value change - served by virtual threads and by platform
 * ones, so that {@link BrowserDemoTest} can check its app lends every UI fiber from a virtual request
 * thread. Registered in {@code META-INF/services}, so every demo test's service has it; only a
 * browser sends requests.
 * <p>
 * Thread-safe.
 */
public final class RequestThreads implements VaadinServiceInitListener {
    private static final AtomicInteger onVirtual = new AtomicInteger();
    private static final AtomicInteger onPlatform = new AtomicInteger();

    /**
     * Called by {@link java.util.ServiceLoader}.
     */
    public RequestThreads() {
    }

    @Override
    public void serviceInit(ServiceInitEvent event) {
        event.addVaadinRequestInterceptor(new VaadinRequestInterceptor() {
            @Override
            public void requestStart(VaadinRequest request, VaadinResponse response) {
                if (ApplicationConstants.REQUEST_TYPE_UIDL.equals(
                        request.getParameter(ApplicationConstants.REQUEST_TYPE_PARAMETER))) {
                    (Thread.currentThread().isVirtual() ? onVirtual : onPlatform).incrementAndGet();
                }
            }

            @Override
            public void handleException(VaadinRequest request, VaadinResponse response,
                                        VaadinSession vaadinSession, Exception t) {
            }

            @Override
            public void requestEnd(VaadinRequest request, VaadinResponse response, VaadinSession session) {
            }
        });
    }

    /**
     * @return how many UIDL requests virtual threads served so far, in this JVM.
     */
    public static int onVirtual() {
        return onVirtual.get();
    }

    /**
     * @return how many UIDL requests platform threads served so far, in this JVM.
     */
    public static int onPlatform() {
        return onPlatform.get();
    }
}
