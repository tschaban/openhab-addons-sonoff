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

import org.junit.jupiter.api.Test;
import org.openhab.core.library.types.OnOffType;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

class SonoffDeviceStatePartialTest {
    private static JsonObject json(String value) {
        return JsonParser.parseString(value).getAsJsonObject();
    }

    private static SonoffDeviceState device(String params) {
        return new SonoffDeviceState(json("{\"deviceid\":\"test\",\"devicekey\":\"key\",\"name\":\"Relay\","
                + "\"brandName\":\"Sonoff\",\"productModel\":\"test\",\"extra\":{\"uiid\":1}," + "\"params\":" + params
                + "}"));
    }

    @Test
    void nullParamsStillAppliesOnlineAndPreservesPreviousSwitch() {
        SonoffDeviceState state = device("{\"switch\":\"on\"}");
        assertDoesNotThrow(() -> state.updateState(json("{\"online\":false,\"params\":null}")));
        assertFalse(state.getCloud());
        assertEquals(OnOffType.ON, state.getParameters().getSwitch0());
    }

    @Test
    void missingAndWrongShapeParamsPreserveStateAndAllowLaterRecovery() {
        SonoffDeviceState state = device("{\"switch\":\"on\"}");
        assertDoesNotThrow(() -> state.updateState(json("{\"online\":true}")));
        assertDoesNotThrow(() -> state.updateState(json("{\"params\":[]}")));
        assertEquals(OnOffType.ON, state.getParameters().getSwitch0());
        state.updateState(json("{\"params\":{\"switch\":\"off\"}}"));
        assertEquals(OnOffType.OFF, state.getParameters().getSwitch0());
    }

    @Test
    void constructorAcceptsNullOrMissingParams() {
        assertDoesNotThrow(() -> device("null"));
        JsonObject withoutParams = json("{\"deviceid\":\"test\",\"devicekey\":\"key\",\"name\":\"Relay\","
                + "\"brandName\":\"Sonoff\",\"productModel\":\"test\",\"extra\":{\"uiid\":1}}");
        assertDoesNotThrow(() -> new SonoffDeviceState(withoutParams));
    }

    @Test
    void invalidConnectivityFieldsDoNotEraseKnownValues() {
        SonoffDeviceState state = device("{}");
        state.updateState(json("{\"online\":true,\"ipaddress\":\"192.0.2.1\"}"));
        assertDoesNotThrow(
                () -> state.updateState(json("{\"online\":null,\"ipaddress\":null," + "\"params\":{\"online\":{}}}")));
        assertTrue(state.getCloud());
        assertEquals("192.0.2.1", state.getIpAddress().toString());
    }

    @Test
    void nonnumericCameraPowerDoesNotBlockOtherFields() {
        JsonObject camera = json("{\"deviceid\":\"test\",\"devicekey\":\"key\",\"name\":\"Camera\","
                + "\"brandName\":\"Sonoff\",\"productModel\":\"test\",\"extra\":{\"uiid\":279},"
                + "\"params\":{\"power\":\"on\",\"switch\":\"on\"}}");
        SonoffDeviceState state = assertDoesNotThrow(() -> new SonoffDeviceState(camera));
        assertEquals(OnOffType.ON, state.getParameters().getSwitch0());
        assertDoesNotThrow(() -> state.updateState(json("{\"params\":{\"power\":\"100\",\"switch\":\"off\"}}")));
        assertEquals(OnOffType.OFF, state.getParameters().getSwitch0());
        assertEquals(1.0, state.getParameters().getPower().doubleValue(), 0.001);
    }

    @Test
    void nestedNullsDoNotEraseStateOrPreventSubsequentValidUpdate() {
        SonoffDeviceState state = device("{\"switch\":\"on\"}");
        for (String params : new String[] { "{\"switch\":null}", "{\"switches\":null}",
                "{\"switches\":[null,{\"outlet\":null,\"switch\":null}]}", "{\"doorsensors\":null}" }) {
            assertDoesNotThrow(() -> state.updateState(json("{\"params\":" + params + "}")), params);
            assertEquals(OnOffType.ON, state.getParameters().getSwitch0());
        }
        state.updateState(json("{\"params\":{\"switch\":\"off\"}}"));
        assertEquals(OnOffType.OFF, state.getParameters().getSwitch0());
    }

    @Test
    void invalidOutletDoesNotBlockAnotherValidOutlet() {
        SonoffDeviceState state = device("{\"switch\":\"on\"}");
        state.updateState(json("{\"params\":{\"switches\":[{\"outlet\":null,\"switch\":\"off\"},"
                + "{\"outlet\":1,\"switch\":\"on\"}]}}"));
        assertEquals(OnOffType.ON, state.getParameters().getSwitch0());
        assertEquals(OnOffType.ON, state.getParameters().getSwitch1());
    }

    @Test
    void nullContactAndTamperPreserveExistingValuesAndDoNotBlockSwitchUpdate() {
        SonoffDeviceState state = device("{\"lock\":1,\"split\":1,\"switch\":\"on\"}");
        var contact = state.getParameters().getContact0();
        var tamper = state.getParameters().getTamper();
        assertDoesNotThrow(
                () -> state.updateState(json("{\"params\":{\"lock\":null,\"split\":null," + "\"switch\":\"off\"}}")));
        assertEquals(contact, state.getParameters().getContact0());
        assertEquals(tamper, state.getParameters().getTamper());
        assertEquals(OnOffType.OFF, state.getParameters().getSwitch0());
    }

    @Test
    void malformedCircuitBreakerSwitchPreservesKnownState() {
        JsonObject breaker = json("{\"deviceid\":\"test\",\"devicekey\":\"key\",\"name\":\"Breaker\","
                + "\"brandName\":\"Sonoff\",\"productModel\":\"test\",\"extra\":{\"uiid\":226},"
                + "\"params\":{\"switch\":true}}");
        SonoffDeviceState state = new SonoffDeviceState(breaker);
        assertEquals(OnOffType.ON, state.getParameters().getSwitch0());
        for (String invalid : new String[] { "\"invalid\"", "7", "null", "{}" }) {
            assertDoesNotThrow(() -> state.updateState(json("{\"params\":{\"switch\":" + invalid + "}}")));
            assertEquals(OnOffType.ON, state.getParameters().getSwitch0(), invalid);
        }
        state.updateState(json("{\"params\":{\"switch\":false}}"));
        assertEquals(OnOffType.OFF, state.getParameters().getSwitch0());
    }
}
