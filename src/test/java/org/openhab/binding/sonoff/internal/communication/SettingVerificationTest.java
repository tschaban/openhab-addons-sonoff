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
import static org.openhab.binding.sonoff.internal.SonoffThermostatModel.*;

import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.function.Consumer;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.openhab.binding.sonoff.internal.SonoffThermostatModel;
import org.openhab.binding.sonoff.internal.SonoffTrvzbSetting;
import org.openhab.binding.sonoff.internal.dto.commands.AbstractCommand;
import org.openhab.binding.sonoff.internal.handler.SonoffAccountHandler;
import org.openhab.binding.sonoff.internal.handler.SonoffDeviceListener;
import org.openhab.binding.sonoff.internal.handler.SonoffDeviceState;
import org.openhab.binding.sonoff.internal.handler.SonoffTrvzbHandler;
import org.openhab.core.library.types.DecimalType;
import org.openhab.core.library.types.OnOffType;
import org.openhab.core.library.types.StringType;
import org.openhab.core.thing.ChannelUID;
import org.openhab.core.thing.Thing;
import org.openhab.core.thing.ThingTypeUID;
import org.openhab.core.thing.ThingUID;
import org.openhab.core.thing.binding.ThingHandlerCallback;
import org.openhab.core.thing.binding.builder.ChannelBuilder;
import org.openhab.core.thing.binding.builder.ThingBuilder;
import org.openhab.core.types.RefreshType;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

/**
 * Exercises cloud read-back for Sonoff thermostat settings through the communication queue.
 *
 * @author tschaban/SmartnyDom - Initial contribution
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
            "openPercent, 42, \"85\", 85" })
    void verifiesGen1SettingsUsingGen1RangesAndPublishesOnlyTheRequestedField(String parameter, String requested,
            String reported, String normalized) {
        useGen1DeviceState();
        respond(0, """
                {"deviceid":"test-valve","params":{"%s":%s,"windowSwitch":true,"temperature":253}}
                """.formatted(parameter, reported));
        submit(parameter, primitive(requested), TRVZB);
        assertEquals(List.of("update"), actions);
        verify(state, never()).updateState(any());

        runScheduledTasks();

        assertEquals(List.of("update", "query"), actions);
        assertReported(parameter, primitive(normalized));
    }

    @ParameterizedTest
    @ValueSource(strings = { "{\"deviceid\":\"test-valve\",\"params\":{\"openPercent\":101}}",
            "{\"deviceid\":\"another-valve\",\"params\":{\"openPercent\":90}}",
            "{\"deviceid\":\"test-valve\",\"params\":{\"closePercent\":90}}" })
    void invalidOrUnrelatedGen1ValveLimitReadBackDoesNotUpdateTheCache(String response) {
        useGen1DeviceState();
        respond(0, response);
        submit("openPercent", new JsonPrimitive(42), TRVZB);
        runScheduledTasks();

        assertEquals(List.of("update", "query"), actions);
        verify(state, never()).updateState(any());
        verifyNoInteractions(deviceListener);
    }

    @Test
    void gen1ReadBackCannotPublishIntoAGen2DeviceState() {
        respond(0, """
                {"deviceid":"test-valve","params":{"openPercent":"90"}}
                """);
        submit("openPercent", new JsonPrimitive(42), TRVZB);
        runScheduledTasks();

        assertEquals(List.of("update", "query"), actions);
        verify(state, never()).updateState(any());
        verifyNoInteractions(deviceListener);
    }

    @Test
    void gen1OrientationCannotRequestReadBack() {
        SonoffCommandMessage message = settingCommand("direction", new JsonPrimitive("90"), TRVZB);
        assertFalse(message.isSettingVerification());
    }

    @ParameterizedTest
    @CsvSource({ "childLock, true, true", "windowSwitch, true, false", "ecoTargetTemp, 55, 60",
            "tempCorrection, 6, 8" })
    void thermostatCoreReadBackPublishesOnlyTheRequestedSupportedSetting(String parameter, String requested,
            String reported) {
        useDeviceState(7050, "TP-WGZBA");
        respond(0, """
                {"deviceid":"test-valve","params":{"%s":%s,"remoteTemperature":1990,"dryContactOutput":true}}
                """.formatted(parameter, reported));
        submit(parameter, primitive(requested), THERMOSTAT_CORE);
        assertEquals(List.of("update"), actions);
        verify(state, never()).updateState(any());

        runScheduledTasks();

        assertEquals(List.of("update", "query"), actions);
        assertReported(parameter, primitive(reported));
    }

    @ParameterizedTest
    @CsvSource({ "7050, TP-WGZBA, TRV_ZBT", "7049, TRV-ZBT, THERMOSTAT_CORE", "7017, TRVZB, THERMOSTAT_CORE" })
    void thermostatCoreAndTrvReadBackDoNotCrossDeviceModels(int uiid, String model,
            SonoffThermostatModel requestModel) {
        useDeviceState(uiid, model);
        respond(0, """
                {"deviceid":"test-valve","params":{"childLock":true}}
                """);
        submit("childLock", new JsonPrimitive(true), requestModel);
        runScheduledTasks();

        assertEquals(List.of("update", "query"), actions);
        verify(state, never()).updateState(any());
        verifyNoInteractions(deviceListener);
    }

    @ParameterizedTest
    @CsvSource({ "smartTemControl, true", "direction, \"90\"", "openPercent, 42", "closePercent, 42" })
    void thermostatCoreDoesNotAttachReadBackForTrvOnlySettings(String parameter, String requested) {
        assertFalse(settingCommand(parameter, primitive(requested), THERMOSTAT_CORE).isSettingVerification());
    }

    @ParameterizedTest
    @CsvSource({ "true, false", "true, true", "false, true" })
    void coreRadarGroupQueriesOnceAndAppliesCompleteActualGroupBeforeCompleting(boolean receiptArrives,
            boolean reportedEnabled) {
        useDeviceState(7050, "TP-WGZBA");
        JsonObject desired = json("""
                {"radarSetting":{"enabled":false,"sensitivity":"mid","disturbEnable":true,
                                 "startTime":"0","endTime":"60","vendorLevel":7}}
                """);
        JsonObject actual = json("""
                {"radarSetting":{"enabled":%s,"sensitivity":"mid","disturbEnable":true,
                                 "startTime":"0","endTime":"60","vendorLevel":7,"extraVendorFlag":true}}
                """.formatted(reportedEnabled));
        respond(receiptArrives ? 0 : null, """
                {"deviceid":"test-valve","params":{
                    "radarSetting":%s,"screenSetting":{"runBr":8},"temControlMinValue":-20,"remoteTemperature":1990}}
                """.formatted(actual.get("radarSetting")));
        List<Boolean> completion = new ArrayList<>();
        submitCoreGroup("radarSetting", desired, success -> {
            completion.add(success);
            assertCoreGroupReport("radarSetting", actual);
        });

        assertEquals(List.of("update"), actions);
        assertTrue(completion.isEmpty());
        verify(state, never()).updateState(any());
        runScheduledTasks();

        assertEquals(List.of("update", "query"), actions);
        assertEquals(List.of(true), completion);
    }

    @Test
    void coreHysteresisReadBackIncludesBothThresholdsAndNoOtherSettings() {
        useDeviceState(7050, "TP-WGZBA");
        JsonObject desired = json("""
                {"temControlMinValue":-20,"temControlMaxValue":20}
                """);
        respond(0, """
                {"deviceid":"test-valve","params":{"temControlMinValue":-20,"temControlMaxValue":18,
                                                  "temControl":true,"radarSetting":{"enabled":true}}}
                """);
        List<Boolean> completion = new ArrayList<>();
        submitCoreGroup("temControlThresholds", desired, completion::add);
        runScheduledTasks();

        assertEquals(List.of("update", "query"), actions);
        assertEquals(List.of(true), completion);
        assertCoreGroupReport("temControlThresholds", json("""
                {"temControlMinValue":-20,"temControlMaxValue":18}
                """));
    }

    @ParameterizedTest
    @ValueSource(strings = { "{\"deviceid\":\"test-valve\",\"params\":{\"temControlMinValue\":-20}}",
            "{\"deviceid\":\"test-valve\",\"params\":{\"temControlMinValue\":-20,\"temControlMaxValue\":\"20\"}}",
            "{\"deviceid\":\"other-valve\",\"params\":{\"temControlMinValue\":-20,\"temControlMaxValue\":20}}" })
    void unusableCoreGroupReadBackCompletesWithoutPublishing(String response) {
        useDeviceState(7050, "TP-WGZBA");
        respond(0, response);
        List<Boolean> completion = new ArrayList<>();
        submitCoreGroup("temControlThresholds", json("""
                {"temControlMinValue":-20,"temControlMaxValue":20}
                """), completion::add);
        runScheduledTasks();

        assertEquals(List.of("update", "query"), actions);
        assertEquals(List.of(false), completion);
        verify(state, never()).updateState(any());
        verifyNoInteractions(deviceListener);
    }

    @Test
    void rejectedCoreGroupReceiptDoesNotQueryOrPublish() {
        useDeviceState(7050, "TP-WGZBA");
        respond(400, """
                {"deviceid":"test-valve","params":{"temControlMinValue":-20,"temControlMaxValue":20}}
                """);
        List<Boolean> completion = new ArrayList<>();
        submitCoreGroup("temControlThresholds", json("""
                {"temControlMinValue":-20,"temControlMaxValue":20}
                """), completion::add);
        runScheduledTasks();

        assertEquals(List.of("update"), actions);
        assertEquals(List.of(false), completion);
        verify(state, never()).updateState(any());
        verifyNoInteractions(deviceListener);
    }

    @Test
    void coreScreenReadBackCannotApplyToAnotherThermostatModel() {
        // The default fixture is a 7049 valve, not a Core.
        JsonObject expected = json("""
                {"screenSetting":{"standByBr":1,"runBr":8,"disturbBr":0,"disturbEnable":false,
                                  "startTime":"0","endTime":"60"}}
                """);
        respond(0, """
                {"deviceid":"test-valve","params":%s}
                """.formatted(expected));
        List<Boolean> completion = new ArrayList<>();
        submitCoreGroup("screenSetting", expected, completion::add);
        runScheduledTasks();

        assertEquals(List.of("update", "query"), actions);
        assertEquals(List.of(false), completion);
        verify(state, never()).updateState(any());
        verifyNoInteractions(deviceListener);
    }

    @Test
    void queuedRadarEditUsesTheActualReadBackGroupAfterAMismatch() {
        useDeviceState(7050, "TP-WGZBA");
        state.updateState(json("""
                {"params":{"radarSetting":{"enabled":true,"sensitivity":"mid","disturbEnable":false,
                                           "startTime":"0","endTime":"60","vendorLevel":7}}}
                """));
        SonoffAccountHandler account = mock(SonoffAccountHandler.class);
        when(account.getMode()).thenReturn("cloud");
        when(account.getState(DEVICE_ID)).thenReturn(state);
        var thing = ThingBuilder.create(new ThingTypeUID("sonoff", "7050"), "test").build();
        var handler = new AttachedCoreHandler(thing, account);
        handler.setCallback(mock(ThingHandlerCallback.class));

        handler.handleCommand(new ChannelUID(thing.getUID(), "radarEnabled"), OnOffType.OFF);
        handler.handleCommand(new ChannelUID(thing.getUID(), "radarSensitivity"), new StringType("low"));
        ArgumentCaptor<SonoffCommandMessage> messages = ArgumentCaptor.forClass(SonoffCommandMessage.class);
        verify(account).queueMessage(messages.capture());
        SonoffCommandMessage first = messages.getValue();
        var firstParams = requireNonNull(first.getParams());
        assertEquals(json("""
                {"radarSetting":{"enabled":false,"sensitivity":"mid","disturbEnable":false,
                                 "startTime":"0","endTime":"60","vendorLevel":7}}
                """), json(gson.toJson(firstParams.getCommand())));

        state.updateState(json("""
                {"params":{"radarSetting":{"enabled":true,"sensitivity":"mid","disturbEnable":false,
                                           "startTime":"120","endTime":"60","vendorLevel":8}}}
                """));
        handler.updateVerifiedSetting(state, "radarSetting");
        first.completeCoreSettingVerification(true);

        var secondCaptor = ArgumentCaptor.forClass(SonoffCommandMessage.class);
        verify(account, times(2)).queueMessage(secondCaptor.capture());
        SonoffCommandMessage second = secondCaptor.getValue();
        assertEquals("radarSetting", second.getCommand());
        var secondParams = requireNonNull(second.getParams());
        assertEquals(json("""
                {"radarSetting":{"enabled":true,"sensitivity":"low","disturbEnable":false,
                                 "startTime":"120","endTime":"60","vendorLevel":8}}
                """), json(gson.toJson(secondParams.getCommand())));
    }

    @ParameterizedTest
    @CsvSource({ "0, -10, -1.0", "0, -16, -1.6", "400, -10, -2.0" })
    void coreHysteresisShowsTheRequestedValueUntilCloudVerificationEnds(int receiptError, int reportedTenths,
            String finalValue) {
        useDeviceState(7050, "TP-WGZBA");
        state.updateState(json("""
                {"params":{"temControlMinValue":-20,"temControlMaxValue":20}}
                """));
        SonoffAccountHandler account = mock(SonoffAccountHandler.class);
        when(account.getMode()).thenReturn("cloud");
        when(account.getState(DEVICE_ID)).thenReturn(state);
        doAnswer(invocation -> {
            manager.queueMessage(invocation.getArgument(0, SonoffCommandMessage.class));
            return null;
        }).when(account).queueMessage(any(SonoffCommandMessage.class));

        var thingType = new ThingTypeUID("sonoff", "7050");
        var thingId = new ThingUID(thingType, "test");
        var channel = new ChannelUID(thingId, "hysteresisLow");
        var thing = ThingBuilder.create(thingType, thingId)
                .withChannels(List.of(ChannelBuilder.create(channel, "Number").build())).build();
        var handler = new AttachedCoreHandler(thing, account);
        var callback = mock(ThingHandlerCallback.class);
        handler.setCallback(callback);
        when(transport.getListener(DEVICE_ID)).thenReturn(handler);
        respond(receiptError, """
                {"deviceid":"test-valve","params":{"temControlMinValue":%d,"temControlMaxValue":20}}
                """.formatted(reportedTenths));

        DecimalType requested = new DecimalType("-1.0");
        handler.handleCommand(channel, requested);
        verify(callback).stateUpdated(channel, requested);
        clearInvocations(callback);

        manager.run();
        runScheduledTasks();

        assertEquals(receiptError == 0 ? List.of("update", "query") : List.of("update"), actions);
        DecimalType expected = new DecimalType(finalValue);
        if (!expected.equals(requested)) {
            verify(callback, atLeastOnce()).stateUpdated(channel, expected);
        }
        clearInvocations(callback);
        handler.handleCommand(channel, RefreshType.REFRESH);
        verify(callback).stateUpdated(channel, expected);
    }

    private void useGen1DeviceState() {
        useDeviceState(7017, "TRVZB");
    }

    private void useDeviceState(int uiid, String model) {
        state = deviceState(uiid, model);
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
        submit(parameter, requested, TRV_ZBT);
    }

    private void submit(String parameter, JsonPrimitive requested, SonoffThermostatModel model) {
        manager.queueMessage(settingCommand(parameter, requested, model));
        manager.run();
    }

    private void submitCoreGroup(String parameter, JsonObject expected, Consumer<Boolean> completion) {
        var command = new SonoffCommandMessage(parameter, DEVICE_ID, false, new AbstractCommand<JsonObject>() {
            @Override
            public JsonObject getCommand() {
                return expected;
            }
        }).withCoreSettingVerification(expected, completion);
        manager.queueMessage(command);
        manager.run();
    }

    private static SonoffCommandMessage settingCommand(String parameter, JsonPrimitive requested,
            SonoffThermostatModel model) {
        JsonObject params = new JsonObject();
        params.add(parameter, requested);
        return new SonoffCommandMessage(parameter, DEVICE_ID, false, new AbstractCommand<JsonObject>() {
            @Override
            public JsonObject getCommand() {
                return params;
            }
        }).withSettingVerification(requireNonNull(SonoffTrvzbSetting.forParameter(parameter)), model);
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

    private void assertCoreGroupReport(String parameter, JsonObject expected) {
        ArgumentCaptor<JsonObject> report = ArgumentCaptor.forClass(JsonObject.class);
        var order = inOrder(state, deviceListener);
        order.verify(state).updateState(report.capture());
        order.verify(deviceListener).updateVerifiedSetting(state, parameter);
        assertEquals(expected, report.getValue().getAsJsonObject("params"));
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

    private static final class AttachedCoreHandler extends SonoffTrvzbHandler {
        AttachedCoreHandler(Thing thing, SonoffAccountHandler account) {
            super(thing, () -> ZoneOffset.UTC);
            this.account = account;
            deviceid = DEVICE_ID;
        }
    }
}
