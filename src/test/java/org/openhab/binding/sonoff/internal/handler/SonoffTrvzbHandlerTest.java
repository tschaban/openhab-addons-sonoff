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

import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;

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
import org.openhab.core.config.core.Configuration;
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
 * Verifies TRVZB state updates and cloud command payloads.
 *
 * @author tschaban/SmartnyDom - Initial contribution
 */
@ExtendWith(MockitoExtension.class)
@NonNullByDefault
class SonoffTrvzbHandlerTest {
    private static final String DEVICE_ID = "test-trv";
    private static final ThingTypeUID THING_TYPE = new ThingTypeUID("sonoff", "7017");
    private static final ThingUID THING_UID = new ThingUID(THING_TYPE, "test");
    private static final Gson GSON = new Gson();

    private final List<Runnable> manualTargetExpirations = new ArrayList<>();

    @Mock
    private ThingHandlerCallback callback;
    @Mock
    private SonoffAccountHandler account;

    private SonoffTrvzbHandler handler;

    @BeforeEach
    void setUp() {
        var channelTypes = Map.ofEntries(Map.entry("temperature", "Number:Temperature"),
                Map.entry("targetTemperature", "Number:Temperature"),
                Map.entry("manualTargetTemperature", "Number:Temperature"), Map.entry("mode", "String"),
                Map.entry("heating", "Switch"), Map.entry("battery", "Number:Dimensionless"),
                Map.entry("rssi", "Number"), Map.entry("cloudOnline", "String"), Map.entry("childLock", "Switch"),
                Map.entry("windowDetection", "Switch"), Map.entry("temperatureCorrection", "Number"),
                Map.entry("fault", "Number"), Map.entry("adaptiveMode", "Switch"),
                Map.entry("valveOpeningSetting", "Number:Dimensionless"),
                Map.entry("valveClosingSetting", "Number:Dimensionless"),
                Map.entry("frostProtectionTemperature", "Number:Temperature"),
                Map.entry("timerTargetTemperature", "Number:Temperature"));
        Thing thing = ThingBuilder.create(THING_TYPE, THING_UID).withChannels(channelTypes.entrySet().stream()
                .map(entry -> ChannelBuilder.create(channel(entry.getKey()), entry.getValue()).build()).toList())
                .build();
        handler = new SonoffTrvzbHandler(thing, () -> ZoneOffset.UTC) {
            @Override
            ScheduledFuture<?> scheduleSettingExpiry(Runnable task, long timeoutSeconds) {
                assertEquals(10L, timeoutSeconds);
                manualTargetExpirations.add(task);
                return mock(ScheduledFuture.class);
            }
        };
        handler.setCallback(callback);
        handler.deviceid = DEVICE_ID;
        handler.account = account;
    }

    @ParameterizedTest
    @ValueSource(strings = { "7017", "7049" })
    void removesOnlyObsoleteStoredChannelsInOneUpdate(String model) {
        boolean gen2 = "7049".equals(model);
        ThingTypeUID type = new ThingTypeUID("sonoff", model);
        ThingUID uid = new ThingUID(type, "stored");
        ThingUID bridgeUid = new ThingUID("sonoff:66:bridge");
        var retained = gen2 ? List.of("mode", "screenOrientation", "temperature")
                : List.of("mode", "timerTargetTemperature", "temperature");
        var original = new ArrayList<>(retained);
        original.addAll(
                gen2 ? List.of("activePlan") : List.of("screenOrientation", "boostSupported", "timerModeSupported"));
        var stored = ThingBuilder.create(type, uid).withBridge(bridgeUid).withLabel("Stored valve")
                .withConfiguration(new Configuration(Map.of("deviceid", DEVICE_ID))).withChannels(original.stream()
                        .map(id -> ChannelBuilder.create(new ChannelUID(uid, id), "Number").build()).toList())
                .build();
        var migratedHandler = new SonoffTrvzbHandler(stored, () -> ZoneOffset.UTC);
        migratedHandler.setCallback(callback);

        migratedHandler.initialize();
        migratedHandler.initialize();

        var migration = ArgumentCaptor.forClass(Thing.class);
        verify(callback).thingUpdated(migration.capture());
        Thing migrated = migration.getValue();
        assertEquals(uid, migrated.getUID());
        assertEquals(bridgeUid, migrated.getBridgeUID());
        assertEquals("Stored valve", migrated.getLabel());
        assertEquals(DEVICE_ID, migrated.getConfiguration().get("deviceid"));
        assertEquals(retained, migrated.getChannels().stream().map(ch -> ch.getUID().getId()).toList());
    }

    @Test
    void publishesTemperaturesModeAndActivityFromZigbeeReport() {
        when(account.getMode()).thenReturn("cloud");
        handler.updateDevice(device("""
                {"temperature":252,"curTargetTemp":"250","manTargetTemp":245,
                 "workMode":"0","workState":"1","battery":100,"subDevRssi":-69,"tempCorrection":-13,
                 "childLock":false,"windowSwitch":true}
                """));

        assertState("temperature", celsius(25.2));
        assertState("targetTemperature", celsius(25));
        assertState("temperatureCorrection", new DecimalType("-1.3"));
        assertState("manualTargetTemperature", celsius(24.5));
        assertState("mode", new StringType("MANUAL"));
        assertState("heating", OnOffType.ON);
        assertState("battery", new QuantityType<>(100, Units.PERCENT));
        assertState("rssi", new DecimalType(-69));
        assertState("childLock", OnOffType.OFF);
        assertState("windowDetection", OnOffType.ON);
    }

    @Test
    void malformedPartialUpdatePreservesGoodStateAndAcceptsOtherFields() {
        when(account.getMode()).thenReturn("cloud");
        SonoffDeviceState state = device("""
                {"temperature":252,"curTargetTemp":250,"workMode":"2","workState":"1","childLock":false}
                """);
        handler.updateDevice(state);
        assertState("mode", new StringType("AUTO"));
        clearInvocations(callback);

        assertDoesNotThrow(() -> state.updateState(json("""
                {"params":{"temperature":"unavailable","curTargetTemp":null,"workMode":"unavailable",
                           "workState":"0","childLock":true}}
                """)));
        handler.updateDevice(state);
        assertState("heating", OnOffType.OFF);
        assertState("childLock", OnOffType.ON);
        verify(callback, never()).stateUpdated(eq(channel("temperature")),
                argThat(value -> !celsius(25.2).equals(value)));
        verify(callback, never()).stateUpdated(eq(channel("targetTemperature")),
                argThat(value -> !celsius(25).equals(value)));
        verify(callback, never()).stateUpdated(eq(channel("mode")),
                argThat(value -> !new StringType("AUTO").equals(value)));

        clearInvocations(callback);
        handler.updateDevice(state.updateState(json("""
                {"params":{"temperature":"246","curTargetTemp":70,"workMode":"1"}}
                """)));
        assertState("temperature", celsius(24.6));
        assertState("targetTemperature", celsius(7));
        assertState("mode", new StringType("OFF"));
    }

    @Test
    void clearsModeWhileAnUnsupportedFirmwareModeIsActive() {
        when(account.getMode()).thenReturn("cloud");
        SonoffDeviceState state = device("""
                {"workMode":"0","workState":"1"}
                """);
        handler.updateDevice(state);
        assertState("mode", new StringType("MANUAL"));

        clearInvocations(callback);
        handler.updateDevice(state.updateState(json("""
                {"params":{"workMode":"99"}}
                """)));
        assertState("mode", UnDefType.UNDEF);
        assertState("heating", OnOffType.ON);
    }

    @Test
    void followsReportedBoostModeAndItsReturnToSchedule() {
        when(account.getMode()).thenReturn("cloud");
        SonoffDeviceState state = device("""
                {"workMode":"3","isSupportBoost":true}
                """);
        handler.updateDevice(state);
        assertState("mode", new StringType("BOOST"));
        assertFalse(state.getTrvzbChannels().containsKey("boostSupported"));

        clearInvocations(callback);
        handler.updateDevice(state.updateState(json("""
                {"params":{"workMode":"2"}}
                """)));
        assertState("mode", new StringType("AUTO"));
    }

    @Test
    void noReadingDoesNotPublishZeroTemperatureOrBattery() {
        when(account.getMode()).thenReturn("cloud");
        handler.updateDevice(device("{}"));

        verify(callback, never()).stateUpdated(eq(channel("temperature")), eq(celsius(0)));
        verify(callback, never()).stateUpdated(eq(channel("battery")), eq(new QuantityType<>(0, Units.PERCENT)));
    }

    @ParameterizedTest
    @CsvSource({ "MANUAL, 0", "OFF, 1", "AUTO, 2" })
    void encodesModeAsEwelinkString(String mode, String value) {
        var message = assertWrite("mode", new StringType(mode), "workMode", new JsonPrimitive(value));
        assertFalse(message.isSettingVerification());
    }

    @Test
    void encodesBoostAsFiveMinuteCloudCommand() {
        var message = assertWrite("mode", new StringType("BOOST"),
                Map.of("workMode", new JsonPrimitive("3"), "boostDuration", new JsonPrimitive(300)));
        assertFalse(message.isSettingVerification());
    }

    @Test
    void encodesManualSetpointAsIntegerTenthsWithoutWritingCurrentTargetOrMode() {
        var message = assertWrite("manualTargetTemperature", celsius(21.5), "manTargetTemp", new JsonPrimitive(215));
        assertFalse(message.isSettingVerification());
    }

    @Test
    void manualSetpointFeedbackRequiresItsOwnDeviceField() {
        when(account.getMode()).thenReturn("cloud");
        SonoffDeviceState state = device("""
                {"manTargetTemp":195,"curTargetTemp":195}
                """);
        handler.updateDevice(state);
        assertState("manualTargetTemperature", celsius(19.5));
        assertState("targetTemperature", celsius(19.5));

        clearInvocations(callback);
        handler.updateDevice(state.updateState(json("""
                {"params":{"curTargetTemp":220}}
                """)));
        assertState("targetTemperature", celsius(22));
        verify(callback, never()).stateUpdated(eq(channel("manualTargetTemperature")), any(State.class));

        clearInvocations(callback);
        handler.updateDevice(state.updateState(json("""
                {"params":{"manTargetTemp":195}}
                """)));
        assertState("manualTargetTemperature", celsius(19.5));

        clearInvocations(callback);
        when(account.getState(DEVICE_ID)).thenReturn(state);
        handler.handleCommand(channel("manualTargetTemperature"), RefreshType.REFRESH);
        assertState("manualTargetTemperature", celsius(19.5));
    }

    @Test
    void manualTargetStaysPendingUntilTheValveConfirmsIt() {
        when(account.getMode()).thenReturn("cloud");
        SonoffDeviceState state = device("""
                {"manTargetTemp":195,"curTargetTemp":195}
                """);
        handler.updateDevice(state);
        clearInvocations(callback);

        assertWrite("manualTargetTemperature", celsius(22), "manTargetTemp", new JsonPrimitive(220));
        assertState("manualTargetTemperature", celsius(22));
        verify(callback, never()).stateUpdated(eq(channel("targetTemperature")), any(State.class));
        clearInvocations(callback);

        handler.updateDevice(state.updateState(json("""
                {"params":{"curTargetTemp":205}}
                """)));
        assertState("targetTemperature", celsius(20.5));
        handler.updateDevice(state.updateState(json("""
                {"params":{"manTargetTemp":195}}
                """)));
        verify(callback, never()).stateUpdated(eq(channel("manualTargetTemperature")),
                argThat(value -> !celsius(22).equals(value)));
        clearInvocations(callback);

        handler.handleCommand(channel("manualTargetTemperature"), RefreshType.REFRESH);
        assertState("manualTargetTemperature", celsius(22));
        clearInvocations(callback);

        handler.updateDevice(state.updateState(json("""
                {"params":{"manTargetTemp":220}}
                """)));
        assertState("manualTargetTemperature", celsius(22));
        clearInvocations(callback);

        assertEquals(1, manualTargetExpirations.size());
        manualTargetExpirations.getFirst().run();
        verifyNoInteractions(callback);
    }

    @Test
    void onlyLatestPendingTargetCanExpireAndRestoresLastValveReport() {
        when(account.getMode()).thenReturn("cloud");
        SonoffDeviceState state = device("""
                {"manTargetTemp":195,"curTargetTemp":195}
                """);
        handler.updateDevice(state);
        clearInvocations(callback, account);

        ChannelUID manual = channel("manualTargetTemperature");
        handler.handleCommand(manual, celsius(21.5));
        handler.handleCommand(manual, celsius(22));
        handler.handleCommand(manual, celsius(21.2));
        assertState("manualTargetTemperature", celsius(21.5));
        assertState("manualTargetTemperature", celsius(22));
        verify(callback, never()).stateUpdated(manual, celsius(21.2));
        verify(account, times(2)).queueMessage(any());
        assertEquals(2, manualTargetExpirations.size());
        clearInvocations(callback);

        manualTargetExpirations.getFirst().run();
        verifyNoInteractions(callback);
        handler.updateDevice(state.updateState(json("""
                {"params":{"manTargetTemp":200}}
                """)));
        verify(callback, never()).stateUpdated(manual, celsius(20));
        clearInvocations(callback);

        manualTargetExpirations.getLast().run();
        assertState("manualTargetTemperature", celsius(20));
        verify(callback, never()).stateUpdated(eq(channel("targetTemperature")), any(State.class));
    }

    @ParameterizedTest
    @CsvSource({ "-7, -70", "-1.3, -13", "7, 70" })
    void encodesGen1CalibrationAsSignedIntegerTenthsAndRequestsReadBack(String correction, int rawValue) {
        var message = assertWrite("temperatureCorrection", new DecimalType(correction), "tempCorrection",
                new JsonPrimitive(rawValue));
        assertTrue(message.isSettingVerification());
    }

    @Test
    void convertsExplicitFahrenheitCorrectionAsADifference() {
        assertWrite("temperatureCorrection", new QuantityType<>("1.8 °F"), "tempCorrection", new JsonPrimitive(10));
    }

    @ParameterizedTest
    @CsvSource({ "4, 40", "7.5, 75", "35, 350" })
    void writesGen1FrostProtectionSetpointWithoutTurningOffTheValve(double target, int rawValue) {
        var message = assertWrite("frostProtectionTemperature", celsius(target), "ecoTargetTemp",
                new JsonPrimitive(rawValue));
        assertTrue(message.isSettingVerification());
    }

    @ParameterizedTest
    @CsvSource({ "childLock, childLock", "windowDetection, windowSwitch" })
    void encodesGen1BooleanSettingsAndRequestsReadBack(String channelID, String parameter) {
        var message = assertWrite(channelID, OnOffType.ON, parameter, new JsonPrimitive(true));
        assertTrue(message.isSettingVerification());
    }

    @ParameterizedTest
    @CsvSource({ "ON, true", "OFF, false" })
    void encodesAdaptiveModeAsBoolean(OnOffType command, boolean enabled) {
        assertTrue(assertWrite("adaptiveMode", command, "smartTemControl", new JsonPrimitive(enabled))
                .isSettingVerification());
    }

    @Test
    void doesNotPublishOrWriteTheRemovedScreenOrientation() {
        when(account.getMode()).thenReturn("cloud");
        SonoffDeviceState state = device("{\"direction\":\"90\"}");
        handler.updateDevice(state);
        handler.updateVerifiedSetting(state, "direction");
        handler.handleCommand(channel("screenOrientation"), new DecimalType(90));
        handler.handleCommand(channel("screenOrientation"), RefreshType.REFRESH);

        assertFalse(state.getTrvzbChannels().containsKey("screenOrientation"));
        verify(callback, never()).stateUpdated(eq(channel("screenOrientation")), any(State.class));
        verify(account, never()).queueMessage(any());
    }

    @Test
    void encodesOpeningLimitAsAnIntegerFromANumber() {
        var message = assertWrite("valveOpeningSetting", new DecimalType(0), "openPercent", new JsonPrimitive(0));
        assertTrue(message.isSettingVerification());
    }

    @Test
    void encodesClosingLimitAsAnIntegerFromAPercentageQuantity() {
        var message = assertWrite("valveClosingSetting", new QuantityType<>(100, Units.PERCENT), "closePercent",
                new JsonPrimitive(100));
        assertTrue(message.isSettingVerification());
    }

    @Test
    void gen1SettingsWaitForReportsAndPublishOnlyTheSettingThatWasReadBack() {
        when(account.getMode()).thenReturn("cloud");
        SonoffDeviceState state = device("""
                {"ecoTargetTemp":60,"openPercent":20,"closePercent":30,"tempCorrection":-2,"curTargetTemp":211}
                """);
        handler.updateDevice(state);
        clearInvocations(callback);

        assertTrue(assertWrite("frostProtectionTemperature", celsius(31.5), "ecoTargetTemp", new JsonPrimitive(315))
                .isSettingVerification());
        verifyNoInteractions(callback);
        assertTrue(manualTargetExpirations.isEmpty());

        handler.updateVerifiedSetting(state.updateState(json("""
                {"params":{"ecoTargetTemp":315}}
                """)), "ecoTargetTemp");

        assertState("frostProtectionTemperature", celsius(31.5));
        verifyNoMoreInteractions(callback);
    }

    @Test
    void rejectsUnsupportedOrientationAndInvalidTravelLimits() {

        handler.handleCommand(channel("valveOpeningSetting"), new DecimalType(-1));
        handler.handleCommand(channel("valveClosingSetting"), new DecimalType(101));
        handler.handleCommand(channel("valveOpeningSetting"), new QuantityType<>(22.5, Units.PERCENT));
        handler.handleCommand(channel("valveClosingSetting"), celsius(20));

        verify(account, never()).queueMessage(any());
    }

    @Test
    void rejectsOutOfRangeSetpointUnknownModesAndWritesToReadOnlyState() {
        handler.handleCommand(channel("manualTargetTemperature"), celsius(3.5));
        handler.handleCommand(channel("manualTargetTemperature"), celsius(35.5));
        handler.handleCommand(channel("frostProtectionTemperature"), celsius(3.5));
        handler.handleCommand(channel("mode"), new StringType("UNKNOWN"));
        handler.handleCommand(channel("mode"), new StringType("TIMER"));
        handler.handleCommand(channel("targetTemperature"), celsius(20));
        handler.handleCommand(channel("timerTargetTemperature"), celsius(20));
        handler.handleCommand(channel("fault"), new DecimalType(1));

        verify(account, never()).queueMessage(any());
    }

    @Test
    void reportsTimerTargetAndFaultAndClearsTimerTargetOnZero() {
        when(account.getMode()).thenReturn("cloud");
        SonoffDeviceState state = device("""
                {"timerTargetTemp":205,"ecoTargetTemp":70,"fault":3,"smartTemControl":true}
                """);
        handler.updateDevice(state);
        assertState("timerTargetTemperature", celsius(20.5));
        assertState("frostProtectionTemperature", celsius(7));
        assertState("fault", new DecimalType(3));
        assertState("adaptiveMode", OnOffType.ON);

        clearInvocations(callback);
        handler.updateDevice(state.updateState(json("""
                {"params":{"timerTargetTemp":0,"fault":0}}
                """)));
        assertState("timerTargetTemperature", UnDefType.UNDEF);
        assertState("fault", new DecimalType(0));
    }

    private SonoffCommandMessage assertWrite(String id, Command command, String key, JsonPrimitive value) {
        return assertWrite(id, command, Map.of(key, value));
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
        expectedParams.forEach((key, value) -> {
            assertTrue(wire.has(key), key);
            assertEquals(value.toString(), wire.get(key).toString(), key);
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
                {"deviceid":"test-trv","devicekey":"unused","name":"Test valve","brandName":"SONOFF",
                 "productModel":"TRVZB","extra":{"uiid":7017},"online":true}
                """);
        report.add("params", json(params));
        return new SonoffDeviceState(report);
    }

    private static JsonObject json(String value) {
        return JsonParser.parseString(value).getAsJsonObject();
    }
}
