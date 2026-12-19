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
package org.openhab.binding.sonoff.internal.camera;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.slf4j.LoggerFactory;

import com.sun.net.httpserver.HttpServer;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * Ensures useful ONVIF diagnostics do not disclose the camera credentials or address.
 *
 * @author tschaban/SmartnyDom - Initial contribution
 */
@Isolated
class OnvifDiagnosticsTest {
    @Test
    void reportsHttpStatusWithoutCredentialsOrEndpoint() throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger(OnvifCameraClient.class);
        Level previous = logger.getLevel();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.DEBUG);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/private-path", exchange -> {
            exchange.sendResponseHeaders(401, -1);
            exchange.close();
        });
        server.start();
        try {
            URI endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/private-path");
            try (OnvifCameraClient client = new OnvifCameraClient(endpoint, "private-user", "private-password")) {
                assertThrows(IOException.class, client::discover);
            }
            String messages = appender.list.stream().map(ILoggingEvent::getFormattedMessage)
                    .collect(java.util.stream.Collectors.joining("\n"));
            assertTrue(messages.contains("GetCapabilities failed with HTTP status 401"));
            assertFalse(messages.contains("private-user"));
            assertFalse(messages.contains("private-password"));
            assertFalse(messages.contains("private-path"));
            assertFalse(messages.contains("127.0.0.1"));
        } finally {
            server.stop(0);
            logger.detachAppender(appender);
            logger.setLevel(previous);
            appender.stop();
        }
    }
}
