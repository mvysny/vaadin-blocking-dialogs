/*
 * Copyright 2026 Martin Vysny
 *
 * Licensed under the Apache License, Version 2.0. See the LICENSE file in the
 * project root for the full license text.
 */
package com.github.mvysny.blockingdialogs.uifiber.tck;

import com.github.mvysny.blockingdialogs.BlockingDialogs;
import com.github.mvysny.blockingdialogs.ConfirmDialogOutcome;
import com.vaadin.flow.component.confirmdialog.ConfirmDialog;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.router.BeforeLeaveEvent;
import com.vaadin.flow.router.BeforeLeaveObserver;
import com.vaadin.flow.router.PreserveOnRefresh;
import com.vaadin.flow.router.Route;
import com.vaadin.flow.server.auth.AnonymousAllowed;
import jakarta.annotation.security.PermitAll;

/**
 * The routes of the tests: somewhere to start, somewhere to navigate away to, a preserved view,
 * a secured view with its login view - secured only where a test installs a
 * {@link com.vaadin.flow.server.auth.NavigationAccessControl} - and a view that asks before it is left.
 */
public final class TestViews {
    private TestViews() {
    }

    @Route("")
    public static class StartView extends Div {
    }

    @Route("other")
    public static class OtherView extends Div {
    }

    @Route("preserved")
    @PreserveOnRefresh
    public static class PreservedView extends Div {
    }

    @Route("secured")
    @PermitAll
    public static class SecuredView extends Div {
    }

    @Route("login")
    @AnonymousAllowed
    public static class LoginView extends Div {
    }

    /**
     * Asks before it is left, blocking, and cancels the navigation unless the user confirms.
     */
    @Route("asking")
    public static class AskingView extends Div implements BeforeLeaveObserver {
        @Override
        public void beforeLeave(BeforeLeaveEvent event) {
            final ConfirmDialog dialog = new ConfirmDialog();
            dialog.setText("Leave?");
            dialog.setCancelable(true);
            if (BlockingDialogs.showAndAwait(dialog) != ConfirmDialogOutcome.CONFIRM) {
                BlockingDialogs.cancelNavigation(event);
            }
        }
    }
}
