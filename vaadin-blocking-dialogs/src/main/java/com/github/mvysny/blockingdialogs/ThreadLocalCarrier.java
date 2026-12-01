/*
 * Copyright 2026 Martin Vysny
 *
 * Licensed under the Apache License, Version 2.0. See the LICENSE file in the
 * project root for the full license text.
 */
package com.github.mvysny.blockingdialogs;

/**
 * Carries what servlet filters put in thread-locals - Spring's {@code RequestContextHolder}, the
 * logging MDC, a tracing span - from the request thread to the UI fiber's own. Micrometer's
 * context-propagation and OpenTelemetry fit as they are:
 * <pre>{@code
 * ContextSnapshotFactory snapshots = ContextSnapshotFactory.builder().build();
 * UIFibers.setThreadLocalCarrier(() -> {
 *     ContextSnapshot snapshot = snapshots.captureAll();   // on the request thread
 *     return snapshot::setThreadLocals;                    // on the UI fiber's
 * });
 *
 * UIFibers.setThreadLocalCarrier(() -> {                   // OpenTelemetry without Micrometer
 *     Context context = Context.current();
 *     return context::makeCurrent;
 * });
 * }</pre>
 * {@link #capture()} runs where {@code VaadinRequest.getCurrent()} is captured, and only if there is
 * a request: on the thread that starts or wakes the UI fiber. The segment that follows - up to the
 * next park, or the end - runs inside that request, so the captured values are still live. A UI
 * fiber that a background thread starts or wakes gets nothing, as it gets no request. A carried value
 * is the waker's, segment by segment: one the UI fiber sets itself doesn't survive a park.
 * <p>
 * A failing {@link #capture()}, {@link Snapshot#makeCurrent()} or close is logged, and the UI fiber
 * runs on without the carried thread-locals.
 */
@FunctionalInterface
public interface ThreadLocalCarrier {
    /**
     * Captures what to carry over, on the thread that starts or wakes a UI fiber, in its request.
     */
    Snapshot capture();

    /**
     * What one {@link #capture()} took, made current for one segment of a UI fiber.
     */
    @FunctionalInterface
    interface Snapshot {
        /**
         * Sets the captured thread-locals on the calling thread, the UI fiber's.
         *
         * @return closed before the UI fiber's next park, and when it ends, to put back what it
         * replaced.
         */
        AutoCloseable makeCurrent();
    }
}
