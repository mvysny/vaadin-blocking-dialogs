/*
 * Copyright 2026 Martin Vysny
 *
 * Licensed under the Apache License, Version 2.0. See the LICENSE file in the
 * project root for the full license text.
 */
package com.example.blockingdialogs;

import com.github.mvysny.blockingdialogs.BlockingDialogs;
import com.github.mvysny.blockingdialogs.UIFibers;
import com.github.mvysny.kaributesting.v10.MockVaadin;
import com.github.mvysny.kaributesting.v10.Routes;
import com.github.mvysny.kaributesting.v10.mock.MockVaadinServlet;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.server.VaadinSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import javax.management.ObjectName;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What a UI fiber costs on the runner of the app that extends it, printed rather than asserted: the
 * memory of one parked on an open dialog, and the time of one that never parks - what every click
 * pays under {@code vaadin-blocking-listeners} - and of one parked and woken. Each app runs it alone,
 * with {@code ./gradlew :testapp-<runner>:measure}, in a JVM whose heap is fixed and pre-touched: the
 * resident set then grows only by what the runner allocates outside the heap. Native memory tracking
 * splits the thread stacks out of that.
 * <p>
 * A baseline, not a budget: a fiber's committed stack is the deepest it went before its park, and
 * these park a few frames below their body. {@code -Dmeasure.parked=} and {@code -Dmeasure.runs=}
 * change the counts.
 */
@Tag("measure")
public abstract class FiberCostTest {
    private static final int PARKED = Integer.getInteger("measure.parked", 2_000);
    private static final int RUNS = Integer.getInteger("measure.runs", 20_000);

    /**
     * @return the Karibu servlet the app's runner needs.
     */
    protected abstract MockVaadinServlet createServlet(Routes routes);

    @BeforeEach
    public void setupVaadin() {
        final MockVaadinServlet servlet = createServlet(new Routes().autoDiscoverViews("com.example.blockingdialogs"));
        MockVaadin.setup(servlet.getUiFactory(), servlet);
    }

    @AfterEach
    public void tearDownVaadin() {
        MockVaadin.tearDown();
    }

    @Test
    public void parkedOnADialog() {
        final VaadinSession session = VaadinSession.getCurrent();
        final List<CompletableFuture<String>> answers = new ArrayList<>();
        final Snapshot before = Snapshot.take();
        for (int i = 0; i < PARKED; i++) {
            final CompletableFuture<String> answer = new CompletableFuture<>();
            answers.add(answer);
            final Dialog dialog = new Dialog(new Span("Delete file " + i + "?"));
            UIFibers.runUntilPark(() -> BlockingDialogs.showAndAwait(dialog, answer));
        }
        final Snapshot parked = Snapshot.take();
        System.out.printf("%n%s, %,d UI fibers parked on a dialog, per fiber:%n", runner(), PARKED);
        System.out.printf("  resident, outside the heap  %,8.1f KB%n", (parked.residentKb - before.residentKb) / (double) PARKED);
        System.out.printf("  thread stacks, committed    %,8.1f KB  (NMT)%n", (parked.stacksCommittedKb - before.stacksCommittedKb) / (double) PARKED);
        System.out.printf("  thread stacks, reserved     %,8.1f KB  (NMT, address space)%n", (parked.stacksReservedKb - before.stacksReservedKb) / (double) PARKED);
        System.out.printf("  heap, live after GC         %,8.1f KB  (the dialog's components included)%n", (parked.heapUsedKb - before.heapUsedKb) / (double) PARKED);
        System.out.printf("  platform threads            %,8.2f%n", (parked.platformThreads - before.platformThreads) / (double) PARKED);

        answers.forEach(answer -> answer.complete("ok"));
        session.getService().runPendingAccessTasks(session);
    }

    @Test
    public void neverParks() {
        time("a UI fiber that never parks", () -> UIFibers.runUntilPark(() -> {
        }));
    }

    @Test
    public void parkedAndWoken() {
        final UI ui = UI.getCurrent();
        final VaadinSession session = VaadinSession.getCurrent();
        time("a UI fiber parked and woken", () -> {
            final CompletableFuture<String> answer = new CompletableFuture<>();
            UIFibers.runUntilPark(() -> UIFibers.parkAndAwait(ui, answer));
            answer.complete("ok");
            session.getService().runPendingAccessTasks(session);
        });
    }

    private void time(String what, Runnable run) {
        for (int i = 0; i < RUNS / 4; i++) {
            run.run();
        }
        final long start = System.nanoTime();
        for (int i = 0; i < RUNS; i++) {
            run.run();
        }
        final double micros = (System.nanoTime() - start) / 1000.0 / RUNS;
        System.out.printf("%n%s, %s: %,.1f µs each, over %,d runs%n", runner(), what, micros, RUNS);
    }

    private String runner() {
        return getClass().getSimpleName().replace("FiberCostTest", "").toLowerCase() + " runner";
    }

    /**
     * The memory figures of the JVM, after a GC; -1 for one this JVM can't tell.
     */
    private record Snapshot(long residentKb, long stacksCommittedKb, long stacksReservedKb, long heapUsedKb,
                            int platformThreads) {
        private static final Pattern STACKS = Pattern.compile("stack: reserved=(\\d+)KB, committed=(\\d+)KB");

        static Snapshot take() {
            for (int i = 0; i < 3; i++) {
                System.gc();
            }
            final long heapUsedKb = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed() / 1024;
            final Matcher stacks = STACKS.matcher(nativeMemorySummary());
            final boolean tracked = stacks.find();
            return new Snapshot(readResidentKb(), tracked ? Long.parseLong(stacks.group(2)) : -1,
                    tracked ? Long.parseLong(stacks.group(1)) : -1, heapUsedKb,
                    ManagementFactory.getThreadMXBean().getThreadCount());
        }

        private static long readResidentKb() {
            try {
                for (String line : Files.readAllLines(Path.of("/proc/self/status"))) {
                    if (line.startsWith("VmRSS:")) {
                        return Long.parseLong(line.replaceAll("\\D", ""));
                    }
                }
                return -1;
            } catch (IOException e) {
                return -1;
            }
        }

        /**
         * {@code jcmd <pid> VM.native_memory summary}, from inside: empty unless the JVM runs with
         * {@code -XX:NativeMemoryTracking=summary}.
         */
        private static String nativeMemorySummary() {
            try {
                return (String) ManagementFactory.getPlatformMBeanServer().invoke(
                        new ObjectName("com.sun.management:type=DiagnosticCommand"), "vmNativeMemory",
                        new Object[]{new String[]{"summary"}}, new String[]{String[].class.getName()});
            } catch (Exception e) {
                return "";
            }
        }
    }
}
