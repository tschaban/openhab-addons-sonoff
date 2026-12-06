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

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.eclipse.jetty.client.HttpClient;
import org.eclipse.jetty.websocket.client.WebSocketClient;
import org.junit.jupiter.api.Test;
import org.mockito.MockedConstruction;
import org.openhab.binding.sonoff.internal.communication.SonoffCommunicationManager;
import org.openhab.binding.sonoff.internal.config.AccountConfig;
import org.openhab.binding.sonoff.internal.connection.SonoffConnectionManager;
import org.openhab.core.thing.Bridge;
import org.openhab.core.thing.ThingStatus;
import org.openhab.core.thing.ThingStatusDetail;
import org.openhab.core.thing.ThingUID;

class SonoffAccountMixedLifecycleTest {
    private static class TestHandler extends SonoffAccountHandler {
        private final AccountConfig config;
        private volatile ThingStatus status = ThingStatus.UNKNOWN;
        private final BlockingQueue<ThingStatus> statusEvents = new LinkedBlockingQueue<>();

        TestHandler(Bridge bridge, AccountConfig config) {
            super(bridge, mock(WebSocketClient.class), mock(HttpClient.class));
            this.config = config;
        }

        @Override
        public <T> T getConfigAs(Class<T> type) {
            return type.cast(config);
        }

        @Override
        protected void updateStatus(ThingStatus status) {
            this.status = status;
            statusEvents.add(status);
        }

        @Override
        protected void updateStatus(ThingStatus status, ThingStatusDetail detail, String description) {
            this.status = status;
            statusEvents.add(status);
        }
    }

    @Test
    void mixedPartialLossKeepsCommandsRunningAndFullLossRecovers() throws InterruptedException {
        Bridge bridge = mock(Bridge.class);
        when(bridge.getUID()).thenReturn(new ThingUID("sonoff", "account", "test"));
        AccountConfig config = new AccountConfig();
        config.accessmode = "mixed";
        try (MockedConstruction<SonoffCommunicationManager> managers = mockConstruction(
                SonoffCommunicationManager.class, (manager, context) -> doAnswer(call -> {
                    call.getArgument(0, Runnable.class).run();
                    return null;
                }).when(manager).afterRetirement(any(Runnable.class), any()));
                MockedConstruction<SonoffConnectionManager> connections = mockConstruction(
                        SonoffConnectionManager.class)) {
            TestHandler handler = new TestHandler(bridge, config);
            handler.initialize();
            SonoffCommunicationManager manager = managers.constructed().get(0);
            SonoffConnectionManager connection = connections.constructed().get(0);
            verify(connection, timeout(10000)).start(anyString(), anyString(), anyString(), anyString(), eq("mixed"));

            handler.isConnected(true, true);
            assertEquals(ThingStatus.ONLINE, handler.statusEvents.poll(5, TimeUnit.SECONDS));
            handler.isConnected(true, false);
            assertEquals(ThingStatus.ONLINE, handler.statusEvents.poll(5, TimeUnit.SECONDS));
            handler.isConnected(false, true);
            assertEquals(ThingStatus.ONLINE, handler.statusEvents.poll(5, TimeUnit.SECONDS));
            verify(manager, times(3)).startRunning();
            assertEquals(ThingStatus.ONLINE, handler.status);
            verify(manager, never()).stopRunning();

            handler.isConnected(false, false);
            assertEquals(ThingStatus.OFFLINE, handler.statusEvents.poll(5, TimeUnit.SECONDS));
            assertEquals(ThingStatus.OFFLINE, handler.status);
            verify(manager, times(1)).stopRunning();

            handler.isConnected(false, true);
            assertEquals(ThingStatus.ONLINE, handler.statusEvents.poll(5, TimeUnit.SECONDS));
            verify(manager, times(4)).startRunning();
            assertEquals(ThingStatus.ONLINE, handler.status);
            handler.dispose();
        }
    }
}
