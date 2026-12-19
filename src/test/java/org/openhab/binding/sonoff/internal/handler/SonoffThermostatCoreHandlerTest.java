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
import java.util.Map;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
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
 * Verifies Thermostat Core reports and command constraints through the shared thermostat handler.
 *
 * @author tschaban/SmartnyDom - Initial contribution
 */
@ExtendWith(MockitoExtension.class)
@NonNullByDefault
class SonoffThermostatCoreHandlerTest {
    private static final String DEVICE_ID = "test-thermostat-core";
    private static final ThingTypeUID THING_TYPE = new ThingTypeUID("sonoff", "7050");
    private static final ThingUID THING_UID = new ThingUID(THING_TYPE, "test");
    private static final Gson GSON = new Gson();
    private static final ZoneId WARSAW = ZoneId.of("Europe/Warsaw");
    private static final Clock TIMER_CLOCK = Clock.fixed(Instant.parse("2026-07-01T10:00:00Z"), ZoneOffset.UTC);

    @Mock
    private ThingHandlerCallback callback;
    @Mock
    private SonoffAccountHandler account;

    private SonoffTrvzbHandler handler;

    @BeforeEach
    void setUp() {
        var channelTypes = Map.ofEntries(Map.entry("temperature", "Number:Temperature"),
                Map.entry("targetTemperature", "Number:Temperature"),
                Map.entry("manualTargetTemperature", "Number:Temperature"),
                Map.entry("frostProtectionTemperature", "Number:Temperature"),
                Map.entry("temperatureCorrection", "Number"), Map.entry("mode", "String"),
                Map.entry("heating", "Switch"), Map.entry("childLock", "Switch"),
                Map.entry("windowDetection", "Switch"), Map.entry("remoteTemperature", "Number:Temperature"),
                Map.entry("windowAlert", "String"), Map.entry("dryContactOutput", "Switch"),
                Map.entry("floorHeatingOutput", "Switch"), Map.entry("overheatProtectionEnabled", "Switch"),
                Map.entry("timerDuration", "Number:Time"), Map.entry("timerTargetTemperature", "Number:Temperature"),
                Map.entry("radarEnabled", "Switch"), Map.entry("radarSensitivity", "String"),
                Map.entry("hysteresisLow", "Number"), Map.entry("hysteresisHigh", "Number"),
                Map.entry("screenStandbyBrightness", "Number"), Map.entry("screenActiveBrightness", "Number"),
                Map.entry("screenNightBrightness", "Number"));
        Thing thing = ThingBuilder.create(THING_TYPE, THING_UID).withChannels(channelTypes.entrySet().stream()
                .map(entry -> ChannelBuilder.create(channel(entry.getKey()), entry.getValue()).build()).toList())
                .build();
        handler = new SonoffTrvzbHandler(thing, () -> WARSAW, TIMER_CLOCK);
        handler.setCallback(callback);
        handler.deviceid = DEVICE_ID;
        handler.account = account;
    }

    @Test
    void reportsThermostatCoreTemperaturesWithTheCorrectScalesAndOutputs() {
        when(account.getMode()).thenReturn("cloud");
        SonoffDeviceState state = device("""
                {"temperature":216,"curTargetTemp":205,"manTargetTemp":"205","ecoTargetTemp":50,
                 "remoteTemperature":1990,"tempCorrection":-2,"workMode":"0","workState":"0",
                 "childLock":false,"windowSwitch":true,"windowSwitchAlert":"end",
                 "dryContactOutput":false,"floorHeatingOutput":true,"overheatEnable":true,
                 "battery":100,"openPercent":90,"closePercent":100,"direction":"90","smartTemControl":true}
                """);
        handler.updateDevice(state);

        assertState("temperature", celsius(21.6));
        assertState("targetTemperature", celsius(20.5));
        assertState("manualTargetTemperature", celsius(20.5));
        assertState("frostProtectionTemperature", celsius(5));
        assertState("remoteTemperature", celsius(19.9));
        assertState("temperatureCorrection", new DecimalType("-0.2"));
        assertState("mode", new StringType("MANUAL"));
        assertState("heating", OnOffType.OFF);
        assertState("childLock", OnOffType.OFF);
        assertState("windowDetection", OnOffType.ON);
        assertState("windowAlert", new StringType("end"));
        assertState("dryContactOutput", OnOffType.OFF);
        assertState("floorHeatingOutput", OnOffType.ON);
        assertState("overheatProtectionEnabled", OnOffType.ON);
        for (String id : new String[] { "battery", "valveOpeningSetting", "valveClosingSetting", "screenOrientation",
                "adaptiveMode" }) {
            assertFalse(state.getTrvzbChannels().containsKey(id), id);
        }
    }

    @Test
    void malformedCoreReportsPreserveLastValidReadingsWhileOtherFieldsUpdate() {
        when(account.getMode()).thenReturn("cloud");
        SonoffDeviceState state = device("""
                {"remoteTemperature":"1991","windowSwitchAlert":"end","dryContactOutput":false,
                 "floorHeatingOutput":true,"overheatEnable":true}
                """);
        handler.updateDevice(state);
        clearInvocations(callback);

        handler.updateDevice(state.updateState(json("""
                {"params":{"remoteTemperature":"unavailable","windowSwitchAlert":"malformed value",
                           "dryContactOutput":true,"floorHeatingOutput":"false","overheatEnable":null}}
                """)));

        assertState("remoteTemperature", celsius(19.91));
        assertState("windowAlert", new StringType("end"));
        assertState("dryContactOutput", OnOffType.ON);
        assertState("floorHeatingOutput", OnOffType.ON);
        assertState("overheatProtectionEnabled", OnOffType.ON);
    }

    @ParameterizedTest
    @CsvSource({ "MANUAL, 0", "OFF, 1", "AUTO, 2" })
    void ordinaryModeWritesUseEwelinkStringsWithoutReadBack(String mode, String code) {
        assertWrite("mode", new StringType(mode), "workMode", new JsonPrimitive(code), false);
    }

    @ParameterizedTest
    @CsvSource({ "manualTargetTemperature, 5, manTargetTemp, 50, false",
            "manualTargetTemperature, 29.5, manTargetTemp, 295, false",
            "manualTargetTemperature, 30, manTargetTemp, 300, false",
            "frostProtectionTemperature, 5.5, ecoTargetTemp, 55, true",
            "frostProtectionTemperature, 15, ecoTargetTemp, 150, true",
            "temperatureCorrection, -10, tempCorrection, -100, true",
            "temperatureCorrection, 10, tempCorrection, 100, true",
            "temperatureCorrection, 0.5, tempCorrection, 6, true",
            "temperatureCorrection, -0.5, tempCorrection, -6, true" })
    void encodesCoreTemperatureSettingsWithModelLimits(String id, String requested, String parameter, int raw,
            boolean verify) {
        Command command = "temperatureCorrection".equals(id) ? new DecimalType(requested)
                : celsius(Double.parseDouble(requested));
        assertWrite(id, command, parameter, new JsonPrimitive(raw), verify);
    }

    @ParameterizedTest
    @CsvSource({ "childLock, childLock, ON, true", "windowDetection, windowSwitch, OFF, false" })
    void booleanSettingsUseBooleanWritesWithReadBack(String id, String parameter, OnOffType command, boolean raw) {
        assertWrite(id, command, parameter, new JsonPrimitive(raw), true);
    }

    @Test
    void reportsBoostAndTimerModesAndKeepsStagedTimerInputs() {
        when(account.getMode()).thenReturn("cloud");
        SonoffDeviceState state = device("""
                {"workMode":"0","curTargetTemp":185}
                """);
        handler.updateDevice(state);
        assertState("mode", new StringType("MANUAL"));
        handler.handleCommand(channel("timerDuration"), new DecimalType(40));
        handler.handleCommand(channel("timerTargetTemperature"), celsius(21));
        clearInvocations(callback);

        handler.updateDevice(state.updateState(json("""
                {"params":{"workMode":"3","lastWorkMode":"0","boostDuration":300,"curTargetTemp":300}}
                """)));
        assertState("mode", new StringType("BOOST"));
        assertState("targetTemperature", celsius(30));
        clearInvocations(callback);

        handler.updateDevice(state.updateState(json("""
                {"params":{"workMode":"4","timerDuration":3420,"timerTargetTemp":185,"curTargetTemp":185}}
                """)));
        assertState("mode", new StringType("TIMER"));
        assertState("targetTemperature", celsius(18.5));
        verify(callback, never()).stateUpdated(eq(channel("timerDuration")), any(State.class));
        verify(callback, never()).stateUpdated(eq(channel("timerTargetTemperature")), any(State.class));
        handler.handleCommand(channel("timerDuration"), RefreshType.REFRESH);
        handler.handleCommand(channel("timerTargetTemperature"), RefreshType.REFRESH);
        assertState("timerDuration", new QuantityType<>(40, Units.MINUTE));
        assertState("timerTargetTemperature", celsius(21));
        clearInvocations(callback);

        handler.updateDevice(state.updateState(json("""
                {"params":{"workMode":"0"}}
                """)));
        assertState("mode", new StringType("MANUAL"));
        clearInvocations(callback);

        handler.updateDevice(state.updateState(json("""
                {"params":{"workMode":"99"}}
                """)));
        assertState("mode", UnDefType.UNDEF);
        verify(account, never()).queueMessage(any());
    }

    @Test
    void activatesBoostForFiveMinutesUsingLastReportedNormalMode() {
        when(account.getMode()).thenReturn("cloud");
        when(account.getState(DEVICE_ID)).thenReturn(device("""
                {"workMode":"2","lastWorkMode":"0"}
                """));

        assertWrite("mode", new StringType("BOOST"),
                Map.of("workMode", new JsonPrimitive("3"), "boostDuration", new JsonPrimitive(300), "lastWorkMode",
                        new JsonPrimitive("2"), "workModeTime", deadline("2026-07-01T12:05:00Z")),
                false);
    }

    @Test
    void stagesTimerSettingsLocallyBeforeSendingTheCompleteTimerCommand() {
        when(account.getMode()).thenReturn("cloud");
        when(account.getState(DEVICE_ID)).thenReturn(device("""
                {"workMode":"0"}
                """));
        handler.handleCommand(channel("timerDuration"), new QuantityType<>(3420, Units.SECOND));
        handler.handleCommand(channel("timerTargetTemperature"), celsius(18.5));

        assertState("timerDuration", new QuantityType<>(57, Units.MINUTE));
        assertState("timerTargetTemperature", celsius(18.5));
        verify(account, never()).queueMessage(any());

        assertWrite("mode", new StringType("TIMER"),
                Map.of("workMode", new JsonPrimitive("4"), "timerDuration", new JsonPrimitive(3420), "timerTargetTemp",
                        new JsonPrimitive(185), "lastWorkMode", new JsonPrimitive("0"), "workModeTime",
                        deadline("2026-07-01T12:57:00Z")),
                false);
    }

    @Test
    void reportedTimerSettingsPopulateBothChannelsAndCanStartTimerWithoutLocalStages() {
        when(account.getMode()).thenReturn("cloud");
        SonoffDeviceState state = device("""
                {"workMode":"0","timerDuration":3420,"timerTargetTemp":185}
                """);
        when(account.getState(DEVICE_ID)).thenReturn(state);
        handler.updateDevice(state);

        assertState("timerDuration", new QuantityType<>(57, Units.MINUTE));
        assertState("timerTargetTemperature", celsius(18.5));
        verify(account, never()).queueMessage(any());
        clearInvocations(callback);

        handler.handleCommand(channel("timerDuration"), RefreshType.REFRESH);
        handler.handleCommand(channel("timerTargetTemperature"), RefreshType.REFRESH);
        assertState("timerDuration", new QuantityType<>(57, Units.MINUTE));
        assertState("timerTargetTemperature", celsius(18.5));
        verify(account, never()).queueMessage(any());

        assertReportedTimerWrite(3420, 185, "2026-07-01T12:57:00Z");
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void eachLocalTimerStageTakesPrecedenceAndInvalidPartialReportsPreserveTheOtherValue(boolean stageDuration) {
        when(account.getMode()).thenReturn("cloud");
        SonoffDeviceState state = device("""
                {"workMode":"0"}
                """);
        when(account.getState(DEVICE_ID)).thenReturn(state);
        if (stageDuration) {
            handler.handleCommand(channel("timerDuration"), new DecimalType(45));
        } else {
            handler.handleCommand(channel("timerTargetTemperature"), celsius(21.5));
        }
        clearInvocations(callback);

        handler.updateDevice(state.updateState(json("""
                {"params":{"timerDuration":3600,"timerTargetTemp":195}}
                """)));
        if (stageDuration) {
            verify(callback, never()).stateUpdated(channel("timerDuration"), new QuantityType<>(60, Units.MINUTE));
            assertState("timerTargetTemperature", celsius(19.5));
        } else {
            assertState("timerDuration", new QuantityType<>(60, Units.MINUTE));
            verify(callback, never()).stateUpdated(channel("timerTargetTemperature"), celsius(19.5));
        }

        handler.updateDevice(state.updateState(json(stageDuration ? """
                {"params":{"timerTargetTemp":"unavailable"}}
                """ : """
                {"params":{"timerDuration":61}}
                """)));
        clearInvocations(callback);

        handler.handleCommand(channel("timerDuration"), RefreshType.REFRESH);
        handler.handleCommand(channel("timerTargetTemperature"), RefreshType.REFRESH);
        assertState("timerDuration", new QuantityType<>(stageDuration ? 45 : 60, Units.MINUTE));
        assertState("timerTargetTemperature", celsius(stageDuration ? 19.5 : 21.5));
        verify(account, never()).queueMessage(any());

        assertReportedTimerWrite(stageDuration ? 2700 : 3600, stageDuration ? 195 : 215,
                stageDuration ? "2026-07-01T12:45:00Z" : "2026-07-01T13:00:00Z");
    }

    @ParameterizedTest
    @CsvSource({ "3, 1, TIMER", "4, 2, BOOST" })
    void switchingBetweenTimedModesKeepsOriginalReturnMode(String current, String last, String requested) {
        when(account.getMode()).thenReturn("cloud");
        SonoffDeviceState state = device("""
                {"workMode":"%s","lastWorkMode":"%s"}
                """.formatted(current, last));
        // A report for another field must retain the original normal mode.
        state.updateState(json("""
                {"params":{"temperature":216}}
                """));
        when(account.getState(DEVICE_ID)).thenReturn(state);

        if ("TIMER".equals(requested)) {
            handler.handleCommand(channel("timerDuration"), new DecimalType(30));
            handler.handleCommand(channel("timerTargetTemperature"), celsius(19));
            assertWrite("mode", new StringType(requested),
                    Map.of("workMode", new JsonPrimitive("4"), "timerDuration", new JsonPrimitive(1800),
                            "timerTargetTemp", new JsonPrimitive(190), "lastWorkMode", new JsonPrimitive(last),
                            "workModeTime", deadline("2026-07-01T12:30:00Z")),
                    false);
        } else {
            assertWrite("mode", new StringType(requested),
                    Map.of("workMode", new JsonPrimitive("3"), "boostDuration", new JsonPrimitive(300), "lastWorkMode",
                            new JsonPrimitive(last), "workModeTime", deadline("2026-07-01T12:05:00Z")),
                    false);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void timerDoesNotActivateWhenEitherStagedInputIsMissing(boolean stageDuration) {
        lenient().when(account.getMode()).thenReturn("cloud");
        lenient().when(account.getState(DEVICE_ID)).thenReturn(device("""
                {"workMode":"2"}
                """));
        if (stageDuration) {
            handler.handleCommand(channel("timerDuration"), new DecimalType(10));
        } else {
            handler.handleCommand(channel("timerTargetTemperature"), celsius(18.5));
        }
        handler.handleCommand(channel("mode"), new StringType("TIMER"));
        verify(account, never()).queueMessage(any());
    }

    @ParameterizedTest
    @ValueSource(strings = { "{}", "{\"workMode\":\"3\"}", "{\"workMode\":\"4\",\"lastWorkMode\":\"3\"}",
            "{\"workMode\":\"99\",\"lastWorkMode\":\"0\"}" })
    void timedCommandsRequireAKnownModeToReturnTo(String snapshot) {
        when(account.getMode()).thenReturn("cloud");
        when(account.getState(DEVICE_ID)).thenReturn(device(snapshot));
        handler.handleCommand(channel("timerDuration"), new DecimalType(10));
        handler.handleCommand(channel("timerTargetTemperature"), celsius(20));
        handler.handleCommand(channel("mode"), new StringType("BOOST"));
        handler.handleCommand(channel("mode"), new StringType("TIMER"));

        verify(account, never()).queueMessage(any());
    }

    @Test
    void doesNotUseAnOldReturnModeForANewTimedSession() {
        when(account.getMode()).thenReturn("cloud");
        SonoffDeviceState state = device("""
                {"workMode":"3","lastWorkMode":"0"}
                """);
        state.updateState(json("""
                {"params":{"workMode":"2","lastWorkMode":"0"}}
                """));
        state.updateState(json("""
                {"params":{"workMode":"4"}}
                """));
        when(account.getState(DEVICE_ID)).thenReturn(state);

        handler.handleCommand(channel("mode"), new StringType("BOOST"));
        verify(account, never()).queueMessage(any());

        state.updateState(json("""
                {"params":{"lastWorkMode":"2"}}
                """));
        assertWrite("mode", new StringType("BOOST"),
                Map.of("workMode", new JsonPrimitive("3"), "boostDuration", new JsonPrimitive(300), "lastWorkMode",
                        new JsonPrimitive("2"), "workModeTime", deadline("2026-07-01T12:05:00Z")),
                false);
    }

    @ParameterizedTest
    @CsvSource({ "1, 5", "1440, 30" })
    void timerStoresItsInclusiveBoundsAndIgnoresInvalidReplacements(int minutes, int target) {
        handler.handleCommand(channel("timerDuration"), new DecimalType(minutes));
        handler.handleCommand(channel("timerTargetTemperature"), celsius(target));
        clearInvocations(callback);

        handler.handleCommand(channel("timerDuration"), new DecimalType(0));
        handler.handleCommand(channel("timerDuration"), new DecimalType(1441));
        handler.handleCommand(channel("timerDuration"), new QuantityType<>(90, Units.SECOND));
        handler.handleCommand(channel("timerDuration"), celsius(5));
        handler.handleCommand(channel("timerTargetTemperature"), celsius(4.5));
        handler.handleCommand(channel("timerTargetTemperature"), celsius(30.5));
        handler.handleCommand(channel("timerTargetTemperature"), celsius(20.2));

        verifyNoInteractions(callback);
        handler.handleCommand(channel("timerDuration"), RefreshType.REFRESH);
        handler.handleCommand(channel("timerTargetTemperature"), RefreshType.REFRESH);
        assertState("timerDuration", new QuantityType<>(minutes, Units.MINUTE));
        assertState("timerTargetTemperature", celsius(target));
        verify(account, never()).queueMessage(any());
    }

    @Test
    void timerRefreshBeforeStagingPublishesUndefinedInputs() {
        handler.handleCommand(channel("timerDuration"), RefreshType.REFRESH);
        handler.handleCommand(channel("timerTargetTemperature"), RefreshType.REFRESH);

        assertState("timerDuration", UnDefType.UNDEF);
        assertState("timerTargetTemperature", UnDefType.UNDEF);
        verify(account, never()).queueMessage(any());
    }

    @Test
    void rejectsUnsupportedDiagnosticsOutputsAndOutOfRangeSettings() {
        handler.handleCommand(channel("manualTargetTemperature"), celsius(4.5));
        handler.handleCommand(channel("manualTargetTemperature"), celsius(30.5));
        handler.handleCommand(channel("manualTargetTemperature"), celsius(20.2));
        handler.handleCommand(channel("frostProtectionTemperature"), celsius(4.5));
        handler.handleCommand(channel("frostProtectionTemperature"), celsius(15.5));
        handler.handleCommand(channel("temperatureCorrection"), new DecimalType("-10.2"));
        handler.handleCommand(channel("temperatureCorrection"), new DecimalType("10.2"));
        handler.handleCommand(channel("battery"), new DecimalType(50));
        handler.handleCommand(channel("remoteTemperature"), celsius(19));
        handler.handleCommand(channel("windowAlert"), new StringType("end"));
        handler.handleCommand(channel("dryContactOutput"), OnOffType.ON);
        handler.handleCommand(channel("floorHeatingOutput"), OnOffType.ON);
        handler.handleCommand(channel("overheatProtectionEnabled"), OnOffType.OFF);
        handler.handleCommand(channel("adaptiveMode"), OnOffType.ON);
        handler.handleCommand(channel("screenOrientation"), new DecimalType(90));
        handler.handleCommand(channel("valveOpeningSetting"), new DecimalType(42));
        handler.handleCommand(channel("valveClosingSetting"), new DecimalType(42));

        verify(account, never()).queueMessage(any());
    }

    @Test
    void settingReadBackOnCoreDoesNotPublishOtherChannels() {
        SonoffDeviceState state = device("""
                {"childLock":true,"windowSwitch":true,"dryContactOutput":true,"floorHeatingOutput":true}
                """);
        handler.updateVerifiedSetting(state, "childLock");

        assertState("childLock", OnOffType.ON);
        verifyNoMoreInteractions(callback);
    }

    @Test
    void publishesRadarScreenAndPairedHysteresisStatesFromCore() {
        when(account.getMode()).thenReturn("cloud");
        handler.updateDevice(liveDevice(
                """
                        {"radarSetting":{"enabled":true,"sensitivity":"mid","disturbEnable":false,"startTime":"0","endTime":"0"},
                         "screenSetting":{"standByBr":1,"runBr":8,"disturbEnable":true,"disturbBr":2,"startTime":"0","endTime":"60"},
                         "temControlMinValue":-18,"temControlMaxValue":20}
                        """));

        assertState("radarEnabled", OnOffType.ON);
        assertState("radarSensitivity", new StringType("mid"));
        assertState("hysteresisLow", new DecimalType("-1.8"));
        assertState("hysteresisHigh", new DecimalType(2));
        assertState("screenStandbyBrightness", new DecimalType(1));
        assertState("screenActiveBrightness", new DecimalType(8));
        assertState("screenNightBrightness", new DecimalType(2));
    }

    @Test
    void radarWritePreservesOtherFieldsAndDoesNotSendASecondEditWhilePending() {
        when(account.getMode()).thenReturn("cloud");
        when(account.getState(DEVICE_ID)).thenReturn(liveDevice("""
                {"radarSetting":{"enabled":true,"sensitivity":"mid","disturbEnable":true,"startTime":"0","endTime":"60",
                                 "vendor":{"resolution":2}}}
                """));

        assertCoreGroupWrite("radarEnabled", OnOffType.OFF, "radarSetting",
                """
                        {"radarSetting":{"enabled":false,"sensitivity":"mid","disturbEnable":true,"startTime":"0","endTime":"60",
                                         "vendor":{"resolution":2}}}
                        """);
        handler.handleCommand(channel("radarSensitivity"), new StringType("low"));
        verify(account).queueMessage(any());
        verifyNoInteractions(callback);
    }

    @Test
    void screenWritePreservesNightScheduleAndOtherBrightnessLevels() {
        when(account.getMode()).thenReturn("cloud");
        when(account.getState(DEVICE_ID)).thenReturn(liveDevice("""
                {"screenSetting":{"standByBr":1,"runBr":8,"disturbEnable":true,"disturbBr":2,
                                  "startTime":"0","endTime":"60","vendorGain":7}}
                """));

        assertCoreGroupWrite("screenActiveBrightness", new DecimalType(5), "screenSetting", """
                {"screenSetting":{"standByBr":1,"runBr":5,"disturbEnable":true,"disturbBr":2,
                                  "startTime":"0","endTime":"60","vendorGain":7}}
                """);
        assertState("screenActiveBrightness", new DecimalType(5));
        verifyNoMoreInteractions(callback);
    }

    @Test
    void hysteresisWritesBothRawTenthsValuesAndDoesNotToggleTheSetting() {
        when(account.getMode()).thenReturn("cloud");
        when(account.getState(DEVICE_ID)).thenReturn(liveDevice("""
                {"temControl":true,"temControlMinValue":-20,"temControlMaxValue":20}
                """));

        assertCoreGroupWrite("hysteresisLow", new DecimalType("-1.8"), "temControlThresholds", """
                {"temControlMinValue":-18,"temControlMaxValue":20}
                """);
        assertState("hysteresisLow", new DecimalType("-1.8"));
        verifyNoMoreInteractions(callback);
    }

    @ParameterizedTest
    @CsvSource({ "hysteresisLow, -2.0, -1.8", "hysteresisHigh, 2.0, 1.8", "screenStandbyBrightness, 1, 3",
            "screenActiveBrightness, 8, 5", "screenNightBrightness, 2, 4" })
    void coreNumericRefreshAndStaleReportsRetainThePendingValue(String id, String previous, String requested) {
        when(account.getMode()).thenReturn("cloud");
        SonoffDeviceState state = liveDevice("""
                {"temControlMinValue":-20,"temControlMaxValue":20,
                 "screenSetting":{"standByBr":1,"runBr":8,"disturbEnable":true,"disturbBr":2,
                                  "startTime":"0","endTime":"60"}}
                """);
        when(account.getState(DEVICE_ID)).thenReturn(state);
        DecimalType expected = new DecimalType(requested);
        DecimalType prior = new DecimalType(previous);
        handler.updateDevice(state);
        assertState(id, prior);
        clearInvocations(callback);

        handler.handleCommand(channel(id), expected);
        verify(account).queueMessage(any());
        assertState(id, expected);
        clearInvocations(callback);

        handler.handleCommand(channel(id), RefreshType.REFRESH);
        assertState(id, expected);
        clearInvocations(callback);

        handler.updateDevice(state);
        verify(callback, never()).stateUpdated(channel(id), prior);
    }

    @Test
    void disposingCoreRestoresTheLastReportedValueForANumericWriteInFlight() {
        when(account.getMode()).thenReturn("cloud");
        when(account.getState(DEVICE_ID)).thenReturn(liveDevice("""
                {"temControlMinValue":-20,"temControlMaxValue":20}
                """));

        handler.handleCommand(channel("hysteresisLow"), new DecimalType("-1.8"));
        assertState("hysteresisLow", new DecimalType("-1.8"));
        clearInvocations(callback);

        handler.dispose();

        assertState("hysteresisLow", new DecimalType("-2.0"));
    }

    @Test
    void incompleteCoreGroupsCannotBeWrittenWithInventedSiblings() {
        when(account.getMode()).thenReturn("cloud");
        when(account.getState(DEVICE_ID)).thenReturn(liveDevice("""
                {"radarSetting":{"enabled":true,"sensitivity":"mid","disturbEnable":false,"startTime":"0"},
                 "screenSetting":{"standByBr":1,"runBr":8,"disturbEnable":true,"startTime":"0","endTime":"60"},
                 "temControlMinValue":-20}
                """));

        handler.handleCommand(channel("radarEnabled"), OnOffType.OFF);
        handler.handleCommand(channel("screenActiveBrightness"), new DecimalType(5));
        handler.handleCommand(channel("hysteresisLow"), new DecimalType("-1.8"));
        verify(account, never()).queueMessage(any());
        verify(callback, never()).stateUpdated(channel("radarEnabled"), OnOffType.OFF);
        verify(callback, never()).stateUpdated(channel("screenActiveBrightness"), new DecimalType(5));
        verify(callback, never()).stateUpdated(channel("hysteresisLow"), new DecimalType("-1.8"));
    }

    private void assertCoreGroupWrite(String id, Command command, String parameter, String expected) {
        handler.handleCommand(channel(id), command);
        ArgumentCaptor<SonoffCommandMessage> messages = ArgumentCaptor.forClass(SonoffCommandMessage.class);
        verify(account).queueMessage(messages.capture());
        SonoffCommandMessage message = messages.getValue();
        assertEquals(DEVICE_ID, message.getDeviceid());
        assertEquals(parameter, message.getCommand());
        assertFalse(message.getLanSupported());
        var params = message.getParams();
        assertNotNull(params);
        assertEquals(json(expected), json(GSON.toJson(params.getCommand())));
    }

    private void assertWrite(String id, Command command, String key, JsonPrimitive expected, boolean readBack) {
        assertWrite(id, command, Map.of(key, expected), readBack);
    }

    private void assertReportedTimerWrite(int durationSeconds, int rawTarget, String localDeadline) {
        assertWrite("mode", new StringType("TIMER"),
                Map.of("workMode", new JsonPrimitive("4"), "timerDuration", new JsonPrimitive(durationSeconds),
                        "timerTargetTemp", new JsonPrimitive(rawTarget), "lastWorkMode", new JsonPrimitive("0"),
                        "workModeTime", deadline(localDeadline)),
                false);
    }

    private void assertWrite(String id, Command command, Map<String, JsonPrimitive> expectedParams, boolean readBack) {
        handler.handleCommand(channel(id), command);

        ArgumentCaptor<SonoffCommandMessage> messages = ArgumentCaptor.forClass(SonoffCommandMessage.class);
        verify(account).queueMessage(messages.capture());
        SonoffCommandMessage message = messages.getValue();
        assertEquals(DEVICE_ID, message.getDeviceid());
        assertFalse(message.getLanSupported());
        assertEquals(readBack, message.isSettingVerification());
        var params = message.getParams();
        assertNotNull(params);
        JsonObject wire = json(GSON.toJson(params.getCommand()));
        assertEquals(expectedParams.size(), wire.size());
        expectedParams.forEach((key, expected) -> {
            assertTrue(wire.has(key), key);
            assertEquals(expected.toString(), wire.get(key).toString(), key);
        });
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

    private static JsonPrimitive deadline(String localEpoch) {
        return new JsonPrimitive(Long.toString(Instant.parse(localEpoch).getEpochSecond()));
    }

    private static SonoffDeviceState device(String params) {
        JsonObject report = json("""
                {"deviceid":"test-thermostat-core","devicekey":"unused","name":"Test thermostat","brandName":"SONOFF",
                 "productModel":"TP-WGZBA","extra":{"uiid":7050},"online":true}
                """);
        report.add("params", json(params));
        return new SonoffDeviceState(report);
    }

    private static SonoffDeviceState liveDevice(String params) {
        JsonObject report = new JsonObject();
        report.add("params", json(params));
        return device("{}").updateState(report);
    }

    private static JsonObject json(String value) {
        return JsonParser.parseString(value).getAsJsonObject();
    }
}
