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
package org.openhab.binding.sonoff.internal.camera;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

/**
 * Tests ONVIF requests against a local simulated camera, not a physical device.
 *
 * @author tschaban/SmartnyDom - Initial contribution
 */
class OnvifCameraClientTest {
    private HttpServer server;
    private URI service;
    private final List<String> requests = java.util.Collections.synchronizedList(new ArrayList<>());
    private boolean foreignMedia;
    private volatile String streamAddress = "rtsp://user:secret@127.0.0.1:554/av_stream0/main";
    private int eventPolls;
    private String eventTopic = "RuleEngine/CellMotionDetector/Motion";
    private String eventField = "IsMotion";
    private String eventSourceField = "VideoSource";
    private String forcedEventValue;
    private boolean shortPullLease;
    private int expiredPullStatus;
    private boolean rejectReplacement;
    private int subscriptions;

    @BeforeEach
    void startCamera() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        service = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/onvif/device_service");
        server.createContext("/", exchange -> {
            String request = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            requests.add(request);
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            String response;
            if (request.contains("GetCapabilities")) {
                String media = foreignMedia ? "http://example.invalid/media" : base + "/media";
                response = "<tt:Media><tt:XAddr>" + media + "</tt:XAddr></tt:Media>" + "<tt:PTZ><tt:XAddr>" + base
                        + "/ptz</tt:XAddr></tt:PTZ>" + "<tt:Events><tt:XAddr>" + base
                        + "/events</tt:XAddr></tt:Events>";
            } else if (request.contains("CreatePullPointSubscription")) {
                response = "<tev:SubscriptionReference><wsa:Address>" + base + "/subscription/" + ++subscriptions
                        + "</wsa:Address></tev:SubscriptionReference>";
            } else if (request.contains("PullMessages")) {
                if (expiredPullStatus > 0 && eventPolls > 0
                        && (exchange.getRequestURI().getPath().endsWith("/1") || rejectReplacement)) {
                    if (expiredPullStatus == 500) {
                        byte[] fault = ("<s:Envelope xmlns:s=\"http://www.w3.org/2003/05/soap-envelope\">"
                                + "<s:Body><s:Fault><s:Code><s:Value>s:Receiver</s:Value><s:Subcode>"
                                + "<s:Value xmlns:wsrf=\"http://docs.oasis-open.org/wsrf/r-2\">"
                                + "wsrf:ResourceUnknownFault</s:Value></s:Subcode></s:Code></s:Fault></s:Body>"
                                + "</s:Envelope>").getBytes(StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(500, fault.length);
                        try (var output = exchange.getResponseBody()) {
                            output.write(fault);
                        }
                    } else {
                        exchange.sendResponseHeaders(expiredPullStatus, -1);
                        exchange.close();
                    }
                    return;
                }
                String value = forcedEventValue == null ? (eventPolls++ == 0 ? "true" : "false") : forcedEventValue;
                response = "<wsnt:NotificationMessage><wsnt:Topic>tns1:" + eventTopic
                        + "</wsnt:Topic><tt:Message><tt:Source><tt:SimpleItem Name=\"" + eventSourceField
                        + "\" Value=\"one\"/>" + "</tt:Source><tt:Data><tt:SimpleItem Name=\"" + eventField
                        + "\" Value=\"" + value + "\"/></tt:Data></tt:Message></wsnt:NotificationMessage>";
                if (shortPullLease) {
                    response += "<tev:CurrentTime>2026-12-12T12:00:00Z</tev:CurrentTime>"
                            + "<tev:TerminationTime>2026-12-12T12:00:01Z</tev:TerminationTime>";
                }
            } else if (request.contains("GetProfiles")) {
                response = "<trt:Profiles token=\"fixed\"><tt:Name>Fixed</tt:Name></trt:Profiles>"
                        + "<trt:Profiles token=\"moving\"><tt:Name>Moving</tt:Name>"
                        + "<tt:PTZConfiguration/></trt:Profiles>";
            } else if (request.contains("GetStreamUri")) {
                response = "<tt:Uri>" + streamAddress + "</tt:Uri>";
            } else {
                response = "";
            }
            String envelope = "<s:Envelope xmlns:s=\"http://www.w3.org/2003/05/soap-envelope\" "
                    + "xmlns:tt=\"http://www.onvif.org/ver10/schema\" "
                    + "xmlns:trt=\"http://www.onvif.org/ver10/media/wsdl\" "
                    + "xmlns:tev=\"http://www.onvif.org/ver10/events/wsdl\" "
                    + "xmlns:wsa=\"http://www.w3.org/2005/08/addressing\" "
                    + "xmlns:wsnt=\"http://docs.oasis-open.org/wsn/b-2\" "
                    + "xmlns:tns1=\"http://www.onvif.org/ver10/topics\"><s:Body>" + response + "</s:Body></s:Envelope>";
            byte[] data = envelope.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, data.length);
            try (var output = exchange.getResponseBody()) {
                output.write(data);
            }
        });
        server.start();
    }

    @AfterEach
    void stopCamera() {
        server.stop(0);
    }

    @Test
    void discoversSeparateProfilesAndSendsPtz() throws Exception {
        try (OnvifCameraClient client = new OnvifCameraClient(service, "user", "secret")) {
            List<OnvifCameraClient.Profile> profiles = client.discover();
            assertEquals(2, profiles.size());
            assertEquals("fixed", profiles.get(0).token());
            assertFalse(profiles.get(0).ptz());
            assertEquals("moving", profiles.get(1).token());
            assertTrue(profiles.get(1).ptz());
            client.move("moving", 0.5, 0);
            client.stop("moving");
            assertTrue(requests.stream().anyMatch(x -> x.contains("ContinuousMove") && x.contains("moving")));
            assertTrue(requests.stream().anyMatch(x -> x.contains(":Stop>")));
            assertFalse(requests.stream().anyMatch(x -> x.contains("secret")));
        }
    }

    @Test
    void stripsRtspCredentialsAndRejectsOtherHosts() throws IOException {
        try (OnvifCameraClient client = new OnvifCameraClient(service, "user", "secret")) {
            client.discover();
            URI result = client.streamUri("moving");
            assertNull(result.getUserInfo());
            assertEquals("/av_stream0/main", result.getRawPath());
            streamAddress = "rtsp://user:secret@example.invalid:554/av_stream0/main";
            assertThrows(IOException.class, () -> client.streamUri("moving"));
            streamAddress = "http://user:secret@127.0.0.1:554/av_stream0/main";
            assertThrows(IOException.class, () -> client.streamUri("moving"));
        }
    }

    @Test
    void rejectsUntrustedServiceAndUseAfterClose() {
        foreignMedia = true;
        OnvifCameraClient client = new OnvifCameraClient(service, "user", "secret");
        assertThrows(IOException.class, client::discover);
        client.close();
        assertThrows(IOException.class, client::discover);
        assertThrows(IllegalArgumentException.class, () -> client.move("p", 2, 0));
    }

    @Test
    void cameraDescriptorIsWellFormedAndDefinesOnvifChannels() throws Exception {
        javax.xml.parsers.DocumentBuilderFactory factory = javax.xml.parsers.DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        try (var input = getClass().getResourceAsStream("/OH-INF/thing/zigbee-things.xml")) {
            assertNotNull(input);
            org.w3c.dom.Document document = factory.newDocumentBuilder().parse(input);
            org.w3c.dom.NodeList bridges = document.getElementsByTagNameNS("*", "bridge-type");
            org.w3c.dom.Element camera = null;
            for (int i = 0; i < bridges.getLength(); i++) {
                org.w3c.dom.Element candidate = (org.w3c.dom.Element) bridges.item(i);
                if ("279".equals(candidate.getAttribute("id"))) {
                    camera = candidate;
                    break;
                }
            }
            assertNotNull(camera);
            org.w3c.dom.NodeList channels = camera.getElementsByTagNameNS("*", "channel");
            java.util.Set<String> ids = new java.util.HashSet<>();
            for (int i = 0; i < channels.getLength(); i++) {
                ids.add(((org.w3c.dom.Element) channels.item(i)).getAttribute("id"));
            }
            assertTrue(ids.containsAll(
                    List.of("ptzControl", "motion", "person", "vehicle", "animal", "fixedStream", "ptzStream")));
            assertFalse(ids.contains("fixedSnapshot"));
            assertFalse(ids.contains("ptzSnapshot"));
            for (int i = 0; i < channels.getLength(); i++) {
                org.w3c.dom.Element channel = (org.w3c.dom.Element) channels.item(i);
                if (List.of("fixedStream", "ptzStream").contains(channel.getAttribute("id"))) {
                    assertEquals("camera-live-preview", channel.getAttribute("typeId"));
                }
            }
            org.w3c.dom.NodeList types = document.getElementsByTagNameNS("*", "channel-type");
            org.w3c.dom.Element preview = null;
            for (int i = 0; i < types.getLength(); i++) {
                org.w3c.dom.Element candidate = (org.w3c.dom.Element) types.item(i);
                if ("camera-live-preview".equals(candidate.getAttribute("id"))) {
                    preview = candidate;
                }
            }
            assertNotNull(preview);
            assertEquals("String", preview.getElementsByTagNameNS("*", "item-type").item(0).getTextContent());
            assertEquals("true", ((org.w3c.dom.Element) preview.getElementsByTagNameNS("*", "state").item(0))
                    .getAttribute("readOnly"));
            org.w3c.dom.NodeList parameters = camera.getElementsByTagNameNS("*", "parameter");
            org.w3c.dom.Element ffmpeg = null;
            for (int i = 0; i < parameters.getLength(); i++) {
                org.w3c.dom.Element candidate = (org.w3c.dom.Element) parameters.item(i);
                if ("ffmpegLocation".equals(candidate.getAttribute("name"))) {
                    ffmpeg = candidate;
                }
            }
            assertNotNull(ffmpeg);
            assertEquals("false", ffmpeg.getAttribute("required"));
            assertEquals("/usr/bin/ffmpeg", ffmpeg.getElementsByTagNameNS("*", "default").item(0).getTextContent());
        }
    }

    @Test
    void pullPointTranslatesMotionTransitions() throws Exception {
        try (OnvifCameraClient client = new OnvifCameraClient(service, "user", "secret")) {
            client.discover();
            assertEquals(List.of(new OnvifCameraClient.DetectionEvent(OnvifCameraClient.Detection.MOTION, true)),
                    client.pollEvents());
            assertEquals(List.of(new OnvifCameraClient.DetectionEvent(OnvifCameraClient.Detection.MOTION, false)),
                    client.pollEvents());
        }
    }

    @Test
    void pullPointTranslatesMotionAlarmState() throws Exception {
        eventTopic = "VideoSource/MotionAlarm";
        eventField = "State";
        try (OnvifCameraClient client = new OnvifCameraClient(service, "user", "secret")) {
            client.discover();
            assertEquals(List.of(new OnvifCameraClient.DetectionEvent(OnvifCameraClient.Detection.MOTION, true)),
                    client.pollEvents());
            assertEquals(List.of(new OnvifCameraClient.DetectionEvent(OnvifCameraClient.Detection.MOTION, false)),
                    client.pollEvents());
        }
    }

    @Test
    void pullPointTranslatesCameraCellMotionState() throws Exception {
        eventField = "State";
        try (OnvifCameraClient client = new OnvifCameraClient(service, "user", "secret")) {
            client.discover();
            assertEquals(List.of(new OnvifCameraClient.DetectionEvent(OnvifCameraClient.Detection.MOTION, true)),
                    client.pollEvents());
            assertEquals(List.of(new OnvifCameraClient.DetectionEvent(OnvifCameraClient.Detection.MOTION, false)),
                    client.pollEvents());
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({ "PeopleDetect,PERSON", "VehicleDetect,VEHICLE",
            "DogCatDetect,ANIMAL" })
    void pullPointTranslatesCameraDetectionTransitions(String topic, String detection) throws Exception {
        eventTopic = "RuleEngine/MyRuleDetector/" + topic;
        eventField = "State";
        eventSourceField = "VideoSourceConfigurationToken";
        var type = OnvifCameraClient.Detection.valueOf(detection);
        try (OnvifCameraClient client = new OnvifCameraClient(service, "user", "secret")) {
            client.discover();
            assertEquals(List.of(new OnvifCameraClient.DetectionEvent(type, true)), client.pollEvents());
            assertEquals(List.of(new OnvifCameraClient.DetectionEvent(type, false)), client.pollEvents());
        }
    }

    @Test
    void detectionsWithTheSameSourceRemainIndependent() throws Exception {
        eventField = "State";
        eventSourceField = "VideoSourceConfigurationToken";
        try (OnvifCameraClient client = new OnvifCameraClient(service, "user", "secret")) {
            client.discover();
            forcedEventValue = "true";
            eventTopic = "RuleEngine/MyRuleDetector/PeopleDetect";
            assertEquals(List.of(new OnvifCameraClient.DetectionEvent(OnvifCameraClient.Detection.PERSON, true)),
                    client.pollEvents());
            eventTopic = "RuleEngine/MyRuleDetector/VehicleDetect";
            assertEquals(List.of(new OnvifCameraClient.DetectionEvent(OnvifCameraClient.Detection.VEHICLE, true)),
                    client.pollEvents());
            eventTopic = "RuleEngine/MyRuleDetector/DogCatDetect";
            assertEquals(List.of(new OnvifCameraClient.DetectionEvent(OnvifCameraClient.Detection.ANIMAL, true)),
                    client.pollEvents());
            forcedEventValue = "false";
            eventTopic = "RuleEngine/MyRuleDetector/PeopleDetect";
            assertEquals(List.of(new OnvifCameraClient.DetectionEvent(OnvifCameraClient.Detection.PERSON, false)),
                    client.pollEvents());
            eventTopic = "RuleEngine/MyRuleDetector/VehicleDetect";
            assertEquals(List.of(new OnvifCameraClient.DetectionEvent(OnvifCameraClient.Detection.VEHICLE, false)),
                    client.pollEvents());
            eventTopic = "RuleEngine/MyRuleDetector/DogCatDetect";
            assertEquals(List.of(new OnvifCameraClient.DetectionEvent(OnvifCameraClient.Detection.ANIMAL, false)),
                    client.pollEvents());
        }
    }

    @Test
    void keepsPollingWithoutRenewWhenTheCameraReportsAShortLease() throws Exception {
        shortPullLease = true;
        try (OnvifCameraClient client = new OnvifCameraClient(service, "user", "secret")) {
            client.discover();
            assertEquals(List.of(new OnvifCameraClient.DetectionEvent(OnvifCameraClient.Detection.MOTION, true)),
                    client.pollEvents());
            assertEquals(List.of(new OnvifCameraClient.DetectionEvent(OnvifCameraClient.Detection.MOTION, false)),
                    client.pollEvents());
            assertFalse(requests.stream().anyMatch(x -> x.contains(":Renew>")));
            assertEquals(1, requests.stream().filter(x -> x.contains(":CreatePullPointSubscription>")).count());
        }
    }

    @Test
    void deliversMotionAfterReplacingExpiredPullPointInTheSamePoll() throws Exception {
        expiredPullStatus = 400;
        try (OnvifCameraClient client = new OnvifCameraClient(service, "user", "secret")) {
            client.discover();
            assertEquals(List.of(new OnvifCameraClient.DetectionEvent(OnvifCameraClient.Detection.MOTION, true)),
                    client.pollEvents());
            assertEquals(List.of(new OnvifCameraClient.DetectionEvent(OnvifCameraClient.Detection.MOTION, false)),
                    client.pollEvents());
            assertEquals(2, requests.stream().filter(x -> x.contains(":CreatePullPointSubscription>")).count());
        }
    }

    @Test
    void retriesAResourceUnknownFaultOnlyOnce() throws Exception {
        expiredPullStatus = 500;
        rejectReplacement = true;
        try (OnvifCameraClient client = new OnvifCameraClient(service, "user", "secret")) {
            client.discover();
            assertEquals(List.of(new OnvifCameraClient.DetectionEvent(OnvifCameraClient.Detection.MOTION, true)),
                    client.pollEvents());
            assertThrows(IOException.class, client::pollEvents);
            assertEquals(2, requests.stream().filter(x -> x.contains(":CreatePullPointSubscription>")).count());
            assertEquals(3, requests.stream().filter(x -> x.contains(":PullMessages>")).count());
        }
    }
}
