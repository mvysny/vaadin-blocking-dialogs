/*
 * Copyright 2026 Martin Vysny
 *
 * Licensed under the Apache License, Version 2.0. See the LICENSE file in the
 * project root for the full license text.
 */
package com.github.mvysny.blockingdialogs.uifiber.tck;

import com.github.mvysny.blockingdialogs.BlockingDialogs;
import com.github.mvysny.blockingdialogs.ConfirmDialogOutcome;
import com.github.mvysny.blockingdialogs.UIFibers;
import com.github.mvysny.kaributesting.v10.MockVaadin;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.confirmdialog.ConfirmDialog;
import com.vaadin.flow.internal.CurrentInstance;
import com.vaadin.flow.server.VaadinRequest;
import com.vaadin.flow.server.VaadinResponse;
import com.vaadin.flow.server.VaadinService;
import com.vaadin.flow.server.VaadinServletRequest;
import com.vaadin.flow.server.VaadinServletResponse;
import com.vaadin.flow.server.VaadinServletService;
import com.vaadin.flow.server.auth.NavigationAccessControl;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static com.github.mvysny.kaributesting.v10.LocatorJ._assertNone;
import static com.github.mvysny.kaributesting.v10.LocatorJ._assertOne;
import static com.github.mvysny.kaributesting.v10.LocatorJ._get;
import static com.github.mvysny.kaributesting.v10.pro.ConfirmDialogKt._fireConfirm;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The request and response a UI fiber sees: those of whoever started it or last woke it.
 */
public abstract class CurrentRequestTests {
    /**
     * What the UI fiber saw once it resumed; meaningful once {@link #resumed} is set.
     */
    private final AtomicReference<@Nullable Request> seenAfterPark = new AtomicReference<>();
    private final AtomicBoolean resumed = new AtomicBoolean();

    @Test
    public void runLaterSeesTheListenersRequest() {
        final Request listener = Request.current();
        final AtomicReference<@Nullable Request> seen = new AtomicReference<>();
        UIFibers.runLater(() -> seen.set(Request.current()));
        MockVaadin.clientRoundtrip();
        assertNotNull(listener.request());
        assertEquals(listener, seen.get());
    }

    @Test
    public void runUntilParkSeesTheListenersRequest() {
        final Request listener = Request.current();
        final AtomicReference<@Nullable Request> seen = new AtomicReference<>();
        UIFibers.runUntilPark(() -> seen.set(Request.current()));
        assertEquals(listener, seen.get());
    }

    @Test
    public void aClickThatAnswersADialogRebindsToTheClicksRequest() {
        UIFibers.runLater(() -> {
            BlockingDialogs.showAndAwait(confirmDialog());
            recordResume();
        });
        MockVaadin.clientRoundtrip();
        final Request click = playAnotherRequest();
        _fireConfirm(_get(ConfirmDialog.class));
        MockVaadin.clientRoundtrip();
        assertTrue(resumed.get());
        assertEquals(click, seenAfterPark.get());
    }

    @Test
    public void aBackgroundThreadThatWakesItRebindsToNone() throws InterruptedException {
        final CompletableFuture<String> job = new CompletableFuture<>();
        UIFibers.runLater(() -> {
            UIFibers.parkAndAwait(UI.getCurrent(), job);
            recordResume();
        });
        MockVaadin.clientRoundtrip();
        final Thread worker = new Thread(() -> job.complete("done"));
        worker.start();
        worker.join();
        MockVaadin.clientRoundtrip();
        assertTrue(resumed.get());
        assertEquals(Request.NONE, seenAfterPark.get());
    }

    @Test
    public void uiFibersAccessFromABackgroundThreadSeesNone() throws InterruptedException {
        final UI ui = UI.getCurrent();
        final Thread worker = new Thread(() -> UIFibers.access(ui, this::recordResume));
        worker.start();
        worker.join();
        MockVaadin.clientRoundtrip();
        assertTrue(resumed.get());
        assertEquals(Request.NONE, seenAfterPark.get());
    }

    /**
     * The inline body ends with the request that woke it, and its caller carries on with it rather
     * than with the request it had before the park.
     */
    @Test
    public void aParkInsideAnInlineBodyLeavesTheCallerWithTheRequestThatWokeIt() {
        final CompletableFuture<String> answer = new CompletableFuture<>();
        UIFibers.runLater(() -> {
            UIFibers.runUntilPark(() -> UIFibers.parkAndAwait(UI.getCurrent(), answer));
            recordResume();
        });
        MockVaadin.clientRoundtrip();
        final Request click = playAnotherRequest();
        answer.complete("yes");   // the test thread holds the session lock, as a listener does
        MockVaadin.clientRoundtrip();
        assertTrue(resumed.get());
        assertEquals(click, seenAfterPark.get());
    }

    /**
     * Plain {@link NavigationAccessControl} takes the user from {@link VaadinRequest#getCurrent()},
     * counting none as anonymous.
     */
    @Test
    public void navigatingAfterADialogSeesTheLoggedInUser() {
        final NavigationAccessControl accessControl = new NavigationAccessControl();
        accessControl.setLoginView(TestViews.LoginView.class);
        UI.getCurrent().addBeforeEnterListener(accessControl);
        MockVaadin.login("user");
        UI.getCurrent().navigate(TestViews.SecuredView.class);
        _assertOne(TestViews.SecuredView.class);  // the setup lets the user in outside a UI fiber
        UI.getCurrent().navigate(TestViews.LoginView.class);  // every route without an annotation is denied now

        UIFibers.runLater(() -> {
            if (BlockingDialogs.showAndAwait(confirmDialog()) == ConfirmDialogOutcome.CONFIRM) {
                UI.getCurrent().navigate(TestViews.SecuredView.class);
            }
        });
        MockVaadin.clientRoundtrip();
        _fireConfirm(_get(ConfirmDialog.class));
        MockVaadin.clientRoundtrip();
        _assertNone(TestViews.LoginView.class);
        _assertOne(TestViews.SecuredView.class);
    }

    private void recordResume() {
        seenAfterPark.set(Request.current());
        resumed.set(true);
    }

    /**
     * Makes a new request current on the test thread, as a click arrives in one of its own. It
     * wraps Karibu's mock request, so the user is the same.
     */
    private static Request playAnotherRequest() {
        final VaadinServletService service = (VaadinServletService) VaadinService.getCurrent();
        final Request click = new Request(
                new VaadinServletRequest(((VaadinServletRequest) VaadinRequest.getCurrent()).getHttpServletRequest(), service),
                new VaadinServletResponse(((VaadinServletResponse) VaadinResponse.getCurrent()).getHttpServletResponse(), service));
        CurrentInstance.set(VaadinRequest.class, click.request());
        CurrentInstance.set(VaadinResponse.class, click.response());
        return click;
    }

    private static ConfirmDialog confirmDialog() {
        final ConfirmDialog dialog = new ConfirmDialog();
        dialog.setText("Sure?");
        return dialog;
    }

    /**
     * The request and response current on a thread, compared by identity.
     */
    private record Request(@Nullable VaadinRequest request, @Nullable VaadinResponse response) {
        static final Request NONE = new Request(null, null);

        static Request current() {
            return new Request(VaadinRequest.getCurrent(), VaadinResponse.getCurrent());
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Request other && request == other.request && response == other.response;
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(request) * 31 + System.identityHashCode(response);
        }
    }
}
