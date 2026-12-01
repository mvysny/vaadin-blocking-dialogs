/*
 * Copyright 2026 Martin Vysny
 *
 * Licensed under the Apache License, Version 2.0. See the LICENSE file in the
 * project root for the full license text.
 */
package com.example.blockingdialogs;

import com.github.mvysny.blockingdialogs.UIFibers;
import com.github.mvysny.kaributesting.v10.MockVaadin;
import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.UI;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import static com.example.blockingdialogs.DemoTesting.awaitUntil;
import static com.example.blockingdialogs.DemoTesting.confirmDialog;
import static com.github.mvysny.kaributesting.v10.LocatorJ._assertNone;
import static com.github.mvysny.kaributesting.v10.LocatorJ._assertOne;
import static com.github.mvysny.kaributesting.v10.LocatorJ._find;
import static com.github.mvysny.kaributesting.v10.pro.ConfirmDialogKt._fireCancel;
import static com.github.mvysny.kaributesting.v10.pro.ConfirmDialogKt._fireConfirm;

/**
 * {@link LeaveView}, left by a server-side {@code navigate()} in a UI fiber, as a listener's would
 * run; the client router's navigation only a browser shows ({@code BrowserDemoTest}).
 */
public abstract class LeaveTests {
    @BeforeEach
    public void navigate() {
        UI.getCurrent().navigate(LeaveView.class);
    }

    @Test
    public void yesLeaves() {
        leaveFor(DeleteFilesView.class);
        _fireConfirm(confirmDialog("Leave without saving?"));
        awaitUntil("the navigation ends", () -> !_find(DeleteFilesView.class).isEmpty());
        _assertNone(LeaveView.class);
    }

    @Test
    @Disabled("cancel() inside the observer only clears the postponement, so No leaves the page; see"
            + " design/ideas/every-listener-a-ui-fiber.md, step C")
    public void noStays() {
        leaveFor(DeleteFilesView.class);
        _fireCancel(confirmDialog("Leave without saving?"));
        MockVaadin.clientRoundtrip();
        _assertOne(LeaveView.class);
        _assertNone(DeleteFilesView.class);
    }

    private static void leaveFor(Class<? extends Component> view) {
        UIFibers.runUntilPark(() -> UI.getCurrent().navigate(view));
    }
}
