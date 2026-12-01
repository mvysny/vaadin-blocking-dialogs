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
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.confirmdialog.ConfirmDialog;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.internal.nodefeature.ElementPropertyMap;
import com.vaadin.flow.internal.nodefeature.PropertyChangeDeniedException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import static com.github.mvysny.kaributesting.v10.LocatorJ._assertNone;
import static com.github.mvysny.kaributesting.v10.LocatorJ._assertOne;
import static com.github.mvysny.kaributesting.v10.LocatorJ._click;
import static com.github.mvysny.kaributesting.v10.LocatorJ._get;
import static com.github.mvysny.kaributesting.v10.LocatorJ._setValue;
import static com.github.mvysny.kaributesting.v10.pro.ConfirmDialogKt._fireCancel;
import static com.github.mvysny.kaributesting.v10.pro.ConfirmDialogKt._fireConfirm;
import static com.github.mvysny.kaributesting.v10.pro.ConfirmDialogKt._fireReject;
import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link BlockingDialogs}, driven as {@link UIFibersTests} explains.
 */
public abstract class BlockingDialogsTests {
    /**
     * What the UI fibers of a test did, in order.
     */
    private final List<String> log = new ArrayList<>();

    @Nested
    public class ConfirmDialogHelper {
        @Test
        public void returnsTheAnswer() {
            for (ConfirmDialogOutcome answer : ConfirmDialogOutcome.values()) {
                UIFibers.runLater(() -> log.add("answer: " + BlockingDialogs.showAndAwait(confirmDialog("Sure?"))));
                final ConfirmDialog dialog = _get(ConfirmDialog.class);
                switch (answer) {
                    case CONFIRM -> _fireConfirm(dialog);
                    case REJECT -> _fireReject(dialog);
                    case CANCEL -> _fireCancel(dialog);
                }
                _assertNone(ConfirmDialog.class);
            }
            assertEquals(List.of("answer: CONFIRM", "answer: REJECT", "answer: CANCEL"), log);
        }

        @Test
        public void closedByTheAppIsCancel() {
            UIFibers.runLater(() -> log.add("answer: " + BlockingDialogs.showAndAwait(confirmDialog("Sure?"))));
            _get(ConfirmDialog.class).close();
            MockVaadin.clientRoundtrip();
            assertEquals(List.of("answer: CANCEL"), log);
        }

        /**
         * A Confirm click as Vaadin 25 handles it: the client's {@code opened=false} first, then the
         * click ({@code R_confirm_dialog_close}).
         */
        @Test
        public void closedByTheUserIsNoAnswerOfItsOwn() throws PropertyChangeDeniedException {
            UIFibers.runLater(() -> log.add("answer: " + BlockingDialogs.showAndAwait(confirmDialog("Sure?"))));
            final ConfirmDialog dialog = _get(ConfirmDialog.class);
            dialog.getElement().getNode().getFeature(ElementPropertyMap.class)
                    .deferredUpdateFromClient("opened", false).run();
            _fireConfirm(dialog);
            MockVaadin.clientRoundtrip();
            assertEquals(List.of("answer: CONFIRM"), log);
        }

        @Test
        public void sameDialogShownTwice() {
            final ConfirmDialog dialog = confirmDialog("Sure?");
            UIFibers.runLater(() -> {
                log.add("first: " + BlockingDialogs.showAndAwait(dialog));
                log.add("second: " + BlockingDialogs.showAndAwait(dialog));
            });
            _fireConfirm(_get(ConfirmDialog.class));
            _fireReject(_get(ConfirmDialog.class));
            MockVaadin.clientRoundtrip();
            assertEquals(List.of("first: CONFIRM", "second: REJECT"), log);
        }

        /**
         * vaadin-loom's demo: two nested confirms, one answer each.
         */
        @Test
        public void nestedDialogs() {
            UIFibers.runLater(() -> {
                if (BlockingDialogs.showAndAwait(confirmDialog("Are you sure?")) == ConfirmDialogOutcome.CONFIRM) {
                    log.add("second: " + BlockingDialogs.showAndAwait(confirmDialog("Are you really sure?")));
                }
            });
            _fireConfirm(_get(ConfirmDialog.class));
            _fireCancel(_get(ConfirmDialog.class));
            _assertNone(ConfirmDialog.class);
            assertEquals(List.of("second: CANCEL"), log);
        }

        @Test
        public void serializableWhileWaiting() {
            UIFibers.runLater(() -> log.add("answer: " + BlockingDialogs.showAndAwait(confirmDialog("Sure?"))));
            final ConfirmDialog dialog = _get(ConfirmDialog.class);
            assertDoesNotThrow(() -> serialize(dialog));
            _fireConfirm(dialog);
            MockVaadin.clientRoundtrip();
            assertEquals(List.of("answer: CONFIRM"), log);
        }

        @Test
        public void preserveOnRefreshKeepsTheWaitAndResumesOnTheNewUI() {
            UI.getCurrent().navigate(TestViews.PreservedView.class);
            final UI oldUI = UI.getCurrent();
            final AtomicReference<UI> uiAfterPark = new AtomicReference<>();
            UIFibers.runLater(() -> {
                log.add("answer: " + BlockingDialogs.showAndAwait(confirmDialog("Sure?")));
                uiAfterPark.set(UI.getCurrent());
            });
            _assertOne(ConfirmDialog.class);

            UI.getCurrent().getPage().reload();
            _fireConfirm(_get(ConfirmDialog.class));
            MockVaadin.clientRoundtrip();

            assertEquals(List.of("answer: CONFIRM"), log);
            assertNotSame(oldUI, UI.getCurrent());
            assertSame(UI.getCurrent(), uiAfterPark.get(), "the UI fiber follows its dialog to the new UI");
        }

        @Test
        public void outsideAUIFiberThrowsWithoutOpening() {
            final ConfirmDialog dialog = confirmDialog("Sure?");
            assertThrows(IllegalStateException.class, () -> BlockingDialogs.showAndAwait(dialog));
            assertFalse(dialog.isOpened());
        }
    }

    @Nested
    public class DialogHelper {
        @Test
        public void returnsTheAnswer() {
            UIFibers.runLater(() -> {
                final CompletableFuture<String> name = new CompletableFuture<>();
                final TextField field = new TextField("File name");
                final Dialog dialog = new Dialog(field, new Button("Save", e -> name.complete(field.getValue())));
                log.add("name: " + BlockingDialogs.showAndAwait(dialog, name));
            });
            _setValue(_get(TextField.class, spec -> spec.withLabel("File name")), "notes.txt");
            _click(_get(Button.class, spec -> spec.withText("Save")));
            MockVaadin.clientRoundtrip();
            assertEquals(List.of("name: notes.txt"), log);
            _assertNone(Dialog.class);
        }

        @Test
        public void closesTheDialogWhenTheWaitDies() {
            final AtomicReference<Dialog> dialog = new AtomicReference<>();
            UIFibers.runLater(() -> {
                dialog.set(new Dialog());
                try {
                    BlockingDialogs.showAndAwait(dialog.get(), new CompletableFuture<>());
                    log.add("answered");
                } finally {
                    log.add("finally");
                }
            });
            _assertOne(Dialog.class);
            dialog.get().removeFromParent();  // the dialog dies unanswered
            MockVaadin.clientRoundtrip();
            MockVaadin.clientRoundtrip();
            assertEquals(List.of("finally"), log);
            assertFalse(dialog.get().isOpened());
        }
    }

    /**
     * {@link TestViews.AskingView}, left by a navigation from a UI fiber - its observer blocking there.
     */
    @Nested
    public class CancelNavigation {
        @BeforeEach
        public void navigate() {
            UI.getCurrent().navigate(TestViews.AskingView.class);
        }

        @Test
        public void staysOnNo() {
            UIFibers.runLater(() -> UI.getCurrent().navigate(TestViews.OtherView.class));
            _fireCancel(_get(ConfirmDialog.class));
            MockVaadin.clientRoundtrip();
            _assertOne(TestViews.AskingView.class);
            _assertNone(TestViews.OtherView.class);
        }

        @Test
        public void leavesOnYes() {
            UIFibers.runLater(() -> UI.getCurrent().navigate(TestViews.OtherView.class));
            _fireConfirm(_get(ConfirmDialog.class));
            MockVaadin.clientRoundtrip();
            _assertOne(TestViews.OtherView.class);
            _assertNone(TestViews.AskingView.class);
        }
    }

    private static ConfirmDialog confirmDialog(String text) {
        final ConfirmDialog dialog = new ConfirmDialog();
        dialog.setText(text);
        dialog.setRejectable(true);
        dialog.setCancelable(true);
        return dialog;
    }

    private static void serialize(Object o) throws IOException {
        try (ObjectOutputStream out = new ObjectOutputStream(new ByteArrayOutputStream())) {
            out.writeObject(o);
        }
    }
}
