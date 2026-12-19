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

import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.openhab.binding.sonoff.internal.SonoffTrvzbSetting;
import org.openhab.binding.sonoff.internal.dto.commands.AbstractCommand;
import org.openhab.binding.sonoff.internal.handler.SonoffDeviceListener;
import org.openhab.binding.sonoff.internal.handler.SonoffDeviceState;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

/**
 * Exercises cloud read-back for TRVZB settings through the communication queue.
 *
 * @author Adrian Czabanowski - Initial contribution
 */
@NonNullByDefault
class SettingVerificationTest {
    private static final String DEVICE_ID = "test-valve";

    private final Gson gson = new Gson();
    private final SonoffCommunicationManagerListener transport = mock(SonoffCommunicationManagerListener.class);
    private final SonoffDeviceListener deviceListener = mock(SonoffDeviceListener.class);
    private SonoffDeviceState state = deviceState(7049, "TRV-ZBT");
    private final List<String> actions = new ArrayList<>();
    private final List<ScheduledTask> tasks = new ArrayList<>();
    private SonoffCommunicationManager manager;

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
        when(transport.getState(DEVICE_ID)).thenReturn(state);
        when(transport.getListener(DEVICE_ID)).thenReturn(deviceListener);
        manager = new SonoffCommunicationManager(transport, gson, scheduler);
        manager.start("cloud");
        manager.setApiKey("test-key");
        manager.isConnected(false, true);
        manager.setVerificationDelayMs(0);
    }

    @ParameterizedTest
    @ValueSource(strings = { "childLock", "smartTemControl" })
    void acceptedWriteQueriesAndPublishesOnlyTheRequestedBoolean(String parameter) {
        respond(0, """
                {"deviceid":"test-valve","params":{"childLock":true,"smartTemControl":true,"temperature":253}}
                """);
        submit(parameter);

        assertEquals(List.of("update"), actions);
        verify(state, never()).updateState(any());
        runScheduledTasks();

        assertEquals(List.of("update", "query"), actions);
        assertReported(parameter, true);
    }

    @Test
    void lostReceiptsUseExistingWriteRetriesThenQueryOnce() {
        respond(null, """
                {"deviceid":"test-valve","params":{"childLock":true}}
                """);
        submit("childLock");

        assertEquals(List.of("update"), actions);
        verify(state, never()).updateState(any());
        runScheduledTasks();

        assertEquals(List.of("update", "update", "update", "query"), actions);
        assertReported("childLock", true);
    }

    @Test
    void nativeBooleanMismatchPublishesObservedValueWithoutRepeatingWrite() {
        respond(0, """
                {"deviceid":"test-valve","params":{"smartTemControl":false,"childLock":true}}
                """);
        submit("smartTemControl");
        runScheduledTasks();

        assertEquals(List.of("update", "query"), actions);
        assertReported("smartTemControl", false);
    }

    @ParameterizedTest
    @ValueSource(strings = { "{\"deviceid\":\"test-valve\",\"params\":{\"smartTemControl\":true}}",
            "{\"deviceid\":\"test-valve\",\"params\":{\"childLock\":\"true\"}}",
            "{\"deviceid\":\"test-valve\",\"params\":{\"childLock\":null}}",
            "{\"deviceid\":null,\"params\":{\"childLock\":true}}",
            "{\"deviceid\":\"another-valve\",\"params\":{\"childLock\":true}}" })
    void missingWronglyTypedOrMismatchedReadBackDoesNotPublish(String response) {
        respond(0, response);
        submit("childLock");
        runScheduledTasks();

        assertEquals(List.of("update", "query"), actions);
        verify(state, never()).updateState(any());
        verifyNoInteractions(deviceListener);
    }

    @Test
    void explicitReceiptRejectionDoesNotQueryOrPublish() {
        respond(400, """
                {"deviceid":"test-valve","params":{"childLock":true}}
                """);
        submit("childLock");
        runScheduledTasks();

        assertEquals(List.of("update"), actions);
        verify(state, never()).updateState(any());
        verifyNoInteractions(deviceListener);
    }

    @ParameterizedTest
    @CsvSource({ "0, 0", "90, \"90\"", "180, 180", "270, \"270\"" })
    void acceptedOrientationNormalizesIntegerOrStringAndPublishesOnlyDirection(int angle, String rawAngle) {
        respond(0, """
                {"deviceid":"test-valve","params":{"direction":%s,"smartTemControl":false,"temperature":253}}
                """.formatted(rawAngle));
        submit("direction", new JsonPrimitive(Integer.toString(angle)));

        assertEquals(List.of("update"), actions);
        verify(state, never()).updateState(any());
        runScheduledTasks();

        assertEquals(List.of("update", "query"), actions);
        assertReported("direction", new JsonPrimitive(Integer.toString(angle)));
    }

    @Test
    void exhaustedOrientationRetriesReadBackObservedAngleWithoutRepeatingWrite() {
        respond(null, """
                {"deviceid":"test-valve","params":{"direction":270,"childLock":false}}
                """);
        submit("direction", new JsonPrimitive("90"));

        assertEquals(List.of("update"), actions);
        verify(state, never()).updateState(any());
        runScheduledTasks();

        assertEquals(List.of("update", "update", "update", "query"), actions);
        assertReported("direction", new JsonPrimitive("270"));
    }

    @ParameterizedTest
    @ValueSource(strings = { "45", "360", "90.0", "9e1", "\"090\"", "\"90.0\"", "true", "null" })
    void invalidOrientationReportDoesNotPublish(String invalidAngle) {
        respond(0, """
                {"deviceid":"test-valve","params":{"direction":%s}}
                """.formatted(invalidAngle));
        assertOrientationReadBackDoesNotPublish();
    }

    @Test
    void orientationReportFromAnotherDeviceDoesNotPublish() {
        respond(0, """
                {"deviceid":"another-valve","params":{"direction":"90"}}
                """);
        assertOrientationReadBackDoesNotPublish();
    }

    @ParameterizedTest
    @CsvSource({ "windowSwitch, true, false, false", "tempCorrection, -6, \"-5\", -5",
            "ecoTargetTemp, 55, \"+0053\", 53", "openPercent, 0, 0, 0", "closePercent, 100, \"100\", 100" })
    void acceptedWriteReadsBackOnlyTheRequestedNewSetting(String parameter, String requested, String reported,
            String normalized) {
        respond(0, """
                {"deviceid":"test-valve","params":{"%s":%s,"direction":90,"temperature":253}}
                """.formatted(parameter, reported));
        submit(parameter, primitive(requested));
        assertEquals(List.of("update"), actions);
        verify(state, never()).updateState(any());

        runScheduledTasks();

        assertEquals(List.of("update", "query"), actions);
        assertReported(parameter, primitive(normalized));
    }

    @ParameterizedTest
    @CsvSource({ "windowSwitch, true, \"true\"", "tempCorrection, -6, -101", "tempCorrection, -6, -6.0",
            "ecoTargetTemp, 50, 49", "ecoTargetTemp, 50, 151", "openPercent, 0, -1", "closePercent, 100, 101",
            "closePercent, 100, true", "closePercent, 100, \" 100\"" })
    void invalidNewSettingReportDoesNotPublish(String parameter, String requested, String invalid) {
        respond(0, """
                {"deviceid":"test-valve","params":{"%s":%s,"direction":90}}
                """.formatted(parameter, invalid));
        submit(parameter, primitive(requested));
        runScheduledTasks();

        assertEquals(List.of("update", "query"), actions);
        verify(state, never()).updateState(any());
        verifyNoInteractions(deviceListener);
    }

    @Test
    void exhaustedNumericSettingRetriesStillReadBackTheObservedValue() {
        respond(null, """
                {"deviceid":"test-valve","params":{"openPercent":"42","closePercent":100}}
                """);
        submit("openPercent", new JsonPrimitive(50));
        runScheduledTasks();

        assertEquals(List.of("update", "update", "update", "query"), actions);
        assertReported("openPercent", new JsonPrimitive(42));
    }

    @ParameterizedTest
    @CsvSource({ "ecoTargetTemp, 315, \"345\", 345", "tempCorrection, -13, \"-69\", -69",
            "direction, \"90\", 0, \"0\"" })
    void verifiesGen1SettingsUsingGen1RangesAndPublishesOnlyTheRequestedField(String parameter, String requested,
            String reported, String normalized) {
        useGen1DeviceState();
        respond(0, """
                {"deviceid":"test-valve","params":{"%s":%s,"windowSwitch":true,"temperature":253}}
                """.formatted(parameter, reported));
        submit(parameter, primitive(requested), false);
        assertEquals(List.of("update"), actions);
        verify(state, never()).updateState(any());

        runScheduledTasks();

        assertEquals(List.of("update", "query"), actions);
        assertReported(parameter, primitive(normalized));
    }

    @ParameterizedTest
    @ValueSource(strings = { "{\"deviceid\":\"test-valve\",\"params\":{\"direction\":180}}",
            "{\"deviceid\":\"another-valve\",\"params\":{\"direction\":90}}",
            "{\"deviceid\":\"test-valve\",\"params\":{\"childLock\":true}}" })
    void invalidOrUnrelatedGen1OrientationReadBackDoesNotUpdateTheCache(String response) {
        useGen1DeviceState();
        respond(0, response);
        submit("direction", new JsonPrimitive("90"), false);
        runScheduledTasks();

        assertEquals(List.of("update", "query"), actions);
        verify(state, never()).updateState(any());
        verifyNoInteractions(deviceListener);
    }

    @Test
    void gen1ReadBackCannotPublishIntoAGen2DeviceState() {
        respond(0, """
                {"deviceid":"test-valve","params":{"direction":"90"}}
                """);
        submit("direction", new JsonPrimitive("90"), false);
        runScheduledTasks();

        assertEquals(List.of("update", "query"), actions);
        verify(state, never()).updateState(any());
        verifyNoInteractions(deviceListener);
    }

    private void useGen1DeviceState() {
        state = deviceState(7017, "TRVZB");
        when(transport.getState(DEVICE_ID)).thenReturn(state);
    }

    private void assertOrientationReadBackDoesNotPublish() {
        submit("direction", new JsonPrimitive("90"));
        runScheduledTasks();

        assertEquals(List.of("update", "query"), actions);
        verify(state, never()).updateState(any());
        verifyNoInteractions(deviceListener);
    }

    private void submit(String parameter) {
        submit(parameter, new JsonPrimitive(true));
    }

    private void submit(String parameter, JsonPrimitive requested) {
        submit(parameter, requested, true);
    }

    private void submit(String parameter, JsonPrimitive requested, boolean secondGeneration) {
        JsonObject params = new JsonObject();
        params.add(parameter, requested);
        var command = new SonoffCommandMessage(parameter, DEVICE_ID, false, new AbstractCommand<JsonObject>() {
            @Override
            public JsonObject getCommand() {
                return params;
            }
        }).withSettingVerification(requireNonNull(SonoffTrvzbSetting.forParameter(parameter)), secondGeneration);
        manager.queueMessage(command);
        manager.run();
    }

    private void respond(@Nullable Integer receiptError, String queryResponse) {
        doAnswer(invocation -> {
            JsonObject request = json(invocation.getArgument(0, String.class));
            String action = request.get("action").getAsString();
            actions.add(action);
            boolean query = "query".equals(action);
            if (query || receiptError != null) {
                JsonObject reply = query ? json(queryResponse) : new JsonObject();
                reply.add("sequence", request.get("sequence"));
                reply.addProperty("error", query || receiptError == null ? 0 : receiptError);
                manager.websocketMessage(reply.toString());
            }
            return null;
        }).when(transport).sendWebsocketMessage(anyString());
    }

    private void assertReported(String parameter, boolean value) {
        assertReported(parameter, new JsonPrimitive(value));
    }

    private void assertReported(String parameter, JsonPrimitive value) {
        ArgumentCaptor<JsonObject> report = ArgumentCaptor.forClass(JsonObject.class);
        verify(state).updateState(report.capture());
        JsonObject expected = new JsonObject();
        expected.add(parameter, value);
        assertEquals(expected, report.getValue().getAsJsonObject("params"));
        verify(deviceListener).updateVerifiedSetting(state, parameter);
    }

    private void runScheduledTasks() {
        for (int i = 0; i < 10 && !tasks.isEmpty(); i++) {
            ScheduledTask next = tasks.stream().min(Comparator.comparingLong(ScheduledTask::delay)).orElseThrow();
            tasks.remove(next);
            next.callback().run();
        }
        assertTrue(tasks.isEmpty(), "The verification must finish after one query");
    }

    private static JsonObject json(String value) {
        return JsonParser.parseString(value).getAsJsonObject();
    }

    private static SonoffDeviceState deviceState(int uiid, String model) {
        return spy(new SonoffDeviceState(json("""
                {"deviceid":"test-valve","devicekey":"unused","name":"Test valve","brandName":"SONOFF",
                 "productModel":"%s","extra":{"uiid":%d},"online":true,"params":{"direction":"0"}}
                """.formatted(model, uiid))));
    }

    private static JsonPrimitive primitive(String value) {
        return JsonParser.parseString(value).getAsJsonPrimitive();
    }

    private record ScheduledTask(long delay, Runnable callback) {
    }
}
