/*
 * Copyright 2026 Martin Vysny
 *
 * Licensed under the Apache License, Version 2.0. See the LICENSE file in the
 * project root for the full license text.
 */
package com.github.mvysny.blockingdialogs.listeners;

import com.github.mvysny.blockingdialogs.UIFibers;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.dom.Element;
import com.vaadin.flow.server.ServiceInitEvent;
import com.vaadin.flow.server.VaadinServiceInitListener;
import com.vaadin.flow.server.Version;
import com.vaadin.flow.server.communication.ServerRpcHandler;
import com.vaadin.flow.server.communication.UidlRequestHandler;
import com.vaadin.flow.server.communication.rpc.RpcInvocationHandler;
import com.vaadin.flow.shared.JsonConstants;
import com.vaadin.flow.shared.ui.Transport;
import tools.jackson.databind.JsonNode;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

/**
 * Runs every listener in a UI fiber, so that it may block on a dialog as written:
 * <pre>{@code
 * delete.addClickListener(e -> {
 *     if (Dialogs.confirm("Delete notes.txt?")) {   // no UIFibers.runLater around it
 *         store.delete("notes.txt");
 *     }
 * });
 * }</pre>
 * The jar on the classpath is the switch: Vaadin finds this class through {@code META-INF/services},
 * on Spring too. Each invocation the client sends runs inside {@link UIFibers#runUntilPark}, so a
 * listener that never parks still ends before the response is written, and one that parks gets its
 * dialog into that response.
 * <p>
 * Needs Vaadin 25+, unlike the API: on 24 the app fails to start.
 * <p>
 * Refuses {@code @Push(transport = WEBSOCKET)}, whose client sends the invocations past this once its
 * socket is up: the UI's first request fails. Every other transport sends them through here.
 * <p>
 * A navigation observer may block too: while it asks, the client router is told the navigation is
 * paused, as for a postponed one, so the loading indicator stops.
 * <p>
 * A listener's exception goes to the session's {@code ErrorHandler} as any UI fiber's, the same
 * wherever it throws: its {@code ErrorEvent} carries no component, and Vaadin's
 * {@code RpcInvocationFailedEvent} doesn't fire for it. {@code RpcInvocationEndedEvent} fires once the
 * listener ends or first parks, when the request lets go of the session lock.
 *
 * <h2>Implementation detail</h2>
 * Adds a {@link UidlRequestHandler} ahead of Vaadin's own, whose {@link ServerRpcHandler} wraps every
 * {@link RpcInvocationHandler}. A property sync ({@code mSync}) is handled in two steps, every value
 * of the request applied before any change event fires, so only its change event is wrapped.
 */
public final class BlockingListeners implements VaadinServiceInitListener {
    @Override
    public void serviceInit(ServiceInitEvent event) {
        refuseVaadin24();
        event.addRequestHandler(new UIFiberUidlRequestHandler());
        event.getSource().addUIInitListener(e -> refuseWebsocket(e.getUI()));
    }

    /**
     * Fails the app's startup on Vaadin 24, whose {@code RpcInvocationHandler} takes elemental's
     * {@code JsonObject}, not Jackson 3's {@code JsonNode}.
     */
    private static void refuseVaadin24() {
        if (Version.getMajorVersion() < 25) {
            throw new Error("vaadin-blocking-listeners needs Vaadin 25+, this is Flow " + Version.getFullVersion()
                    + "; on Vaadin 24, remove the jar and start a blocking listener's UI fiber with UIFibers.runLater");
        }
    }

    /**
     * @throws Error rather than an exception, which Vaadin would only log.
     */
    private static void refuseWebsocket(UI ui) {
        if (ui.getPushConfiguration().getTransport() == Transport.WEBSOCKET) {
            throw new Error("vaadin-blocking-listeners can't run listeners in UI fibers with"
                    + " @Push(transport = WEBSOCKET), whose client sends them past it once the socket is up;"
                    + " use WEBSOCKET_XHR, @Push's default");
        }
    }

    private static final class UIFiberUidlRequestHandler extends UidlRequestHandler {
        @Override
        protected ServerRpcHandler createRpcHandler() {
            return new UIFiberRpcHandler();
        }
    }

    private static final class UIFiberRpcHandler extends ServerRpcHandler {
        private final Map<String, RpcInvocationHandler> handlers = super.getInvocationHandlers().entrySet().stream()
                .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, e -> new UIFiberInvocationHandler(e.getValue())));

        @Override
        protected Map<String, RpcInvocationHandler> getInvocationHandlers() {
            return handlers;
        }
    }

    private static final class UIFiberInvocationHandler implements RpcInvocationHandler {
        private final RpcInvocationHandler delegate;

        UIFiberInvocationHandler(RpcInvocationHandler delegate) {
            this.delegate = delegate;
        }

        @Override
        public String getRpcType() {
            return delegate.getRpcType();
        }

        @Override
        public Optional<Runnable> handle(UI ui, JsonNode invocationJson) {
            if (JsonConstants.RPC_TYPE_MAP_SYNC.equals(getRpcType())) {
                return delegate.handle(ui, invocationJson).map(changeEvent -> () -> UIFibers.runUntilPark(changeEvent));
            }
            final AtomicBoolean ended = new AtomicBoolean();
            UIFibers.runUntilPark(() -> {
                try {
                    // only a property sync returns something to run later
                    delegate.handle(ui, invocationJson);
                } finally {
                    ended.set(true);
                }
            });
            // a parked UI fiber resumes only in a drain, so it can't end while this holds the lock
            if (!ended.get() && isClientRouterNavigation(invocationJson)) {
                pauseClientRouter(ui);
            }
            return Optional.empty();
        }

        private static boolean isClientRouterNavigation(JsonNode invocationJson) {
            final JsonNode event = invocationJson.get(JsonConstants.RPC_EVENT_TYPE);
            return JsonConstants.RPC_TYPE_EVENT.equals(invocationJson.get(JsonConstants.RPC_TYPE).asString())
                    && event != null && UI.BrowserNavigateEvent.EVENT_NAME.equals(event.asString());
        }

        /**
         * Tells the client router its navigation waits for the user, as {@code UI.browserNavigate}
         * does for a postponed one: the loading indicator stops, and the navigation stays pending until
         * the parked observer returns and {@code browserNavigate} answers {@code serverConnected}.
         */
        private static void pauseClientRouter(UI ui) {
            final Element wrapper = ui.getInternals().getWrapperElement();
            if (wrapper != null) {
                wrapper.executeJs("this.serverPaused()");
            }
        }
    }
}
