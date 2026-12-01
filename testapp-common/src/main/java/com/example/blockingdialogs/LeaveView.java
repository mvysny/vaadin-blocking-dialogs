/*
 * Copyright 2026 Martin Vysny
 *
 * Licensed under the Apache License, Version 2.0. See the LICENSE file in the
 * project root for the full license text.
 */
package com.example.blockingdialogs;

import com.vaadin.flow.component.html.H2;
import com.vaadin.flow.component.html.Paragraph;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.router.BeforeLeaveEvent;
import com.vaadin.flow.router.BeforeLeaveEvent.ContinueNavigationAction;
import com.vaadin.flow.router.BeforeLeaveObserver;
import com.vaadin.flow.router.PageTitle;
import com.vaadin.flow.router.Route;

/**
 * Asks before the user leaves: a {@link BeforeLeaveObserver} blocks on a dialog, as any listener may.
 * The navigation waits for the answer - the client router's too, for a menu click or Back.
 */
@Route(value = "leave", layout = MainLayout.class)
@PageTitle("Leave?")
public class LeaveView extends VerticalLayout implements BeforeLeaveObserver {
    public LeaveView() {
        add(new H2("Leave?"),
                new Paragraph("This page asks before you leave it: Vaadin's postpone(), then proceed() or"
                        + " cancel() - with the dialog in between, rather than in its listeners."));
        add(new TryThis("Click another page in the menu: No keeps you here, Yes takes you there.",
                "The browser's Back button asks too."),
                new SourceCode("Blocking", LeaveView.class, "blocking"));
    }

    // demo:begin blocking
    @Override
    public void beforeLeave(BeforeLeaveEvent event) {
        final ContinueNavigationAction navigation = event.postpone();
        if (Dialogs.confirm("Leave without saving?")) {
            navigation.proceed();
        } else {
            navigation.cancel();
        }
    }
    // demo:end blocking
}
