/*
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
package org.openhab.binding.sonoff.internal.connection;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import org.eclipse.jetty.websocket.api.Callback;
import org.eclipse.jetty.websocket.api.Session;
import org.eclipse.jetty.websocket.client.WebSocketClient;
import org.junit.jupiter.api.Test;

/**
 * Tests the WebSocket connection callbacks.
 *
 * @author tschaban/SmartnyDom - Initial contribution
 */
class SonoffWebSocketConnectionTest {
    @Test
    void sendsAndReceivesMessagesThroughSession() {
        var listener = mock(SonoffWebSocketConnectionListener.class);
        var client = mock(WebSocketClient.class);
        var session = mock(Session.class);
        var connection = new SonoffWebSocketConnection(listener, client);
        connection.onConnect(session);
        verify(listener).websocketConnected(true);
        connection.sendPing();
        verify(session).sendText(eq("ping"), any(Callback.class));
        connection.onMessage("{\"error\":0,\"hbInterval\":145}");
        verify(listener).webSocketLoggedIn(true);
        connection.onMessage("{\"deviceid\":\"abc\"}");
        verify(listener).websocketMessage("{\"deviceid\":\"abc\"}");
        connection.onClose(1000, "closed");
        verify(listener).websocketConnected(false);
    }
}
