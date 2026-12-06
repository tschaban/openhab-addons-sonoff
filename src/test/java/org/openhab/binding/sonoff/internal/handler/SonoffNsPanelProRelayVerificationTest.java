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
import static org.mockito.Mockito.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.openhab.binding.sonoff.internal.communication.SonoffCommandMessage;
import org.openhab.binding.sonoff.internal.config.DeviceConfig;
import org.openhab.binding.sonoff.internal.dto.commands.MultiSwitch;
import org.openhab.core.library.types.OnOffType;
import org.openhab.core.library.types.StringType;
import org.openhab.core.thing.Bridge;
import org.openhab.core.thing.ChannelUID;
import org.openhab.core.thing.ThingUID;
import org.openhab.core.types.RefreshType;
import org.openhab.core.types.State;

class SonoffNsPanelProRelayVerificationTest {
    private static class TestHandler extends SonoffNsPanelProRelayHandler {
        final DeviceConfig config = new DeviceConfig();
        final List<SonoffCommandMessage> messages = new ArrayList<>();
        final Map<String, State> updates = new HashMap<>();

        TestHandler() {
            super(mock(Bridge.class));
        }

        @Override
        public <T> T getConfigAs(Class<T> type) {
            return type.cast(config);
        }

        @Override
        public void queueMessage(SonoffCommandMessage message) {
            messages.add(message);
        }

        @Override
        protected void updateState(String channel, State state) {
            updates.put(channel, state);
        }
    }

    private static ChannelUID channel(String name) {
        return new ChannelUID(new ThingUID("sonoff", "278", "test"), name);
    }

    @Test
    void explicitOnOffCommandsVerifyCorrectOutletWithoutRetry() {
        TestHandler handler = new TestHandler();
        handler.config.retryUnconfirmedRelayCommands = true;
        handler.handleCommand(channel("switch0"), OnOffType.ON);
        handler.handleCommand(channel("switch1"), OnOffType.OFF);
        assertEquals(2, handler.messages.size());
        for (int outlet = 0; outlet < 2; outlet++) {
            SonoffCommandMessage message = handler.messages.get(outlet);
            assertTrue(message.isRelayVerification());
            assertFalse(message.isRelayRetry(), "Pulse-capable relays must not automatically retry");
            MultiSwitch params = (MultiSwitch) message.getParams();
            assertEquals(outlet, params.getSwitches().get(0).getOutlet().intValue());
            assertEquals(outlet == 0 ? "on" : "off", params.getSwitches().get(0).getSwitch());
        }
    }

    @Test
    void unsupportedCommandAndRefreshAreNotMarkedForVerification() {
        TestHandler handler = new TestHandler();
        handler.handleCommand(channel("switch0"), new StringType("toggle"));
        handler.handleCommand(channel("switch0"), RefreshType.REFRESH);
        assertTrue(handler.messages.stream().noneMatch(SonoffCommandMessage::isRelayVerification));
    }

    @Test
    void verifiedStateAndStatusUpdateOnlyTheirOutlet() {
        TestHandler handler = new TestHandler();
        SonoffDeviceState state = mock(SonoffDeviceState.class);
        SonoffDeviceStateParameters params = mock(SonoffDeviceStateParameters.class);
        when(state.getParameters()).thenReturn(params);
        when(params.getSwitch1()).thenReturn(OnOffType.ON);
        handler.updateVerifiedRelay(state, 1);
        handler.updateRelayVerification(1, "VERIFIED");
        assertEquals(OnOffType.ON, handler.updates.get("switch1"));
        assertEquals(new StringType("VERIFIED"), handler.updates.get("commandStatus1"));
        assertFalse(handler.updates.containsKey("switch0"));
        assertFalse(handler.updates.containsKey("commandStatus0"));
    }
}
