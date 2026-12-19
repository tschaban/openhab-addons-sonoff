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

import static org.mockito.Mockito.*;

import java.util.Map;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.junit.jupiter.api.Test;
import org.openhab.core.library.types.DateTimeType;
import org.openhab.core.library.types.DecimalType;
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
import org.openhab.core.types.RefreshType;

import com.google.gson.JsonParser;

/**
 * Tests the reported measurements of the SNZB-02UL through the shared Zigbee sensor handler.
 *
 * @author tschaban/SmartnyDom - Initial contribution
 */
@NonNullByDefault
class SonoffZigbeeTemperatureHumiditySensorHandlerTest {
    private static final String DEVICE_ID = "test-sensor";
    private static final ThingTypeUID THING_TYPE = new ThingTypeUID("sonoff", "7062");
    private static final ThingUID THING_UID = new ThingUID(THING_TYPE, DEVICE_ID);

    @Test
    void publishesMeasurementsAndPreservesFieldsOmittedFromPartialReports() {
        var callback = mock(ThingHandlerCallback.class);
        var handler = createHandler(callback);
        var state = deviceState();

        handler.updateDevice(state);

        verify(callback).stateUpdated(channel("temperature"), new QuantityType<>(19.90, SIUnits.CELSIUS));
        verify(callback).stateUpdated(channel("temperatureMin"), new QuantityType<>(19, SIUnits.CELSIUS));
        verify(callback).stateUpdated(channel("temperatureAvg"), new QuantityType<>(19.50, SIUnits.CELSIUS));
        verify(callback).stateUpdated(channel("temperatureMax"), new QuantityType<>(20, SIUnits.CELSIUS));
        verify(callback).stateUpdated(channel("humidity"), new QuantityType<>(33.80, Units.PERCENT));
        verify(callback).stateUpdated(channel("humidityMin"), new QuantityType<>(33, Units.PERCENT));
        verify(callback).stateUpdated(channel("humidityAvg"), new QuantityType<>(33.50, Units.PERCENT));
        verify(callback).stateUpdated(channel("humidityMax"), new QuantityType<>(34, Units.PERCENT));
        verify(callback).stateUpdated(channel("battery"), new QuantityType<>(100, Units.PERCENT));
        verify(callback).stateUpdated(channel("cloudOnline"), new StringType("Connected"));
        verify(callback).stateUpdated(channel("trigTime"), new DateTimeType("2024-01-01T00:00:00Z"));

        clearInvocations(callback);
        state.updateState(JsonParser.parseString("""
                {"params":{"humidity":"3390"}}
                """).getAsJsonObject());
        handler.updateDevice(state);

        verify(callback).stateUpdated(channel("humidity"), new QuantityType<>(33.90, Units.PERCENT));
        verify(callback).stateUpdated(channel("temperature"), new QuantityType<>(19.90, SIUnits.CELSIUS));
        verify(callback).stateUpdated(channel("humidityAvg"), new QuantityType<>(33.50, Units.PERCENT));
        verify(callback).stateUpdated(channel("battery"), new QuantityType<>(100, Units.PERCENT));
    }

    @Test
    void linkingAnItemPublishesOnlyItsCachedChannel() {
        var callback = mock(ThingHandlerCallback.class);
        var account = mock(SonoffAccountHandler.class);
        var handler = createHandler(callback);
        handler.account = account;
        handler.deviceid = DEVICE_ID;
        when(account.getMode()).thenReturn("mixed");
        when(account.getState(DEVICE_ID)).thenReturn(deviceState());

        handler.channelLinked(channel("temperature"));

        verify(callback).stateUpdated(channel("temperature"), new QuantityType<>(19.90, SIUnits.CELSIUS));
        verifyNoMoreInteractions(callback);
        verify(account).getMode();
        verify(account).getState(DEVICE_ID);
        verifyNoMoreInteractions(account);
    }

    @Test
    void refreshWithNoCachedStateAndOrdinaryCommandsDoNotPublish() {
        var callback = mock(ThingHandlerCallback.class);
        var account = mock(SonoffAccountHandler.class);
        var handler = createHandler(callback);
        handler.account = account;
        handler.deviceid = DEVICE_ID;

        handler.handleCommand(channel("temperature"), new DecimalType("20"));

        verifyNoInteractions(account, callback);
        when(account.getMode()).thenReturn("cloud");

        handler.handleCommand(channel("temperature"), RefreshType.REFRESH);

        verify(account).getState(DEVICE_ID);
        verifyNoInteractions(callback);
    }

    private static SonoffZigbeeDeviceTemperatureHumiditySensorHandler createHandler(ThingHandlerCallback callback) {
        var channelTypes = Map.ofEntries(Map.entry("temperature", "Number:Temperature"),
                Map.entry("temperatureMin", "Number:Temperature"), Map.entry("temperatureAvg", "Number:Temperature"),
                Map.entry("temperatureMax", "Number:Temperature"), Map.entry("humidity", "Number:Dimensionless"),
                Map.entry("humidityMin", "Number:Dimensionless"), Map.entry("humidityAvg", "Number:Dimensionless"),
                Map.entry("humidityMax", "Number:Dimensionless"), Map.entry("battery", "Number:Dimensionless"),
                Map.entry("cloudOnline", "String"), Map.entry("trigTime", "DateTime"));
        Thing thing = ThingBuilder.create(THING_TYPE, THING_UID).withChannels(channelTypes.entrySet().stream()
                .map(entry -> ChannelBuilder.create(channel(entry.getKey()), entry.getValue()).build()).toList())
                .build();
        var handler = new SonoffZigbeeDeviceTemperatureHumiditySensorHandler(thing);
        handler.setCallback(callback);
        return handler;
    }

    private static SonoffDeviceState deviceState() {
        return new SonoffDeviceState(JsonParser.parseString("""
                {"deviceid":"test-sensor","devicekey":"unused","name":"Test sensor","brandName":"SONOFF",
                 "productModel":"SNZB-02UL","extra":{"uiid":7062},"online":true,
                 "params":{"temperature":1990,"temperatureMin":1900,"temperatureAvg":1950,"temperatureMax":2000,
                 "humidity":"3380","humidityMin":3300,"humidityAvg":3350,"humidityMax":3400,"battery":100,
                 "key":0,"trigTime":"1704067200000"}}
                """).getAsJsonObject());
    }

    private static ChannelUID channel(String id) {
        return new ChannelUID(THING_UID, id);
    }
}
