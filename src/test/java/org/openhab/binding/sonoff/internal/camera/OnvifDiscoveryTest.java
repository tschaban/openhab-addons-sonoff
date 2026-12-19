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
import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Set;

import org.junit.jupiter.api.Test;

/**
 * Tests untrusted WS-Discovery replies without relying on multicast networking.
 *
 * @author tschaban/SmartnyDom - Initial contribution
 */
class OnvifDiscoveryTest {
    private static final String MESSAGE = "urn:uuid:12345678-1234-1234-1234-123456789012";

    @Test
    void acceptsOnlyCorrelatedReplyForExpectedHost() throws IOException {
        String reply = reply(MESSAGE, "http://192.0.2.5/onvif/device_service http://192.0.2.6/wrong");
        assertEquals(Set.of(URI.create("http://192.0.2.5/onvif/device_service")), parse(reply));
        assertTrue(parse(reply("urn:uuid:different", "http://192.0.2.5/onvif/device_service")).isEmpty());
        assertTrue(parse(reply(MESSAGE, "http://user:password@192.0.2.5/device ftp://192.0.2.5/device")).isEmpty());
    }

    @Test
    void recognizesDifferentEndpointsAsAmbiguous() throws IOException {
        assertEquals(2, parse(reply(MESSAGE, "http://192.0.2.5/one http://192.0.2.5/two")).size());
    }

    @Test
    void rejectsExternalEntitiesAndInvalidTimeout() throws IOException {
        String xml = "<!DOCTYPE s:Envelope [<!ENTITY x SYSTEM 'file:///not-accessible'>]>" + reply(MESSAGE, "&x;");
        assertThrows(IOException.class, () -> parse(xml));
        InetAddress camera = InetAddress.getByName("192.0.2.5");
        assertThrows(IllegalArgumentException.class, () -> OnvifDiscovery.discover(camera, Duration.ofSeconds(6)));
    }

    private static Set<URI> parse(String xml) throws IOException {
        byte[] bytes = xml.getBytes(StandardCharsets.UTF_8);
        return OnvifDiscovery.parseReply(bytes, 0, bytes.length, MESSAGE, InetAddress.getByName("192.0.2.5"));
    }

    private static String reply(String relatesTo, String addresses) {
        return "<s:Envelope xmlns:s=\"http://www.w3.org/2003/05/soap-envelope\" "
                + "xmlns:a=\"http://schemas.xmlsoap.org/ws/2004/08/addressing\" "
                + "xmlns:d=\"http://schemas.xmlsoap.org/ws/2005/04/discovery\"><s:Header><a:RelatesTo>" + relatesTo
                + "</a:RelatesTo><a:Action>http://schemas.xmlsoap.org/ws/2005/04/discovery/ProbeMatches"
                + "</a:Action></s:Header><s:Body><d:ProbeMatches><d:ProbeMatch><d:XAddrs>" + addresses
                + "</d:XAddrs></d:ProbeMatch></d:ProbeMatches></s:Body></s:Envelope>";
    }
}
