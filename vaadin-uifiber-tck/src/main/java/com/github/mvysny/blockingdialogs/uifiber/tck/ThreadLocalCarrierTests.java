/*
 * Copyright 2026 Martin Vysny
 *
 * Licensed under the Apache License, Version 2.0. See the LICENSE file in the
 * project root for the full license text.
 */
package com.github.mvysny.blockingdialogs.uifiber.tck;

import com.github.mvysny.blockingdialogs.BlockingDialogs;
import com.github.mvysny.blockingdialogs.ThreadLocalCarrier;
import com.github.mvysny.blockingdialogs.UIFibers;
import com.github.mvysny.kaributesting.v10.MockVaadin;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.confirmdialog.ConfirmDialog;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.github.mvysny.kaributesting.v10.LocatorJ._get;
import static com.github.mvysny.kaributesting.v10.pro.ConfirmDialogKt._fireConfirm;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The thread-locals a {@link ThreadLocalCarrier} carries into a UI fiber: those of the request that
 * started it or last woke it, segment by segment.
 */
public abstract class ThreadLocalCarrierTests {
    /**
     * Plays what a servlet filter sets: the test thread plays the request thread.
     */
    private static final ThreadLocal<@Nullable String> filterValue = new ThreadLocal<>();
    private final AtomicInteger opened = new AtomicInteger();
    private final AtomicInteger closed = new AtomicInteger();
    /**
     * What the UI fiber saw once it resumed; meaningful once {@link #resumed} is set.
     */
    private final AtomicReference<@Nullable String> seenAfterPark = new AtomicReference<>();
    private final AtomicBoolean resumed = new AtomicBoolean();

    @BeforeEach
    public void carryFilterValue() {
        filterValue.set("listener");
        UIFibers.setThreadLocalCarrier(() -> {
            final String captured = filterValue.get();
            return () -> {
                opened.incrementAndGet();
                final String replaced = filterValue.get();
                filterValue.set(captured);
                return () -> {
                    closed.incrementAndGet();
                    filterValue.set(replaced);
                };
            };
        });
    }

    @AfterEach
    public void resetCarrier() {
        UIFibers.setThreadLocalCarrier(null);
        filterValue.remove();
    }

    @Test
    public void runLaterSeesTheListenersValue() {
        final AtomicReference<@Nullable String> seen = new AtomicReference<>();
        UIFibers.runLater(() -> seen.set(filterValue.get()));
        MockVaadin.clientRoundtrip();
        assertEquals("listener", seen.get());
    }

    @Test
    public void aClickThatAnswersADialogCarriesTheClicksValue() {
        UIFibers.runLater(() -> {
            BlockingDialogs.showAndAwait(confirmDialog());
            recordResume();
        });
        MockVaadin.clientRoundtrip();
        filterValue.set("click");
        _fireConfirm(_get(ConfirmDialog.class));
        MockVaadin.clientRoundtrip();
        assertTrue(resumed.get());
        assertEquals("click", seenAfterPark.get());
    }

    /**
     * Neither the worker's value nor that of the thread draining its wake: an access task may run on a
     * thread serving another session's request.
     */
    @Test
    public void aBackgroundThreadThatWakesItCarriesNothing() throws InterruptedException {
        final CompletableFuture<String> job = new CompletableFuture<>();
        UIFibers.runLater(() -> {
            UIFibers.parkAndAwait(UI.getCurrent(), job);
            recordResume();
        });
        MockVaadin.clientRoundtrip();
        final Thread worker = new Thread(() -> {
            filterValue.set("worker");
            job.complete("done");
        });
        worker.start();
        worker.join();
        MockVaadin.clientRoundtrip();
        assertTrue(resumed.get());
        assertNull(seenAfterPark.get());
    }

    @Test
    public void closesWhatItMadeCurrentBeforeAParkAndAtTheEnd() {
        UIFibers.runLater(() -> BlockingDialogs.showAndAwait(confirmDialog()));
        MockVaadin.clientRoundtrip();
        assertEquals(1, opened.get());
        assertEquals(1, closed.get());
        _fireConfirm(_get(ConfirmDialog.class));
        MockVaadin.clientRoundtrip();
        assertEquals(2, opened.get());
        assertEquals(2, closed.get());
    }

    @Test
    public void aFailingCarrierLeavesTheUIFiberRunning() {
        UIFibers.setThreadLocalCarrier(() -> {
            throw new IllegalStateException("expected: the carrier fails");
        });
        UIFibers.runLater(() -> {
            BlockingDialogs.showAndAwait(confirmDialog());
            recordResume();
        });
        MockVaadin.clientRoundtrip();
        _fireConfirm(_get(ConfirmDialog.class));
        MockVaadin.clientRoundtrip();
        assertTrue(resumed.get());
        assertNull(seenAfterPark.get());
    }

    private void recordResume() {
        seenAfterPark.set(filterValue.get());
        resumed.set(true);
    }

    private static ConfirmDialog confirmDialog() {
        final ConfirmDialog dialog = new ConfirmDialog();
        dialog.setText("Sure?");
        return dialog;
    }
}
