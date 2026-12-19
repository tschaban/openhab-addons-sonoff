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
package org.openhab.binding.sonoff.internal.handler;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;
import java.util.stream.Stream;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.openhab.binding.sonoff.internal.communication.SonoffCommandMessage;
import org.openhab.core.library.types.DecimalType;
import org.openhab.core.library.types.OnOffType;
import org.openhab.core.library.types.QuantityType;
import org.openhab.core.library.types.StringType;
import org.openhab.core.library.unit.SIUnits;
import org.openhab.core.library.unit.Units;
import org.openhab.core.thing.ChannelUID;
import org.openhab.core.thing.Thing;
import org.openhab.core.thing.ThingTypeUID;
import org.openhab.core.thing.ThingUID;
import org.openhab.core.thing.binding.ThingHandlerCallback;
import org.openhab.core.thing.binding.builder.ChannelBuilder;
import org.openhab.core.thing.binding.builder.ThingBuilder;
import org.openhab.core.types.Command;
import org.openhab.core.types.RefreshType;
import org.openhab.core.types.State;
import org.openhab.core.types.UnDefType;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

/**
 * Verifies the SONOFF TRV-ZBT Gen2 command constraints and diagnostics.
 *
 * @author tschaban/SmartnyDom - Initial contribution
 */
@ExtendWith(MockitoExtension.class)
@NonNullByDefault
class SonoffTrvzbGen2HandlerTest {
    private static final String DEVICE_ID = "test-trv-gen2";
    private static final ThingTypeUID THING_TYPE = new ThingTypeUID("sonoff", "7049");
    private static final ThingUID THING_UID = new ThingUID(THING_TYPE, "test");
    private static final Gson GSON = new Gson();
    private static final ZoneId WARSAW = ZoneId.of("Europe/Warsaw");
    private static final Clock BOOST_CLOCK = Clock.fixed(Instant.parse("2026-07-01T10:00:00Z"), ZoneOffset.UTC);

    private final List<Runnable> settingExpirations = new ArrayList<>();

    @Mock
    private ThingHandlerCallback callback;
    @Mock
    private SonoffAccountHandler account;

    private SonoffTrvzbHandler handler;

    @BeforeEach
    void setUp() {
        var channelTypes = Map.ofEntries(Map.entry("temperature", "Number:Temperature"),
                Map.entry("targetTemperature", "Number:Temperature"), Map.entry("mode", "String"),
                Map.entry("manualTargetTemperature", "Number:Temperature"),
                Map.entry("frostProtectionTemperature", "Number:Temperature"),
                Map.entry("temperatureCorrection", "Number"), Map.entry("screenOrientation", "Number"),
                Map.entry("faultCodes", "String"), Map.entry("calibrationStatus", "Number"),
                Map.entry("lowBattery", "Switch"), Map.entry("windowAlert", "String"), Map.entry("childLock", "Switch"),
                Map.entry("adaptiveMode", "Switch"), Map.entry("windowDetection", "Switch"),
                Map.entry("valveOpeningSetting", "Number:Dimensionless"),
                Map.entry("valveClosingSetting", "Number:Dimensionless"));
        Thing thing = ThingBuilder.create(THING_TYPE, THING_UID).withChannels(channelTypes.entrySet().stream()
                .map(entry -> ChannelBuilder.create(channel(entry.getKey()), entry.getValue()).build()).toList())
                .build();
        handler = new SonoffTrvzbHandler(thing, () -> WARSAW, BOOST_CLOCK) {
            @Override
            ScheduledFuture<?> scheduleSettingExpiry(Runnable task, long timeoutSeconds) {
                settingExpirations.add(task);
                return mock(ScheduledFuture.class);
            }
        };
        handler.setCallback(callback);
        handler.deviceid = DEVICE_ID;
        handler.account = account;
    }

    @Test
    void publishesGen2TemperaturesAndDiagnosticsFromOneCloudReport() {
        when(account.getMode()).thenReturn("cloud");
        handler.updateDevice(device("""
                {"temperature":211,"curTargetTemp":160,"manTargetTemp":180,"ecoTargetTemp":50,
                 "workMode":"2","tempCorrection":"-2","calibState":1,
                 "lowBatteryStatus":"off","windowSwitchAlert":"end","direction":"270"}
                """));

        assertState("temperature", celsius(21.1));
        assertState("targetTemperature", celsius(16));
        assertState("manualTargetTemperature", celsius(18));
        assertState("frostProtectionTemperature", celsius(5));
        assertState("mode", new StringType("AUTO"));
        assertState("temperatureCorrection", new DecimalType("-0.2"));
        assertState("calibrationStatus", new DecimalType(1));
        assertState("lowBattery", OnOffType.OFF);
        assertState("windowAlert", new StringType("end"));
        assertState("screenOrientation", new DecimalType(270));
    }

    @Test
    void accumulatesPartialFaultReportsAndPublishesNoneOnlyWhenAllFlagsAreKnownClear() {
        when(account.getMode()).thenReturn("cloud");
        SonoffDeviceState state = device("""
                {"error1":false,"error2":false}
                """);
        handler.updateDevice(state);
        verify(callback, never()).stateUpdated(channel("faultCodes"), new StringType("NONE"));
        clearInvocations(callback);

        handler.updateDevice(state.updateState(json("""
                {"params":{"error2":true,"error3":true}}
                """)));
        assertState("faultCodes", new StringType("error2, error3"));
        clearInvocations(callback);

        handler.updateDevice(state.updateState(json("""
                {"params":{"error3":false,"error4":false,"error5":false,"error6":"false"}}
                """)));
        assertState("faultCodes", new StringType("error2"));
        clearInvocations(callback);

        handler.updateDevice(state.updateState(json("""
                {"params":{"error2":false}}
                """)));
        assertState("faultCodes", UnDefType.UNDEF);
        clearInvocations(callback);

        handler.updateDevice(state.updateState(json("""
                {"params":{"error6":false}}
                """)));
        assertState("faultCodes", new StringType("NONE"));
    }

    @ParameterizedTest
    @CsvSource({ "manualTargetTemperature, 5, manTargetTemp, 50", "manualTargetTemperature, 29.5, manTargetTemp, 295",
            "manualTargetTemperature, 30, manTargetTemp, 300", "frostProtectionTemperature, 5.5, ecoTargetTemp, 55",
            "frostProtectionTemperature, 15, ecoTargetTemp, 150", "temperatureCorrection, -10, tempCorrection, -100",
            "temperatureCorrection, 9.8, tempCorrection, 98", "temperatureCorrection, 10, tempCorrection, 100" })
    void encodesValidGen2TemperatureSettingsInIntegerTenths(String channelID, String requested, String wireKey,
            int rawValue) {
        Command command = "temperatureCorrection".equals(channelID) ? new DecimalType(requested)
                : celsius(Double.parseDouble(requested));
        SonoffCommandMessage message = assertWrite(channelID, command, wireKey, new JsonPrimitive(rawValue));
        assertEquals(!"manualTargetTemperature".equals(channelID), message.isSettingVerification());
    }

    @ParameterizedTest
    @CsvSource({ "0.5, 6", "-0.5, -6" })
    void roundsCorrectionFromPointFiveOnGen2TiesAwayFromZero(String requested, int rawValue) {
        SonoffCommandMessage message = assertWrite("temperatureCorrection", new DecimalType(requested),
                "tempCorrection", new JsonPrimitive(rawValue));
        assertTrue(message.isSettingVerification());
    }

    @ParameterizedTest
    @ValueSource(ints = { 0, 90, 180, 270 })
    void encodesEveryGen2OrientationAsAStringAndRequestsReadBack(int degrees) {
        SonoffCommandMessage message = assertWrite("screenOrientation", new DecimalType(degrees), "direction",
                new JsonPrimitive(Integer.toString(degrees)));
        assertTrue(message.isSettingVerification());
    }

    @ParameterizedTest
    @CsvSource({ "childLock, childLock", "adaptiveMode, smartTemControl", "windowDetection, windowSwitch" })
    void requestsReadBackForGen2BooleanSettings(String channelID, String parameter) {
        SonoffCommandMessage message = assertWrite(channelID, OnOffType.ON, parameter, new JsonPrimitive(true));
        assertTrue(message.isSettingVerification());
    }

    @ParameterizedTest
    @CsvSource({ "childLock, childLock, OFF", "smartTemControl, adaptiveMode, ON",
            "windowSwitch, windowDetection, OFF" })
    void publishesOnlyTheChannelThatWasReadBack(String parameter, String channelID, OnOffType reported) {
        SonoffDeviceState state = device("""
                {"childLock":false,"smartTemControl":true,"windowSwitch":false,"curTargetTemp":211}
                """);
        handler.updateVerifiedSetting(state, parameter);

        assertState(channelID, reported);
        verifyNoMoreInteractions(callback);
    }

    @Test
    void publishesOnlyTheOrientationChannelFromReadBack() {
        SonoffDeviceState state = device("""
                {"direction":"180","childLock":false,"smartTemControl":true,"curTargetTemp":211}
                """);
        handler.updateVerifiedSetting(state, "direction");

        assertState("screenOrientation", new DecimalType(180));
        verifyNoMoreInteractions(callback);
    }

    @ParameterizedTest
    @CsvSource({ "valveOpeningSetting, openPercent", "valveClosingSetting, closePercent" })
    void requestsReadBackForGen2ValveLimits(String channelID, String parameter) {
        SonoffCommandMessage message = assertWrite(channelID, new QuantityType<>(42, Units.PERCENT), parameter,
                new JsonPrimitive(42));
        assertTrue(message.isSettingVerification());
    }

    @ParameterizedTest
    @MethodSource("numericReadBackCases")
    void publishesOnlyTheNumericSettingChannelFromReadBack(String parameter, String channelID, State reported) {
        SonoffDeviceState state = device("""
                {"tempCorrection":-5,"ecoTargetTemp":53,"openPercent":42,"closePercent":100,"curTargetTemp":211}
                """);
        handler.updateVerifiedSetting(state, parameter);

        assertState(channelID, reported);
        verifyNoMoreInteractions(callback);
    }

    static Stream<Arguments> numericReadBackCases() {
        return Stream.of(Arguments.of("tempCorrection", "temperatureCorrection", new DecimalType("-0.5")),
                Arguments.of("ecoTargetTemp", "frostProtectionTemperature", celsius(5.3)),
                Arguments.of("openPercent", "valveOpeningSetting", new QuantityType<>(42, Units.PERCENT)),
                Arguments.of("closePercent", "valveClosingSetting", new QuantityType<>(100, Units.PERCENT)));
    }

    @ParameterizedTest
    @MethodSource("pendingSettingCases")
    void pendingSettingSurvivesStaleAndUnrelatedReportsAndRefreshUntilConfirmed(String id, String parameter,
            Command command, State predicted, int reportedBeforeCommand, int matchingReport) {
        when(account.getMode()).thenReturn("cloud");
        SonoffDeviceState state = device("""
                {"%s":%d,"curTargetTemp":211}
                """.formatted(parameter, reportedBeforeCommand));
        handler.updateDevice(state);
        clearInvocations(callback);

        ChannelUID setting = channel(id);
        handler.handleCommand(setting, command);
        assertState(id, predicted);
        assertEquals(1, settingExpirations.size());
        clearInvocations(callback);

        handler.updateDevice(state.updateState(json("""
                {"params":{"curTargetTemp":210}}
                """)));
        assertState("targetTemperature", celsius(21));
        handler.updateVerifiedSetting(updateSetting(state, parameter, reportedBeforeCommand), parameter);
        verify(callback, never()).stateUpdated(eq(setting), argThat(value -> !predicted.equals(value)));
        clearInvocations(callback);

        handler.handleCommand(setting, RefreshType.REFRESH);
        assertState(id, predicted);
        clearInvocations(callback);

        handler.updateVerifiedSetting(updateSetting(state, parameter, matchingReport), parameter);
        verify(callback, never()).stateUpdated(eq(setting), argThat(value -> !predicted.equals(value)));
        clearInvocations(callback);

        settingExpirations.getFirst().run();
        verifyNoInteractions(callback);
    }

    static Stream<Arguments> pendingSettingCases() {
        return Stream.of(
                Arguments.of("frostProtectionTemperature", "ecoTargetTemp", celsius(7.5), celsius(7.5), 60, 75),
                Arguments.of("valveOpeningSetting", "openPercent", new DecimalType(42),
                        new QuantityType<>(42, Units.PERCENT), 20, 42),
                Arguments.of("valveClosingSetting", "closePercent", new DecimalType(80),
                        new QuantityType<>(80, Units.PERCENT), 30, 80),
                Arguments.of("temperatureCorrection", "tempCorrection", new DecimalType("0.5"), new DecimalType("0.6"),
                        -2, 6));
    }

    @Test
    void independentPendingSettingsExpireToTheirLatestReportsAndIgnoreInvalidCommands() {
        when(account.getMode()).thenReturn("cloud");
        SonoffDeviceState state = device("""
                {"ecoTargetTemp":60,"openPercent":20,"closePercent":30,"tempCorrection":-2,"curTargetTemp":211}
                """);
        handler.updateDevice(state);
        clearInvocations(callback);

        ChannelUID frost = channel("frostProtectionTemperature");
        ChannelUID opening = channel("valveOpeningSetting");
        ChannelUID closing = channel("valveClosingSetting");
        ChannelUID correction = channel("temperatureCorrection");
        handler.handleCommand(frost, celsius(7.5));
        handler.handleCommand(opening, new DecimalType(42));
        handler.handleCommand(closing, new DecimalType(80));
        handler.handleCommand(correction, new DecimalType("0.5"));
        assertState("frostProtectionTemperature", celsius(7.5));
        assertState("valveOpeningSetting", new QuantityType<>(42, Units.PERCENT));
        assertState("valveClosingSetting", new QuantityType<>(80, Units.PERCENT));
        clearInvocations(callback);

        handler.handleCommand(frost, celsius(4.5));
        handler.handleCommand(opening, new DecimalType(101));
        handler.handleCommand(closing, new DecimalType("40.5"));
        verifyNoInteractions(callback);
        verify(account, times(4)).queueMessage(any());
        assertEquals(4, settingExpirations.size());

        handler.updateDevice(state.updateState(json("""
                {"params":{"ecoTargetTemp":65,"openPercent":36,"closePercent":80,"tempCorrection":-3}}
                """)));
        verify(callback, never()).stateUpdated(frost, celsius(6.5));
        verify(callback, never()).stateUpdated(opening, new QuantityType<>(36, Units.PERCENT));
        verify(callback, never()).stateUpdated(correction, new DecimalType("-0.3"));
        clearInvocations(callback);

        settingExpirations.getFirst().run();
        assertState("frostProtectionTemperature", celsius(6.5));
        verifyNoMoreInteractions(callback);
        clearInvocations(callback);

        settingExpirations.get(2).run();
        verifyNoInteractions(callback);
        handler.handleCommand(opening, RefreshType.REFRESH);
        assertState("valveOpeningSetting", new QuantityType<>(42, Units.PERCENT));
        clearInvocations(callback);

        settingExpirations.get(1).run();
        assertState("valveOpeningSetting", new QuantityType<>(36, Units.PERCENT));
        verifyNoMoreInteractions(callback);
        clearInvocations(callback);

        settingExpirations.getLast().run();
        assertState("temperatureCorrection", new DecimalType("-0.3"));
        verifyNoMoreInteractions(callback);
    }

    @Test
    void rejectsCommandsOutsideGen2BoundsAndWritesToDiagnostics() {
        handler.handleCommand(channel("manualTargetTemperature"), celsius(4.5));
        handler.handleCommand(channel("manualTargetTemperature"), celsius(30.5));
        handler.handleCommand(channel("manualTargetTemperature"), celsius(20.2));
        handler.handleCommand(channel("frostProtectionTemperature"), celsius(4.5));
        handler.handleCommand(channel("frostProtectionTemperature"), celsius(15.5));
        handler.handleCommand(channel("temperatureCorrection"), new DecimalType("-10.2"));
        handler.handleCommand(channel("temperatureCorrection"), new DecimalType("10.2"));
        handler.handleCommand(channel("screenOrientation"), new DecimalType(360));
        handler.handleCommand(channel("calibrationStatus"), new DecimalType(2));

        verify(account, never()).queueMessage(any());
    }

    @Test
    void doesNotEnableCoreTimerOnGen2() {
        when(account.getMode()).thenReturn("cloud");
        SonoffDeviceState state = device("""
                {"workMode":"0"}
                """);
        lenient().when(account.getState(DEVICE_ID)).thenReturn(state);
        handler.updateDevice(state);
        clearInvocations(callback);

        handler.handleCommand(channel("timerDuration"), new DecimalType(10));
        handler.handleCommand(channel("timerTargetTemperature"), celsius(19));
        handler.handleCommand(channel("mode"), new StringType("TIMER"));
        verifyNoInteractions(callback);
        verify(account, never()).queueMessage(any());

        handler.updateDevice(state.updateState(json("""
                {"params":{"workMode":"4"}}
                """)));
        assertState("mode", UnDefType.UNDEF);
    }

    @Test
    void reportsGen2BoostAndFollowsTheReturnToAuto() {
        when(account.getMode()).thenReturn("cloud");
        SonoffDeviceState state = device("""
                {"workMode":"3"}
                """);
        handler.updateDevice(state);
        assertState("mode", new StringType("BOOST"));
        clearInvocations(callback);

        handler.updateDevice(state.updateState(json("""
                {"params":{"workMode":"2"}}
                """)));
        assertState("mode", new StringType("AUTO"));
        clearInvocations(callback);

        handler.updateDevice(state.updateState(json("""
                {"params":{"workMode":"99"}}
                """)));
        assertState("mode", UnDefType.UNDEF);
    }

    @ParameterizedTest
    @CsvSource({ "0, absent, 0", "1, 0, 1", "2, absent, 2", "3, 2, 2" })
    void encodesGen2BoostWithRestorableModeAndConfiguredLocalEndTime(String mode, String lastMode,
            String expectedPrior) {
        var snapshot = new JsonObject();
        snapshot.addProperty("workMode", mode);
        if (!"absent".equals(lastMode)) {
            snapshot.addProperty("lastWorkMode", lastMode);
        }
        when(account.getMode()).thenReturn("cloud");
        when(account.getState(DEVICE_ID)).thenReturn(device(snapshot.toString()));

        // The fixed UTC instant is 12:00 in the configured zone, so the valve expects local epoch for 12:05.
        String localEndTime = Long.toString(Instant.parse("2026-07-01T12:05:00Z").getEpochSecond());
        assertWrite("mode", new StringType("BOOST"),
                Map.of("workMode", new JsonPrimitive("3"), "boostDuration", new JsonPrimitive(300), "lastWorkMode",
                        new JsonPrimitive(expectedPrior), "workModeTime", new JsonPrimitive(localEndTime)));
    }

    @ParameterizedTest
    @ValueSource(strings = { "{}", "{\"workMode\":\"3\"}", "{\"workMode\":\"3\",\"lastWorkMode\":\"99\"}",
            "{\"workMode\":\"99\",\"lastWorkMode\":\"1\"}" })
    void doesNotStartGen2BoostWithoutARestorableMode(String snapshot) {
        when(account.getMode()).thenReturn("cloud");
        when(account.getState(DEVICE_ID)).thenReturn(device(snapshot));
        handler.handleCommand(channel("mode"), new StringType("BOOST"));

        verify(account, never()).queueMessage(any());
        verifyNoInteractions(callback);
    }

    @Test
    void doesNotStartGen2BoostBeforeFirstDeviceSnapshot() {
        when(account.getMode()).thenReturn("cloud");
        handler.handleCommand(channel("mode"), new StringType("BOOST"));

        verify(account, never()).queueMessage(any());
        verifyNoInteractions(callback);
    }

    private SonoffCommandMessage assertWrite(String id, Command command, String key, JsonPrimitive expected) {
        return assertWrite(id, command, Map.of(key, expected));
    }

    private SonoffCommandMessage assertWrite(String id, Command command, Map<String, JsonPrimitive> expectedParams) {
        handler.handleCommand(channel(id), command);

        ArgumentCaptor<SonoffCommandMessage> messages = ArgumentCaptor.forClass(SonoffCommandMessage.class);
        verify(account).queueMessage(messages.capture());
        SonoffCommandMessage message = messages.getValue();
        assertEquals(DEVICE_ID, message.getDeviceid());
        assertFalse(message.getLanSupported());
        var params = message.getParams();
        assertNotNull(params);
        JsonObject wire = json(GSON.toJson(params.getCommand()));
        assertEquals(expectedParams.size(), wire.size());
        expectedParams.forEach((key, expected) -> {
            assertTrue(wire.has(key), key);
            assertEquals(expected.toString(), wire.get(key).toString(), key);
        });
        return message;
    }

    private void assertState(String id, State expected) {
        verify(callback).stateUpdated(channel(id), expected);
    }

    private static ChannelUID channel(String id) {
        return new ChannelUID(THING_UID, id);
    }

    private static QuantityType<?> celsius(double value) {
        return new QuantityType<>(value, SIUnits.CELSIUS);
    }

    private static SonoffDeviceState device(String params) {
        JsonObject report = json("""
                {"deviceid":"test-trv-gen2","devicekey":"unused","name":"Test valve","brandName":"SONOFF",
                 "productModel":"TRV-ZBT","extra":{"uiid":7049},"online":true}
                """);
        report.add("params", json(params));
        return new SonoffDeviceState(report);
    }

    private static SonoffDeviceState updateSetting(SonoffDeviceState state, String parameter, int rawValue) {
        return state.updateState(json("""
                {"params":{"%s":%d}}
                """.formatted(parameter, rawValue)));
    }

    private static JsonObject json(String value) {
        return JsonParser.parseString(value).getAsJsonObject();
    }
}
