/*
 * Copyright 2026 Martin Vysny
 *
 * Licensed under the Apache License, Version 2.0. See the LICENSE file in the
 * project root for the full license text.
 */
package com.github.mvysny.blockingdialogs;

import com.vaadin.flow.internal.CurrentInstance;
import com.vaadin.flow.server.VaadinRequest;
import com.vaadin.flow.server.VaadinResponse;
import org.jspecify.annotations.Nullable;

/**
 * The request and response current on one thread, carried over to a UI fiber's: those of whoever
 * started it or last woke it, see {@link UIFibers}.
 * <p>
 * Holds both strongly, where {@link CurrentInstance} holds them weakly: keep one only until it is
 * bound, or a parked UI fiber keeps a request the container has recycled.
 */
record CurrentRequest(@Nullable VaadinRequest request, @Nullable VaadinResponse response) {
    static final CurrentRequest NONE = new CurrentRequest(null, null);

    static CurrentRequest capture() {
        return new CurrentRequest(VaadinRequest.getCurrent(), VaadinResponse.getCurrent());
    }

    /**
     * Makes both current on the calling thread, clearing a {@code null} one.
     */
    void bind() {
        CurrentInstance.set(VaadinRequest.class, request);
        CurrentInstance.set(VaadinResponse.class, response);
    }
}
