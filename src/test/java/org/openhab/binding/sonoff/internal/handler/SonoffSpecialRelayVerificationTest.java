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

import java.util.Map;
import java.util.function.Function;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.openhab.binding.sonoff.internal.communication.SonoffCommandMessage;
import org.openhab.core.library.types.OnOffType;
import org.openhab.core.thing.ChannelUID;
import org.openhab.core.thing.Thing;
import org.openhab.core.thing.ThingUID;

class SonoffSpecialRelayVerificationTest {
    @Test
    void specializedRelayHandlersRequestVerificationWithoutAutomaticRetries() {
        Map<String, Function<Thing, SonoffBaseDeviceHandler>> factories = Map.ofEntries(
                Map.entry("5", SonoffSwitchPOWHandler::new), Map.entry("32", SonoffSwitchPOWR2Handler::new),
                Map.entry("15", SonoffSwitchTHHandler::new), Map.entry("181", SonoffSwitchTHHandler::new),
                Map.entry("138", SonoffSwitchSingleMiniHandler::new),
                Map.entry("190", SonoffSwitchPOWUgradedHandler::new), Map.entry("276", SonoffSwitchWS01Handler::new),
                Map.entry("7010", SonoffZigbeeSwitchSingleHandler::new),
                Map.entry("7029", SonoffZigbeeSwitchMultiHandler::new),
                Map.entry("7040", SonoffZigbeeSwitchMultiHandler::new));
        factories.forEach((id, factory) -> {
            Thing thing = mock(Thing.class);
            SonoffBaseDeviceHandler handler = spy(factory.apply(thing));
            doNothing().when(handler).queueMessage(any(SonoffCommandMessage.class));
            String channel = id.equals("7029") || id.equals("7040") ? "switch1" : "switch";
            handler.handleCommand(new ChannelUID(new ThingUID("sonoff", id, "test"), channel), OnOffType.ON);
            ArgumentCaptor<SonoffCommandMessage> sent = ArgumentCaptor.forClass(SonoffCommandMessage.class);
            verify(handler).queueMessage(sent.capture());
            assertTrue(sent.getValue().isRelayVerification(), id);
            assertFalse(sent.getValue().isRelayRetry(), id);
        });
    }
}
