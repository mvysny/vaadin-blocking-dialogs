/*
 * Copyright 2026 Martin Vysny
 *
 * Licensed under the Apache License, Version 2.0. See the LICENSE file in the
 * project root for the full license text.
 */
package com.github.mvysny.blockingdialogs.uifiber.tck;

import com.github.mvysny.blockingdialogs.BlockingDialogs;
import com.github.mvysny.blockingdialogs.UIFibers;
import com.github.mvysny.fakeservlet.FakeRequest;
import com.github.mvysny.fakeservlet.FakeResponse;
import com.github.mvysny.kaributesting.v10.MockVaadin;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.confirmdialog.ConfirmDialog;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.internal.nodefeature.ElementPropertyMap;
import com.vaadin.flow.internal.nodefeature.NodeFeatureRegistry;
import com.vaadin.flow.server.RequestHandler;
import com.vaadin.flow.server.UIInitEvent;
import com.vaadin.flow.server.VaadinRequest;
import com.vaadin.flow.server.VaadinService;
import com.vaadin.flow.server.VaadinServletRequest;
import com.vaadin.flow.server.VaadinServletResponse;
import com.vaadin.flow.server.VaadinServletService;
import com.vaadin.flow.server.VaadinSession;
import com.vaadin.flow.shared.ui.Transport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static com.github.mvysny.kaributesting.v10.LocatorJ._find;
import static com.github.mvysny.kaributesting.v10.LocatorJ._get;
import static com.github.mvysny.kaributesting.v10.pro.ConfirmDialogKt._fireConfirm;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * {@code vaadin-blocking-listeners}' hook, on this runner: each test sends a UIDL request as the
 * browser does, to the first request handler that takes it - Karibu's own {@code _click()} skips the
 * RPC path the hook wraps ({@code R_rpc_dispatch}).
 */
public abstract class BlockingListenersTests {
    /**
     * What the listeners did, in order.
     */
    private final List<String> log = new ArrayList<>();

    private final Div target = new Div();

    @BeforeEach
    public void addTarget() {
        _get(TestViews.StartView.class).add(target);
    }

    @Test
    public void aListenerThatEndsEndsBeforeTheResponse() throws IOException {
        target.getElement().addEventListener("act", e -> log.add("in a UI fiber: " + UIFibers.isInUIFiber()));
        send(event("act"));
        assertEquals(List.of("in a UI fiber: true"), log);
    }

    @Test
    public void aListenerThatParksGetsItsDialogIntoTheResponse() throws IOException {
        target.getElement().addEventListener("act", e -> log.add("answer: " + BlockingDialogs.showAndAwait(confirm("Sure?"))));
        send(event("act"));
        assertEquals(List.of(), log);
        _fireConfirm(_get(ConfirmDialog.class));
        MockVaadin.clientRoundtrip();
        assertEquals(List.of("answer: CONFIRM"), log);
    }

    /**
     * Every value of the request applied before any change event, as Vaadin does; each change event
     * its own UI fiber, so one that parks doesn't hold the next back.
     */
    @Test
    public void propertySyncsApplyEveryValueFirstThenEachEventParksOnItsOwn() throws IOException {
        for (String property : List.of("a", "b")) {
            target.getElement().addPropertyChangeListener(property, property + "-changed", e -> {
                final String other = property.equals("a") ? "b" : "a";
                log.add(property + " sees " + other + "=" + target.getElement().getProperty(other));
                log.add(property + ": " + BlockingDialogs.showAndAwait(confirm(property + "?")));
            });
        }
        send(sync("a", "1") + "," + sync("b", "2"));
        assertEquals(List.of("a sees b=2", "b sees a=1"), log);
        assertEquals(2, _find(ConfirmDialog.class).size());
        _find(ConfirmDialog.class).forEach(dialog -> _fireConfirm(dialog));
        MockVaadin.clientRoundtrip();
        assertEquals(List.of("a sees b=2", "b sees a=1", "a: CONFIRM", "b: CONFIRM"), log);
    }

    /**
     * Thrown as an {@link Error}, which Vaadin's event bus doesn't swallow.
     */
    @Test
    public void refusesPureWebsocketAtUIInit() {
        final UI ui = UI.getCurrent();
        final VaadinService service = VaadinService.getCurrent();
        ui.getPushConfiguration().setTransport(Transport.WEBSOCKET);
        assertThrows(Error.class, () -> service.getEventBus().fireEvent(new UIInitEvent(ui, service)));
        ui.getPushConfiguration().setTransport(Transport.WEBSOCKET_XHR);
        assertDoesNotThrow(() -> service.getEventBus().fireEvent(new UIInitEvent(ui, service)));
    }

    private String event(String name) {
        return "{\"type\":\"event\",\"node\":" + target.getElement().getNode().getId() + ",\"event\":\"" + name
                + "\",\"data\":{}}";
    }

    private String sync(String property, String value) {
        return "{\"type\":\"mSync\",\"node\":" + target.getElement().getNode().getId() + ",\"feature\":"
                + NodeFeatureRegistry.getId(ElementPropertyMap.class) + ",\"property\":\"" + property
                + "\",\"value\":\"" + value + "\"}";
    }

    /**
     * Sends {@code invocations} in one UIDL request, through the service's request handlers in their
     * order, and returns once the response is written. The request ends as a real one does, its
     * ultimate unlock draining the access queue; then the test thread takes Karibu's lock back.
     */
    private static void send(String invocations) throws IOException {
        final UI ui = UI.getCurrent();
        final VaadinSession session = ui.getSession();
        final VaadinServletRequest request = (VaadinServletRequest) VaadinRequest.getCurrent();
        final FakeRequest fake = (FakeRequest) request.getRequest();
        fake.getParameters().put("v-r", new String[]{"uidl"});
        fake.getParameters().put("v-uiId", new String[]{String.valueOf(ui.getUIId())});
        fake.setContent(("{\"csrfToken\":\"" + ui.getCsrfToken() + "\",\"rpc\":[" + invocations + "],\"syncId\":"
                + ui.getInternals().getServerSyncId() + ",\"clientId\":"
                + (ui.getInternals().getLastProcessedClientToServerId() + 1) + "}").getBytes(UTF_8));
        final VaadinServletResponse response = new VaadinServletResponse(new FakeResponse(),
                (VaadinServletService) session.getService());
        try {
            for (RequestHandler handler : session.getService().getRequestHandlers()) {
                if (handler.handleRequest(session, request, response)) {
                    return;
                }
            }
            throw new AssertionError("no request handler took the UIDL request");
        } finally {
            // the handler unlocks until the session is free, as a request thread holds no lock before
            if (!session.hasLock()) {
                session.lock();
            }
            fake.getParameters().remove("v-r");
            fake.getParameters().remove("v-uiId");
            fake.setContent(null);
        }
    }

    private static ConfirmDialog confirm(String text) {
        final ConfirmDialog dialog = new ConfirmDialog();
        dialog.setText(text);
        return dialog;
    }
}
