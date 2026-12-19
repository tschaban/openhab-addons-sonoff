/**
 * Copyright (c) 2010-2026 Contributors to the openHAB project
 *
 * See the NOTICE file(s) distributed with this work for additional
 * information.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * http://www.eclipse.org/legal/epl-2.0
 *
 * SPDX-License-Identifier: EPL-2.0
 */
package org.openhab.binding.sonoff.internal.communication;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.Isolated;
import org.openhab.binding.sonoff.internal.dto.commands.MultiSwitch;
import org.openhab.binding.sonoff.internal.dto.commands.SingleSwitch;
import org.openhab.binding.sonoff.internal.handler.SonoffDeviceListener;
import org.openhab.binding.sonoff.internal.handler.SonoffDeviceState;
import org.openhab.core.library.types.StringType;
import org.slf4j.LoggerFactory;

import com.google.gson.Gson;
import com.google.gson.JsonObject;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/** Behavioral tests for cloud relay acknowledgements and read-back. */
@Isolated
@Execution(ExecutionMode.SAME_THREAD)
class RelayVerificationTest {
    private final Gson gson = new Gson();
    private final SonoffCommunicationManagerListener listener = mock(SonoffCommunicationManagerListener.class);
    private final SonoffDeviceState state = mock(SonoffDeviceState.class);
    private final SonoffDeviceListener deviceListener = mock(SonoffDeviceListener.class);
    private final List<String> actions = new ArrayList<>();
    private final List<ScheduledTask> tasks = new ArrayList<>();
    private SonoffCommunicationManager manager;

    private record ScheduledTask(long delay, Runnable runnable) {
    }

    private void runNextTask() {
        ScheduledTask next = tasks.stream().min(Comparator.comparingLong(ScheduledTask::delay)).orElseThrow();
        tasks.remove(next);
        next.runnable().run();
    }

    @BeforeEach
    void setUp() {
        ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
        doAnswer(invocation -> {
            invocation.getArgument(0, Runnable.class).run();
            return null;
        }).when(scheduler).execute(any(Runnable.class));
        doAnswer(invocation -> {
            tasks.add(new ScheduledTask(invocation.getArgument(1), invocation.getArgument(0)));
            return mock(ScheduledFuture.class);
        }).when(scheduler).schedule(any(Runnable.class), anyLong(), any());
        manager = new SonoffCommunicationManager(listener, gson, scheduler);
        manager.start("cloud");
        manager.setApiKey("test-key");
        manager.isConnected(false, true);
        manager.setVerificationDelayMs(0);
        lenient().when(listener.getListener("device")).thenReturn(deviceListener);
    }

    private SonoffCommandMessage command(boolean retry) {
        SingleSwitch params = new SingleSwitch();
        params.setSwitch("on");
        SonoffCommandMessage message = new SonoffCommandMessage("switch", "device", true, params)
                .withRelayVerification();
        if (retry) {
            message.withRelayRetry();
        }
        return message;
    }

    private void respond(int receiptError, String... queryStates) {
        AtomicInteger queries = new AtomicInteger();
        doAnswer(invocation -> {
            JsonObject request = gson.fromJson(invocation.getArgument(0, String.class), JsonObject.class);
            String action = request.get("action").getAsString();
            actions.add(action);
            JsonObject response = new JsonObject();
            response.add("sequence", request.get("sequence"));
            response.addProperty("error", "query".equals(action) ? 0 : receiptError);
            if ("query".equals(action)) {
                JsonObject params = new JsonObject();
                String value = queryStates[Math.min(queries.getAndIncrement(), queryStates.length - 1)];
                if (!value.isEmpty()) {
                    params.addProperty("switch", value);
                }
                params.addProperty("privateExtra", "sensitive-value");
                response.addProperty("apikey", "other-secret");
                response.add("params", params);
            }
            manager.websocketMessage(gson.toJson(response));
            return null;
        }).when(listener).sendWebsocketMessage(anyString());
    }

    @Test
    void acceptedCommandReadsBackAndPublishesReportedState() {
        when(listener.getState("device")).thenReturn(state);
        respond(0, "on");
        manager.queueMessage(command(false));
        manager.run();
        runNextTask();
        assertEquals(List.of("update", "query"), actions);
        verify(state).updateState(
                argThat(value -> value.getAsJsonObject("params").get("switch").getAsString().equals("on")));
        verify(deviceListener).updateVerifiedRelay(state, 0);
    }

    @Test
    void timedCommandDoesNotResendAfterMissingReceiptOrBlockTheQueue() {
        SingleSwitch params = new SingleSwitch();
        params.setSwitch("on");
        var command = new SonoffCommandMessage("switch", "device", false, params).withoutReceiptRetry();
        manager.queueMessage(command);
        manager.run();

        verify(listener, times(1)).sendWebsocketMessage(anyString());
        runNextTask();
        verify(listener, times(1)).sendWebsocketMessage(anyString());
        assertEquals(0, tasks.size());

        manager.queueMessage(command(false));
        manager.run();
        verify(listener, times(2)).sendWebsocketMessage(anyString());
    }

    @Test
    void rejectedReceiptDoesNotQueryOrPublishState() {
        respond(400, "on");
        manager.queueMessage(command(false));
        manager.run();
        assertEquals(List.of("update"), actions);
        verify(state, never()).updateState(any());
    }

    @Test
    void mismatchRetriesOnlyWhenEnabledAndPublishesEachObservation() {
        when(listener.getState("device")).thenReturn(state);
        respond(0, "off", "on");
        manager.queueMessage(command(true));
        manager.run();
        runNextTask();
        runNextTask();
        runNextTask();
        runNextTask();
        assertEquals(List.of("update", "query", "update", "query"), actions);
        verify(state, times(2)).updateState(any());
    }

    @Test
    void missingRequestedFieldIsNotConfirmedOrRetried() {
        respond(0, "");
        manager.queueMessage(command(true));
        manager.run();
        runNextTask();
        assertEquals(List.of("update", "query"), actions);
        verify(state, never()).updateState(any());
    }

    @Test
    void invalidReportedSwitchIsUnverifiedAndNeverRetried() {
        respond(0, "toggle");
        manager.queueMessage(command(true));
        manager.run();
        runNextTask();
        assertEquals(List.of("update", "query"), actions);
        verify(deviceListener).updateRelayVerification(0, "UNVERIFIED");
        verify(state, never()).updateState(any());
    }

    @Test
    void queryDiagnosticOmitsDeviceIdCredentialAndOtherPayloadValues() {
        Logger logger = (Logger) LoggerFactory.getLogger(SonoffCommunicationManager.class);
        Level previous = logger.getLevel();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.DEBUG);
        try {
            respond(0, "on");
            manager.queueMessage(command(false));
            manager.run();
            runNextTask();
            List<String> diagnostics = appender.list.stream().map(ILoggingEvent::getFormattedMessage)
                    .filter(text -> text.startsWith("Cloud relay query ")).toList();
            assertTrue(diagnostics.stream()
                    .anyMatch(text -> text.contains("outlet=single") && text.contains("observed=on")));
            String diagnostic = String.join(" ", diagnostics);
            assertFalse(diagnostic.contains("test-key"));
            assertFalse(diagnostic.contains("other-secret"));
            assertFalse(diagnostic.contains("sensitive-value"));
            assertFalse(diagnostic.contains("device=device "));
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(previous);
            appender.stop();
        }
    }

    @Test
    void newerCommandSupersedesOlderQueuedIntent() {
        when(listener.getState("device")).thenReturn(state);
        respond(0, "off");
        SonoffCommandMessage old = command(true);
        SingleSwitch off = new SingleSwitch();
        off.setSwitch("off");
        SonoffCommandMessage newer = new SonoffCommandMessage("switch", "device", true, off).withRelayVerification();
        manager.queueMessage(old);
        manager.queueMessage(newer);
        manager.run();
        manager.run();
        runNextTask();
        assertEquals(List.of("update", "query"), actions);
        verify(state).updateState(
                argThat(value -> value.getAsJsonObject("params").get("switch").getAsString().equals("off")));
    }

    @Test
    void multichannelVerificationMatchesTargetOutletOnly() {
        when(listener.getState("device")).thenReturn(state);
        doAnswer(invocation -> {
            JsonObject request = gson.fromJson(invocation.getArgument(0, String.class), JsonObject.class);
            String action = request.get("action").getAsString();
            actions.add(action);
            JsonObject response = new JsonObject();
            response.add("sequence", request.get("sequence"));
            response.addProperty("error", 0);
            if ("query".equals(action)) {
                response.add("params",
                        gson.fromJson(
                                "{\"switches\":[{\"outlet\":0,\"switch\":\"off\"},{\"outlet\":1,\"switch\":\"on\"}]}",
                                JsonObject.class));
            }
            manager.websocketMessage(gson.toJson(response));
            return null;
        }).when(listener).sendWebsocketMessage(anyString());
        MultiSwitch params = gson.fromJson("{\"switches\":[{\"outlet\":1,\"switch\":\"on\"}]}", MultiSwitch.class);
        manager.queueMessage(
                new SonoffCommandMessage("switches", "device", true, params).withRelayVerification().withRelayRetry());
        manager.run();
        runNextTask();
        assertEquals(List.of("update", "query"), actions);
        verify(state).updateState(argThat(value -> {
            var switches = value.getAsJsonObject("params").getAsJsonArray("switches");
            return switches.size() == 1 && switches.get(0).getAsJsonObject().get("outlet").getAsInt() == 1;
        }));
        verify(deviceListener).updateVerifiedRelay(state, 1);
    }

    @Test
    void duplicateTargetOutletIsUnverifiedAndNotRetried() {
        doAnswer(invocation -> {
            JsonObject request = gson.fromJson(invocation.getArgument(0, String.class), JsonObject.class);
            String action = request.get("action").getAsString();
            actions.add(action);
            JsonObject response = new JsonObject();
            response.add("sequence", request.get("sequence"));
            response.addProperty("error", 0);
            if ("query".equals(action)) {
                response.add("params",
                        gson.fromJson(
                                "{\"switches\":[{\"outlet\":1,\"switch\":\"on\"},{\"outlet\":1,\"switch\":\"off\"}]}",
                                JsonObject.class));
            }
            manager.websocketMessage(gson.toJson(response));
            return null;
        }).when(listener).sendWebsocketMessage(anyString());
        MultiSwitch params = gson.fromJson("{\"switches\":[{\"outlet\":1,\"switch\":\"on\"}]}", MultiSwitch.class);
        manager.queueMessage(
                new SonoffCommandMessage("switches", "device", true, params).withRelayVerification().withRelayRetry());
        manager.run();
        runNextTask();
        assertEquals(List.of("update", "query"), actions);
        verify(deviceListener).updateRelayVerification(1, "UNVERIFIED");
        verify(state, never()).updateState(any());
    }

    @Test
    void stopCancelsPendingQueryWithoutRetryOrStatePublication() {
        List<JsonObject> queries = new ArrayList<>();
        doAnswer(invocation -> {
            JsonObject request = gson.fromJson(invocation.getArgument(0, String.class), JsonObject.class);
            if ("query".equals(request.get("action").getAsString())) {
                queries.add(request);
            } else {
                JsonObject response = new JsonObject();
                response.add("sequence", request.get("sequence"));
                response.addProperty("error", 0);
                manager.websocketMessage(gson.toJson(response));
            }
            return null;
        }).when(listener).sendWebsocketMessage(anyString());
        manager.queueMessage(command(true));
        manager.run();
        runNextTask();
        assertEquals(1, queries.size());
        manager.stop();
        JsonObject late = gson.fromJson("{\"error\":0,\"params\":{\"switch\":\"on\"}}", JsonObject.class);
        late.add("sequence", queries.get(0).get("sequence"));
        manager.websocketMessage(gson.toJson(late));
        verify(listener, times(2)).sendWebsocketMessage(anyString());
        verify(state, never()).updateState(any());
    }

    @Test
    void missingReceiptDoesNotQueryOrReplayWhenRetryDisabled() {
        manager.queueMessage(command(false));
        manager.run();
        runNextTask();
        verify(listener, times(1)).sendWebsocketMessage(anyString());
        verify(state, never()).updateState(any());
    }

    @Test
    void lanOnlyPollIsNotSentToCloudOrRetriedWithoutLan() {
        manager.queueMessage(new SonoffCommandMessage("switch", "device", true, new SingleSwitch()).withLanPoll());
        manager.run();
        verify(listener, never()).sendWebsocketMessage(anyString());
        verify(listener, never()).sendLanMessage(anyString(), anyString());
        assertTrue(tasks.isEmpty());
    }

    @Test
    void lanOnlyPollWithoutDeviceAddressDoesNotFallBackToCloud() {
        manager.isConnected(true, true);
        when(listener.getState("device")).thenReturn(state);
        when(state.getDeviceKey()).thenReturn("test-key");
        when(state.getIpAddress()).thenReturn(new StringType(""));
        manager.queueMessage(new SonoffCommandMessage("switch", "device", true, new SingleSwitch()).withLanPoll());
        manager.run();
        verify(listener, never()).sendWebsocketMessage(anyString());
        verify(listener, never()).sendLanMessage(anyString(), anyString());
        assertTrue(tasks.isEmpty());
    }

    @Test
    void lanOnlyPollWithDeviceAddressUsesLanWithoutRetryTimer() {
        manager.isConnected(true, true);
        when(listener.getState("device")).thenReturn(state);
        when(state.getDeviceKey()).thenReturn("test-key");
        when(state.getIpAddress()).thenReturn(new StringType("192.0.2.1"));
        manager.queueMessage(new SonoffCommandMessage("switch", "device", true, new SingleSwitch()).withLanPoll());
        manager.run();
        verify(listener).sendLanMessage(eq("http://192.0.2.1:8081/zeroconf/switch"), anyString());
        verify(listener, never()).sendWebsocketMessage(anyString());
        assertTrue(tasks.isEmpty());
    }

    @Test
    void ordinaryCommandStillUsesCloudWhenLanUnavailable() {
        SingleSwitch params = new SingleSwitch();
        params.setSwitch("on");
        manager.queueMessage(new SonoffCommandMessage("switch", "device", true, params));
        manager.run();
        verify(listener).sendWebsocketMessage(anyString());
        verify(listener, never()).sendLanMessage(anyString(), anyString());
    }

    @Test
    void fullQueueReportsRejectedRelayAsUnverified() {
        for (int i = 0; i < 100; i++) {
            manager.queueMessage(new SonoffCommandMessage());
        }
        manager.queueMessage(command(false));
        verify(deviceListener).updateRelayVerification(0, "UNVERIFIED");
        verify(deviceListener, never()).updateRelayVerification(0, "PENDING");
        manager.run();
        verify(listener).sendApiMessage("");
        verify(listener, never()).sendWebsocketMessage(anyString());
    }

    @Test
    void stoppingQueuedRelayReportsUnverified() {
        manager.queueMessage(command(false));
        manager.stop();
        var order = inOrder(deviceListener);
        order.verify(deviceListener).updateRelayVerification(0, "PENDING");
        order.verify(deviceListener).updateRelayVerification(0, "UNVERIFIED");
    }

    @Test
    void stopWhileDeviceEventIsRunningDoesNotSendCommand() throws Exception {
        ScheduledExecutorService realScheduler = Executors.newSingleThreadScheduledExecutor();
        CountDownLatch pendingEntered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch stopped = new CountDownLatch(1);
        SonoffCommunicationManager concurrent = new SonoffCommunicationManager(listener, gson, realScheduler);
        doAnswer(invocation -> {
            String status = invocation.getArgument(1);
            if ("PENDING".equals(status)) {
                pendingEntered.countDown();
                assertTrue(release.await(5, TimeUnit.SECONDS));
            } else if ("UNVERIFIED".equals(status)) {
                stopped.countDown();
            }
            return null;
        }).when(deviceListener).updateRelayVerification(anyInt(), anyString());
        try {
            concurrent.start("cloud");
            concurrent.isConnected(false, true);
            concurrent.queueMessage(command(false));
            assertTrue(pendingEntered.await(5, TimeUnit.SECONDS));
            concurrent.stop();
            release.countDown();
            assertTrue(stopped.await(5, TimeUnit.SECONDS));
            concurrent.run();
            verify(listener, never()).sendWebsocketMessage(anyString());
        } finally {
            release.countDown();
            concurrent.stop();
            realScheduler.shutdownNow();
        }
    }

    @Test
    void overloadedDeviceDiscardsQueuedCommandsAndCancelsDelayedLegacyRetry() {
        List<Runnable> dispatches = new ArrayList<>();
        ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
        doAnswer(invocation -> {
            dispatches.add(invocation.getArgument(0));
            return null;
        }).when(scheduler).execute(any(Runnable.class));
        doAnswer(invocation -> {
            tasks.add(new ScheduledTask(invocation.getArgument(1), invocation.getArgument(0)));
            return mock(ScheduledFuture.class);
        }).when(scheduler).schedule(any(Runnable.class), anyLong(), any());
        SonoffCommunicationManager overloaded = new SonoffCommunicationManager(listener, gson, scheduler);
        overloaded.start("cloud");
        overloaded.isConnected(false, true);
        SingleSwitch legacyParams = new SingleSwitch();
        legacyParams.setSwitch("on");
        overloaded.queueMessage(new SonoffCommandMessage("switch", "device", true, legacyParams));
        dispatches.remove(0).run();
        overloaded.run();
        dispatches.remove(0).run();
        verify(listener, times(1)).sendWebsocketMessage(anyString());

        // Expire the original receipt and let the legacy retry become scheduled.
        runNextTask();
        dispatches.remove(0).run();
        for (int i = 0; i < 101; i++) {
            overloaded.queueMessage(command(false));
        }
        dispatches.remove(0).run();
        verify(deviceListener, atLeastOnce()).updateRelayVerification(0, "UNVERIFIED");

        // A scheduled retry and discarded commands must not send after overload.
        runNextTask();
        while (!dispatches.isEmpty()) {
            dispatches.remove(0).run();
        }
        overloaded.run();
        while (!dispatches.isEmpty()) {
            dispatches.remove(0).run();
        }
        verify(listener, times(1)).sendWebsocketMessage(anyString());
    }

    @Test
    void delayedVerificationFromOldSessionDoesNotSendAfterRestart() {
        respond(0, "on");
        manager.queueMessage(command(true));
        manager.run();
        assertEquals(List.of("update"), actions);
        manager.stop();
        manager.start("cloud");
        manager.isConnected(false, true);
        runNextTask();
        assertEquals(List.of("update"), actions);
        verify(deviceListener).updateRelayVerification(0, "UNVERIFIED");
        verify(state, never()).updateState(any());
    }

    @Test
    void disconnectDiscardsQueuedLegacyAndRelayCommandsButAcceptsNewCommand() {
        SingleSwitch legacyParams = new SingleSwitch();
        legacyParams.setSwitch("on");
        manager.queueMessage(new SonoffCommandMessage("switch", "device", true, legacyParams));
        manager.queueMessage(command(false));
        manager.stopRunning();
        manager.startRunning();
        manager.run();
        manager.run();
        verify(listener, never()).sendWebsocketMessage(anyString());
        verify(deviceListener).updateRelayVerification(0, "UNVERIFIED");

        when(listener.getState("device")).thenReturn(state);
        respond(0, "on");
        manager.queueMessage(command(false));
        manager.run();
        runNextTask();
        assertEquals(List.of("update", "query"), actions);
        verify(deviceListener).updateRelayVerification(0, "VERIFIED");
    }

    @Test
    void retirementWaitsForInFlightSendBeforeClosingAndReinitializing() throws Exception {
        ScheduledExecutorService realScheduler = Executors.newScheduledThreadPool(2);
        CountDownLatch sendEntered = new CountDownLatch(1);
        CountDownLatch queued = new CountDownLatch(1);
        CountDownLatch releaseSend = new CountDownLatch(1);
        CountDownLatch sendReturned = new CountDownLatch(1);
        CountDownLatch closed = new CountDownLatch(1);
        CountDownLatch initialized = new CountDownLatch(1);
        SonoffCommunicationManager concurrent = new SonoffCommunicationManager(listener, gson, realScheduler);
        doAnswer(invocation -> {
            if ("PENDING".equals(invocation.getArgument(1))) {
                queued.countDown();
            }
            return null;
        }).when(deviceListener).updateRelayVerification(anyInt(), anyString());
        doAnswer(invocation -> {
            sendEntered.countDown();
            assertTrue(releaseSend.await(5, TimeUnit.SECONDS));
            sendReturned.countDown();
            return null;
        }).when(listener).sendWebsocketMessage(anyString());
        try {
            concurrent.start("cloud");
            concurrent.isConnected(false, true);
            concurrent.queueMessage(command(false));
            assertTrue(queued.await(5, TimeUnit.SECONDS));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (sendEntered.getCount() != 0 && System.nanoTime() < deadline) {
                concurrent.run();
                sendEntered.await(10, TimeUnit.MILLISECONDS);
            }
            assertEquals(0, sendEntered.getCount());
            concurrent.stop(() -> {
                assertEquals(0, sendReturned.getCount());
                closed.countDown();
            });
            concurrent.afterRetirement(() -> {
                assertEquals(0, closed.getCount());
                initialized.countDown();
            });
            assertEquals(1, closed.getCount());
            assertEquals(1, initialized.getCount());
            releaseSend.countDown();
            assertTrue(closed.await(5, TimeUnit.SECONDS));
            assertTrue(initialized.await(5, TimeUnit.SECONDS));
        } finally {
            releaseSend.countDown();
            concurrent.stop();
            realScheduler.shutdownNow();
        }
    }
}
