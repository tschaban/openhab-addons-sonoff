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
import java.io.InputStream;
import java.net.Authenticator;
import java.net.ConnectException;
import java.net.HttpURLConnection;
import java.net.PasswordAuthentication;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;

/**
 * Local ONVIF media and PTZ client. Call its blocking methods from a worker, never a framework callback.
 *
 * @author tschaban/SmartnyDom - Initial contribution
 * @author tschaban/SmartnyDom - PullPoint subscription recovery
 */
@NonNullByDefault
public class OnvifCameraClient implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(OnvifCameraClient.class);
    private static final String SCHEMA = "http://www.onvif.org/ver10/schema";
    private static final String MEDIA = "http://www.onvif.org/ver10/media/wsdl";
    private static final String DEVICE = "http://www.onvif.org/ver10/device/wsdl";
    private static final String PTZ = "http://www.onvif.org/ver20/ptz/wsdl";
    private static final String EVENTS = "http://www.onvif.org/ver10/events/wsdl";
    private static final String WSN = "http://docs.oasis-open.org/wsn/b-2";
    private static final String WSA = "http://www.w3.org/2005/08/addressing";
    private static final String SOAP = "http://www.w3.org/2003/05/soap-envelope";
    private static final String CELL_MOTION_TOPIC = "RuleEngine/CellMotionDetector/Motion";
    private static final int XML_LIMIT = 1024 * 1024;
    private final URI deviceService;
    private final String username;
    private final String password;
    private final SecureRandom random = new SecureRandom();
    private volatile boolean closed;
    private volatile @Nullable URI mediaService;
    private volatile @Nullable URI ptzService;
    private volatile @Nullable URI eventService;
    private final Object eventLock = new Object();
    private volatile @Nullable URI subscription;
    private final Map<Detection, Map<String, Boolean>> detectionSources = new EnumMap<>(Detection.class);

    private static final class PullPointRejectedException extends IOException {
        private static final long serialVersionUID = 1L;
    }

    public record Profile(String token, String name, boolean ptz) {
    }

    public enum Detection {
        MOTION,
        PERSON,
        VEHICLE,
        ANIMAL
    }

    public record DetectionEvent(Detection type, boolean active) {
    }

    public OnvifCameraClient(URI deviceService, String username, String password) {
        if (deviceService.getHost() == null || deviceService.getUserInfo() != null
                || deviceService.getFragment() != null || !("http".equalsIgnoreCase(deviceService.getScheme())
                        || "https".equalsIgnoreCase(deviceService.getScheme()))) {
            throw new IllegalArgumentException("Invalid ONVIF device service URI");
        }
        this.deviceService = deviceService;
        this.username = username;
        this.password = password;
    }

    /** Discover actual camera profiles; profile order does not identify a lens. */
    public List<Profile> discover() throws IOException {
        Document capabilities = soap(deviceService, DEVICE, "GetCapabilities", "<tds:Category>All</tds:Category>");
        URI media = serviceAddress(capabilities, "Media");
        URI ptz = optionalServiceAddress(capabilities, "PTZ");
        URI events = optionalServiceAddress(capabilities, "Events");
        Document profiles = soap(media, MEDIA, "GetProfiles", "");
        List<Profile> result = new ArrayList<>();
        Set<String> videoSources = new HashSet<>();
        NodeList nodes = profiles.getElementsByTagNameNS(MEDIA, "Profiles");
        for (int i = 0; i < nodes.getLength(); i++) {
            Element profile = (Element) nodes.item(i);
            String token = profile.getAttribute("token");
            if (!token.isBlank()) {
                result.add(new Profile(token, text(profile, SCHEMA, "Name"),
                        profile.getElementsByTagNameNS(SCHEMA, "PTZConfiguration").getLength() > 0));
                NodeList configurations = profile.getElementsByTagNameNS(SCHEMA, "VideoSourceConfiguration");
                if (configurations.getLength() == 1) {
                    String source = text((Element) configurations.item(0), SCHEMA, "SourceToken");
                    if (!source.isBlank()) {
                        videoSources.add(source);
                    }
                }
            }
        }
        long ptzCount = result.stream().filter(Profile::ptz).count();
        LOGGER.debug("ONVIF profiles received: total={}, with PTZ={}, distinct video sources={}; event service={}",
                result.size(), ptzCount, videoSources.size(), events != null);
        synchronized (this) {
            if (closed) {
                throw new IOException("ONVIF client closed");
            }
            mediaService = media;
            ptzService = ptz;
            eventService = events;
        }
        return List.copyOf(result);
    }

    /** RTSP addresses may contain sensitive information and must not be logged or exposed as Thing state. */
    public URI streamUri(String token) throws IOException {
        Document result = soap(requireMedia(), MEDIA, "GetStreamUri",
                "<trt:StreamSetup><tt:Stream>RTP-Unicast</tt:Stream><tt:Transport><tt:Protocol>RTSP</tt:Protocol>"
                        + "</tt:Transport></trt:StreamSetup><trt:ProfileToken>" + escape(token)
                        + "</trt:ProfileToken>");
        return parseStreamAddress(text(result.getDocumentElement(), SCHEMA, "Uri"));
    }

    /** Continuous movement uses normalized ONVIF velocity and a camera-side timeout. */
    public void move(String token, double pan, double tilt) throws IOException {
        if (!Double.isFinite(pan) || !Double.isFinite(tilt) || Math.abs(pan) > 1 || Math.abs(tilt) > 1) {
            throw new IllegalArgumentException("PTZ velocity must be between -1 and 1");
        }
        soap(requirePtz(), PTZ, "ContinuousMove",
                "<tptz:ProfileToken>" + escape(token) + "</tptz:ProfileToken><tptz:Velocity><tt:PanTilt x=\"" + pan
                        + "\" y=\"" + tilt + "\"/></tptz:Velocity><tptz:Timeout>PT2S</tptz:Timeout>");
    }

    public void stop(String token) throws IOException {
        soap(requirePtz(), PTZ, "Stop", "<tptz:ProfileToken>" + escape(token)
                + "</tptz:ProfileToken><tptz:PanTilt>true</tptz:PanTilt><tptz:Zoom>true</tptz:Zoom>");
    }

    /** Poll a PullPoint and retry once if the camera has invalidated an existing subscription. */
    public List<DetectionEvent> pollEvents() throws IOException {
        synchronized (eventLock) {
            return pollEventsLocked();
        }
    }

    private List<DetectionEvent> pollEventsLocked() throws IOException {
        URI service = eventService;
        if (closed || service == null) {
            throw new IOException("ONVIF event service unavailable");
        }
        URI current = subscription;
        try {
            if (current == null) {
                return pullMessages(createSubscription(service));
            }
            try {
                return pullMessages(current);
            } catch (PullPointRejectedException e) {
                LOGGER.debug("ONVIF camera rejected the existing PullPoint; recreating subscription");
                resetSubscription();
                return pullMessages(createSubscription(service));
            }
        } catch (IOException e) {
            LOGGER.debug("ONVIF event subscription or polling failed; subscription will be recreated");
            resetSubscription();
            throw e;
        }
    }

    private URI createSubscription(URI service) throws IOException {
        Document created = soap(service, EVENTS, "CreatePullPointSubscription",
                "<tev:InitialTerminationTime>PT60S</tev:InitialTerminationTime>");
        NodeList references = created.getElementsByTagNameNS(EVENTS, "SubscriptionReference");
        if (references.getLength() != 1) {
            throw new IOException("ONVIF subscription address missing or ambiguous");
        }
        Element reference = (Element) references.item(0);
        if (reference.getElementsByTagNameNS(WSA, "ReferenceParameters").getLength() > 0) {
            throw new IOException("ONVIF subscription reference parameters are unsupported");
        }
        URI current = parseAddress(text(reference, WSA, "Address"), "http", "https");
        synchronized (this) {
            if (closed) {
                throw new IOException("ONVIF client closed");
            }
            subscription = current;
        }
        LOGGER.debug("ONVIF event subscription created");
        return current;
    }

    private List<DetectionEvent> pullMessages(URI current) throws IOException {
        // ONVIF PullPoints are kept alive by continuous PullMessages. Some cameras reject explicit Renew.
        return parseEvents(soap(current, EVENTS, "PullMessages",
                "<tev:Timeout>PT8S</tev:Timeout><tev:MessageLimit>100</tev:MessageLimit>"));
    }

    private void resetSubscription() {
        subscription = null;
        detectionSources.clear();
    }

    private List<DetectionEvent> parseEvents(Document response) {
        List<DetectionEvent> result = new ArrayList<>();
        Set<String> eventHints = new HashSet<>();
        NodeList notifications = response.getElementsByTagNameNS(WSN, "NotificationMessage");
        for (int i = 0; i < notifications.getLength(); i++) {
            Element notification = (Element) notifications.item(i);
            NodeList topics = notification.getElementsByTagNameNS(WSN, "Topic");
            if (topics.getLength() != 1) {
                continue;
            }
            Element topicElement = (Element) topics.item(0);
            String topic = topicElement.getTextContent().trim();
            // Only log a fixed vocabulary: arbitrary topic or field contents may contain device identifiers.
            Set<String> allowed = Set.of("Motion", "MotionAlarm", "CellMotionDetector", "FieldDetector", "Human",
                    "Person", "People", "Vehicle", "Car", "Pet", "Animal", "IsMotion", "State", "LogicalState",
                    "MyRuleDetector", "PeopleDetect", "VehicleDetect", "DogCatDetect");
            for (String segment : topic.split("[/:]")) {
                if (allowed.contains(segment)) {
                    eventHints.add(segment);
                }
            }
            NodeList dataFields = notification.getElementsByTagNameNS(SCHEMA, "Data");
            for (int j = 0; j < dataFields.getLength(); j++) {
                NodeList entries = ((Element) dataFields.item(j)).getElementsByTagNameNS(SCHEMA, "SimpleItem");
                for (int k = 0; k < entries.getLength(); k++) {
                    String fieldName = ((Element) entries.item(k)).getAttribute("Name");
                    if (allowed.contains(fieldName)) {
                        eventHints.add(fieldName);
                    }
                }
            }
            int colon = topic.indexOf(':');
            if (colon < 1 || !"http://www.onvif.org/ver10/topics"
                    .equals(topicElement.lookupNamespaceURI(topic.substring(0, colon)))) {
                continue;
            }
            topic = topic.substring(colon + 1);
            Detection detection = switch (topic) {
                case CELL_MOTION_TOPIC, "VideoSource/MotionAlarm" -> Detection.MOTION;
                case "RuleEngine/MyRuleDetector/PeopleDetect" -> Detection.PERSON;
                case "RuleEngine/MyRuleDetector/VehicleDetect" -> Detection.VEHICLE;
                case "RuleEngine/MyRuleDetector/DogCatDetect" -> Detection.ANIMAL;
                default -> null;
            };
            if (detection == null) {
                continue;
            }
            NodeList data = notification.getElementsByTagNameNS(SCHEMA, "Data");
            if (data.getLength() != 1) {
                continue;
            }
            NodeList items = ((Element) data.item(0)).getElementsByTagNameNS(SCHEMA, "SimpleItem");
            if (items.getLength() != 1) {
                continue;
            }
            Element item = (Element) items.item(0);
            String name = item.getAttribute("Name");
            // The CAM-C44HE uses State for cell motion as well as for the other detection topics.
            if (!"State".equals(name) && !(CELL_MOTION_TOPIC.equals(topic) && "IsMotion".equals(name))) {
                continue;
            }
            String value = item.getAttribute("Value");
            if (!("true".equals(value) || "1".equals(value) || "false".equals(value) || "0".equals(value))) {
                continue;
            }
            String source = eventSource(notification);
            if (source == null) {
                continue;
            }
            String sourceKey = topic + ":" + source;
            Map<String, Boolean> sources = detectionSources.computeIfAbsent(detection, ignored -> new HashMap<>());
            if (!sources.containsKey(sourceKey) && sources.size() >= 128) {
                continue;
            }
            sources.put(sourceKey, "true".equals(value) || "1".equals(value));
            result.add(new DetectionEvent(detection, sources.containsValue(Boolean.TRUE)));
        }
        if (notifications.getLength() > 0) {
            LOGGER.debug("ONVIF event notifications received={}, supported detection updates={}",
                    notifications.getLength(), result.size());
            LOGGER.debug("ONVIF event standard-name hints={}", eventHints);
        }
        return List.copyOf(result);
    }

    private static @Nullable String eventSource(Element notification) {
        List<String> identity = new ArrayList<>();
        for (String part : List.of("Source", "Key")) {
            NodeList sections = notification.getElementsByTagNameNS(SCHEMA, part);
            if (sections.getLength() > 1) {
                return null;
            }
            if (sections.getLength() == 1) {
                NodeList entries = ((Element) sections.item(0)).getElementsByTagNameNS(SCHEMA, "SimpleItem");
                if (entries.getLength() > 32) {
                    return null;
                }
                for (int i = 0; i < entries.getLength(); i++) {
                    Element entry = (Element) entries.item(i);
                    String name = entry.getAttribute("Name");
                    String value = entry.getAttribute("Value");
                    if (name.isBlank() || value.length() > 512 || name.length() > 128) {
                        return null;
                    }
                    identity.add(part + ":" + name.length() + ":" + name + ":" + value.length() + ":" + value);
                }
            }
        }
        identity.sort(String::compareTo);
        return String.join("|", identity);
    }

    @Override
    public synchronized void close() {
        closed = true;
        mediaService = null;
        ptzService = null;
        eventService = null;
        subscription = null;
    }

    private URI requireMedia() throws IOException {
        URI service = mediaService;
        if (closed || service == null) {
            throw new IOException("ONVIF media service unavailable");
        }
        return service;
    }

    private URI requirePtz() throws IOException {
        URI service = ptzService;
        if (closed || service == null) {
            throw new IOException("ONVIF PTZ service unavailable");
        }
        return service;
    }

    private Document soap(URI service, String namespace, String operation, String body) throws IOException {
        String prefix = namespace.equals(DEVICE) ? "tds"
                : namespace.equals(MEDIA) ? "trt" : namespace.equals(PTZ) ? "tptz" : "tev";
        String action = namespace.equals(EVENTS)
                ? namespace + ("PullMessages".equals(operation) ? "/PullPointSubscription/PullMessagesRequest"
                        : "/EventPortType/" + operation + "Request")
                : namespace + "/" + operation;
        String addressing = namespace.equals(EVENTS)
                ? "<wsa:Action xmlns:wsa=\"" + WSA + "\">" + action + "</wsa:Action><wsa:To xmlns:wsa=\"" + WSA + "\">"
                        + escape(service.toString()) + "</wsa:To>"
                : "";
        String envelope = "<s:Envelope xmlns:s=\"" + SOAP + "\" xmlns:tds=\"" + DEVICE + "\" xmlns:trt=\"" + MEDIA
                + "\" xmlns:tptz=\"" + PTZ + "\" xmlns:tev=\"" + EVENTS + "\" xmlns:tt=\"" + SCHEMA + "\"><s:Header>"
                + securityHeader() + addressing + "</s:Header><s:Body><" + prefix + ":" + operation + ">" + body + "</"
                + prefix + ":" + operation + "></s:Body></s:Envelope>";
        byte[] response = request(service, envelope.getBytes(StandardCharsets.UTF_8), action, operation);
        try {
            Document document = parseXml(response);
            if (document.getElementsByTagNameNS(SOAP, "Fault").getLength() > 0) {
                LOGGER.debug("ONVIF {} returned a SOAP fault", operation);
                if ("PullMessages".equals(operation) && isResourceUnknownFault(document)) {
                    throw new PullPointRejectedException();
                }
                throw new IOException("ONVIF request failed");
            }
            return document;
        } catch (ParserConfigurationException | SAXException e) {
            LOGGER.debug("ONVIF {} returned invalid XML", operation);
            throw new IOException("Invalid ONVIF response", e);
        }
    }

    private String securityHeader() throws IOException {
        byte[] nonce = new byte[16];
        random.nextBytes(nonce);
        String created = Instant.now().toString();
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            digest.update(nonce);
            digest.update(created.getBytes(StandardCharsets.UTF_8));
            digest.update(password.getBytes(StandardCharsets.UTF_8));
            String wsse = "http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-secext-1.0.xsd";
            String wsu = "http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-utility-1.0.xsd";
            return "<wsse:Security xmlns:wsse=\"" + wsse + "\" xmlns:wsu=\"" + wsu
                    + "\"><wsse:UsernameToken><wsse:Username>" + escape(username)
                    + "</wsse:Username><wsse:Password Type=\"http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-username-token-profile-1.0#PasswordDigest\">"
                    + Base64.getEncoder().encodeToString(digest.digest())
                    + "</wsse:Password><wsse:Nonce EncodingType=\"http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-soap-message-security-1.0#Base64Binary\">"
                    + Base64.getEncoder().encodeToString(nonce) + "</wsse:Nonce><wsu:Created>" + created
                    + "</wsu:Created></wsse:UsernameToken></wsse:Security>";
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("ONVIF authentication unavailable", e);
        }
    }

    private byte[] request(URI uri, byte[] body, String action, String operation) throws IOException {
        if (closed) {
            throw new IOException("ONVIF client closed");
        }
        HttpURLConnection connection = (HttpURLConnection) uri.toURL().openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(10000);
        connection.setAuthenticator(new Authenticator() {
            @Override
            protected @Nullable PasswordAuthentication getPasswordAuthentication() {
                if (getRequestorType() != RequestorType.SERVER || !uri.getHost().equalsIgnoreCase(getRequestingHost())
                        || getRequestingPort() != effectivePort(uri)) {
                    return null;
                }
                return new PasswordAuthentication(username, password.toCharArray());
            }
        });
        try {
            connection.setRequestMethod("POST");
            connection.setRequestProperty("Content-Type",
                    "application/soap+xml; charset=utf-8; action=\"" + action + "\"");
            connection.setDoOutput(true);
            try (var output = connection.getOutputStream()) {
                output.write(body);
            }
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) {
                LOGGER.debug("ONVIF {} failed with HTTP status {}", operation, status);
                if ("PullMessages".equals(operation) && (status == 400 || status == 404 || status == 410
                        || (status == 500 && isResourceUnknownFault(connection)))) {
                    throw new PullPointRejectedException();
                }
                throw new IOException("ONVIF HTTP request failed with status " + status);
            }
            try (InputStream input = connection.getInputStream()) {
                byte[] result = input.readNBytes(XML_LIMIT + 1);
                if (result.length > XML_LIMIT) {
                    LOGGER.debug("ONVIF {} response exceeded size limit", operation);
                    throw new IOException("ONVIF response exceeds size limit");
                }
                return result;
            }
        } catch (SocketTimeoutException e) {
            LOGGER.debug("ONVIF {} timed out", operation);
            throw e;
        } catch (ConnectException e) {
            LOGGER.debug("ONVIF {} could not connect", operation);
            throw e;
        } finally {
            connection.disconnect();
        }
    }

    private boolean isResourceUnknownFault(HttpURLConnection connection) {
        try (InputStream input = connection.getErrorStream()) {
            if (input == null) {
                return false;
            }
            byte[] data = input.readNBytes(XML_LIMIT + 1);
            if (data.length > XML_LIMIT) {
                return false;
            }
            return isResourceUnknownFault(parseXml(data));
        } catch (IOException | ParserConfigurationException | SAXException | IllegalArgumentException e) {
            LOGGER.debug("ONVIF PullMessages error response could not be classified");
            return false;
        }
    }

    private static Document parseXml(byte[] data) throws ParserConfigurationException, SAXException, IOException {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        var builder = factory.newDocumentBuilder();
        builder.setErrorHandler(new org.xml.sax.helpers.DefaultHandler());
        return builder.parse(new ByteArrayInputStream(data));
    }

    private static boolean isResourceUnknownFault(Document document) {
        NodeList faults = document.getElementsByTagNameNS(SOAP, "Fault");
        if (faults.getLength() != 1) {
            return false;
        }
        NodeList values = ((Element) faults.item(0)).getElementsByTagNameNS(SOAP, "Value");
        for (int i = 0; i < values.getLength(); i++) {
            String value = values.item(i).getTextContent().trim();
            String local = value.substring(value.lastIndexOf(':') + 1);
            if ("ResourceUnknownFault".equals(local)) {
                return true;
            }
        }
        return false;
    }

    private URI serviceAddress(Document document, String name) throws IOException {
        URI address = optionalServiceAddress(document, name);
        if (address == null) {
            throw new IOException("ONVIF service unavailable: " + name);
        }
        return address;
    }

    private @Nullable URI optionalServiceAddress(Document document, String name) throws IOException {
        NodeList nodes = document.getElementsByTagNameNS(SCHEMA, name);
        if (nodes.getLength() == 0) {
            return null;
        }
        String address = text((Element) nodes.item(0), SCHEMA, "XAddr");
        return address.isBlank() ? null : parseAddress(address, "http", "https");
    }

    private URI parseStreamAddress(String address) throws IOException {
        try {
            URI uri = new URI(address);
            String authority = uri.getRawAuthority();
            if (uri.getRawUserInfo() != null && authority != null) {
                // Strip credentials without decoding or altering the escaped path and query.
                int start = address.indexOf("//") + 2;
                address = address.substring(0, start) + authority.substring(authority.lastIndexOf('@') + 1)
                        + address.substring(start + authority.length());
            }
            return parseAddress(address, "rtsp", "rtsps");
        } catch (URISyntaxException | IndexOutOfBoundsException e) {
            throw new IOException("ONVIF response contains an invalid service address");
        }
    }

    private URI parseAddress(String address, String scheme1, String scheme2) throws IOException {
        try {
            URI uri = new URI(address);
            if (uri.getHost() == null || !uri.getHost().equalsIgnoreCase(deviceService.getHost())
                    || uri.getUserInfo() != null || uri.getFragment() != null
                    || !(scheme1.equalsIgnoreCase(uri.getScheme()) || scheme2.equalsIgnoreCase(uri.getScheme()))
                    || ("https".equalsIgnoreCase(deviceService.getScheme()) && "http".equalsIgnoreCase(uri.getScheme()))
                    || (("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                            && effectivePort(uri) != effectivePort(deviceService))) {
                throw new IOException("ONVIF response contains an invalid service address");
            }
            return uri;
        } catch (URISyntaxException e) {
            throw new IOException("ONVIF response contains an invalid service address");
        }
    }

    private static int effectivePort(URI uri) {
        return uri.getPort() >= 0 ? uri.getPort() : "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    private static String text(Element element, String namespace, String name) {
        NodeList nodes = element.getElementsByTagNameNS(namespace, name);
        return nodes.getLength() == 0 ? "" : nodes.item(0).getTextContent().trim();
    }

    private static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'",
                "&apos;");
    }
}
