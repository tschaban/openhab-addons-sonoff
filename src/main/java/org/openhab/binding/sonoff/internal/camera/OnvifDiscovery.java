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

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;

/**
 * Bounded WS-Discovery probe restricted to the already known address of one camera.
 *
 * @author tschaban/SmartnyDom - Initial contribution
 */
@NonNullByDefault
public final class OnvifDiscovery {
    private static final Logger LOGGER = LoggerFactory.getLogger(OnvifDiscovery.class);
    private static final String SOAP = "http://www.w3.org/2003/05/soap-envelope";
    private static final String WSA = "http://schemas.xmlsoap.org/ws/2004/08/addressing";
    private static final String WSD = "http://schemas.xmlsoap.org/ws/2005/04/discovery";
    private static final int MAX_RESPONSE = 65507;

    private OnvifDiscovery() {
    }

    /** Returns no endpoint when no matching reply is received; ambiguous endpoints fail closed. */
    public static Optional<URI> discover(InetAddress expectedAddress, Duration timeout) throws IOException {
        if (!(expectedAddress instanceof Inet4Address) || expectedAddress.isAnyLocalAddress()
                || expectedAddress.isMulticastAddress() || timeout.isNegative() || timeout.isZero()
                || timeout.compareTo(Duration.ofSeconds(5)) > 0) {
            throw new IllegalArgumentException("Expected a camera IPv4 address and a timeout of at most five seconds");
        }
        // Select the interface used to reach this camera rather than broadcasting credentials or probing every network.
        InetAddress local;
        try (DatagramSocket route = new DatagramSocket()) {
            route.connect(expectedAddress, 3702);
            local = route.getLocalAddress();
        }
        NetworkInterface network = NetworkInterface.getByInetAddress(local);
        if (network == null) {
            LOGGER.debug("ONVIF discovery could not determine a local network interface");
            throw new IOException("No local interface for camera discovery");
        }
        String messageId = "urn:uuid:" + UUID.randomUUID();
        byte[] probe = probe(messageId).getBytes(StandardCharsets.UTF_8);
        Set<URI> matches = new LinkedHashSet<>();
        long deadline = System.nanoTime() + timeout.toNanos();
        int replies = 0;
        try (MulticastSocket socket = new MulticastSocket(new InetSocketAddress(local, 0))) {
            socket.setNetworkInterface(network);
            socket.setTimeToLive(1);
            InetAddress multicast = InetAddress.getByName("239.255.255.250");
            socket.send(new DatagramPacket(probe, probe.length, multicast, 3702));
            byte[] buffer = new byte[MAX_RESPONSE];
            while (true) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new InterruptedIOException("ONVIF discovery interrupted");
                }
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    break;
                }
                socket.setSoTimeout((int) Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining)));
                DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                try {
                    socket.receive(packet);
                } catch (SocketTimeoutException e) {
                    break;
                }
                if (!expectedAddress.equals(packet.getAddress())) {
                    continue;
                }
                if (++replies > 128) {
                    LOGGER.debug("ONVIF discovery rejected excessive replies");
                    throw new IOException("Too many ONVIF discovery replies");
                }
                matches.addAll(parseReply(packet.getData(), packet.getOffset(), packet.getLength(), messageId,
                        expectedAddress));
                if (matches.size() > 1) {
                    LOGGER.debug("ONVIF discovery found multiple endpoints and cannot choose safely");
                    throw new IOException("Ambiguous ONVIF discovery endpoints");
                }
            }
        }
        LOGGER.debug("ONVIF discovery completed: matching replies={}, endpoint found={}", replies, !matches.isEmpty());
        return matches.stream().findFirst();
    }

    static Set<URI> parseReply(byte[] bytes, int offset, int length, String messageId, InetAddress expectedAddress)
            throws IOException {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            Document document = factory.newDocumentBuilder().parse(new ByteArrayInputStream(bytes, offset, length));
            Element envelope = document.getDocumentElement();
            if (!SOAP.equals(envelope.getNamespaceURI()) || !"Envelope".equals(envelope.getLocalName())) {
                return Set.of();
            }
            NodeList headers = envelope.getElementsByTagNameNS(SOAP, "Header");
            NodeList bodies = envelope.getElementsByTagNameNS(SOAP, "Body");
            if (headers.getLength() != 1 || bodies.getLength() != 1) {
                return Set.of();
            }
            Element header = (Element) headers.item(0);
            if (!messageId.equals(singleText(header, WSA, "RelatesTo"))
                    || !(WSD + "/ProbeMatches").equals(singleText(header, WSA, "Action"))) {
                return Set.of();
            }
            Element body = (Element) bodies.item(0);
            NodeList responses = body.getElementsByTagNameNS(WSD, "ProbeMatches");
            if (responses.getLength() != 1) {
                return Set.of();
            }
            NodeList matches = ((Element) responses.item(0)).getElementsByTagNameNS(WSD, "ProbeMatch");
            Set<URI> result = new LinkedHashSet<>();
            for (int i = 0; i < matches.getLength(); i++) {
                Element match = (Element) matches.item(i);
                String addresses = singleText(match, WSD, "XAddrs");
                for (String value : addresses.split("\\s+")) {
                    try {
                        URI uri = new URI(value);
                        if (uri.getHost() != null && uri.getHost().equals(expectedAddress.getHostAddress())
                                && uri.getUserInfo() == null && uri.getFragment() == null
                                && ("http".equalsIgnoreCase(uri.getScheme())
                                        || "https".equalsIgnoreCase(uri.getScheme()))) {
                            result.add(uri.normalize());
                        }
                    } catch (URISyntaxException ignored) {
                        // Ignore malformed, untrusted discovery data.
                    }
                }
            }
            return result;
        } catch (ParserConfigurationException | SAXException e) {
            throw new IOException("Invalid WS-Discovery reply", e);
        }
    }

    private static String singleText(Element parent, String namespace, String name) {
        NodeList nodes = parent.getElementsByTagNameNS(namespace, name);
        return nodes.getLength() == 1 ? nodes.item(0).getTextContent().trim() : "";
    }

    private static String probe(String messageId) {
        return "<s:Envelope xmlns:s=\"" + SOAP + "\" xmlns:a=\"" + WSA + "\" xmlns:d=\"" + WSD
                + "\" xmlns:dn=\"http://www.onvif.org/ver10/network/wsdl\"><s:Header><a:MessageID>" + messageId
                + "</a:MessageID><a:To s:mustUnderstand=\"1\">urn:schemas-xmlsoap-org:ws:2005:04:discovery</a:To>"
                + "<a:Action s:mustUnderstand=\"1\">" + WSD + "/Probe</a:Action></s:Header><s:Body>"
                + "<d:Probe><d:Types>dn:NetworkVideoTransmitter</d:Types></d:Probe></s:Body></s:Envelope>";
    }
}
