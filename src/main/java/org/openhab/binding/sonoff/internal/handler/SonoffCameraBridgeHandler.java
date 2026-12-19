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

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.binding.sonoff.internal.camera.CameraPreviewResource;
import org.openhab.binding.sonoff.internal.camera.FfmpegMjpegStream;
import org.openhab.binding.sonoff.internal.camera.OnvifCameraClient;
import org.openhab.binding.sonoff.internal.camera.OnvifCameraClient.DetectionEvent;
import org.openhab.binding.sonoff.internal.camera.OnvifCameraClient.Profile;
import org.openhab.binding.sonoff.internal.camera.OnvifDiscovery;
import org.openhab.core.library.types.OnOffType;
import org.openhab.core.library.types.StringType;
import org.openhab.core.thing.Bridge;
import org.openhab.core.thing.ChannelUID;
import org.openhab.core.types.Command;
import org.openhab.core.types.RefreshType;
import org.openhab.core.types.State;
import org.openhab.core.types.UnDefType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.JsonArray;

/**
 * Cloud connection and experimental Zigbee child discovery for CAM-C44HE.
 *
 * @author tschaban/SmartnyDom - Initial contribution
 */
@NonNullByDefault
public class SonoffCameraBridgeHandler extends SonoffZigbeeBridgeHandler {
    private static final int PROFILE_REFRESH_SECONDS = 30;
    private static final long EVENT_OUTAGE_GRACE_NANOS = TimeUnit.SECONDS.toNanos(45);
    private static final LensProfiles NO_LENSES = new LensProfiles("", "", null, null);
    private final Logger logger = LoggerFactory.getLogger(SonoffCameraBridgeHandler.class);
    private final AtomicBoolean onvifBusy = new AtomicBoolean();
    private final AtomicLong generation = new AtomicLong();
    private final Map<String, LensPreview> previews = new HashMap<>(2);
    private volatile @Nullable ScheduledFuture<?> profileRefreshTask;
    private volatile @Nullable ThreadPoolExecutor cameraWorker;
    private volatile @Nullable ThreadPoolExecutor ptzWorker;
    private volatile @Nullable ExecutorService eventWorker;
    private volatile @Nullable MappedLenses mappedLenses;
    private volatile @Nullable String cameraIPv4;
    private volatile @Nullable DiscoveredEndpoint discoveredEndpoint;

    private record DiscoveredEndpoint(String address, URI service) {
    }

    public SonoffCameraBridgeHandler(Bridge thing) {
        super(thing);
    }

    @Override
    protected void setProperties(Map<String, String> properties) {
        Map<String, String> safeProperties = new HashMap<>(properties);
        safeProperties.remove("Device Key");
        super.setProperties(safeProperties);
    }

    @Override
    public void handleCommand(ChannelUID channelUID, Command command) {
        long current = generation.get();
        if (command instanceof RefreshType) {
            submitCameraWork(() -> refreshCamera(current), false);
        } else if (channelUID.getId().equals("ptzControl") && command instanceof StringType) {
            String action = command.toString().toUpperCase(Locale.ROOT);
            if (List.of("UP", "DOWN", "LEFT", "RIGHT", "STOP").contains(action)) {
                submitPtzWork(() -> controlPtz(current, action), action.equals("STOP"));
            }
        }
    }

    @Override
    public void startTasks() {
        cancelTasks();
        long current = generation.incrementAndGet();
        ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new LinkedBlockingDeque<>(8),
                runnable -> {
                    Thread thread = new Thread(runnable, "sonoff-camera-onvif");
                    thread.setDaemon(true);
                    return thread;
                });
        cameraWorker = worker;
        worker.prestartCoreThread();
        ThreadPoolExecutor controls = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new LinkedBlockingDeque<>(8),
                runnable -> {
                    Thread thread = new Thread(runnable, "sonoff-camera-ptz");
                    thread.setDaemon(true);
                    return thread;
                });
        ptzWorker = controls;
        controls.prestartCoreThread();
        ExecutorService events = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "sonoff-camera-events");
            thread.setDaemon(true);
            return thread;
        });
        eventWorker = events;
        events.execute(() -> listenEvents(current));
        profileRefreshTask = scheduler.scheduleWithFixedDelay(
                () -> submitCameraWork(() -> refreshCamera(current), false), 0, PROFILE_REFRESH_SECONDS,
                TimeUnit.SECONDS);
    }

    @Override
    public void cancelTasks() {
        synchronized (this) {
            mappedLenses = null;
            discoveredEndpoint = null;
            generation.incrementAndGet();
            closePreviews();
        }
        ScheduledFuture<?> task = profileRefreshTask;
        profileRefreshTask = null;
        if (task != null) {
            task.cancel(true);
        }
        ThreadPoolExecutor worker = cameraWorker;
        cameraWorker = null;
        if (worker != null) {
            worker.shutdownNow();
        }
        ThreadPoolExecutor controls = ptzWorker;
        ptzWorker = null;
        if (controls != null) {
            controls.shutdownNow();
        }
        ExecutorService events = eventWorker;
        eventWorker = null;
        if (events != null) {
            events.shutdownNow();
        }
    }

    private void submitCameraWork(Runnable task, boolean stop) {
        ThreadPoolExecutor worker = cameraWorker;
        if (worker == null || worker.isShutdown()) {
            return;
        }
        LinkedBlockingDeque<Runnable> queue = (LinkedBlockingDeque<Runnable>) worker.getQueue();
        if (stop) {
            queue.clear();
            queue.offerFirst(task);
        } else if (!queue.offerLast(task)) {
            logger.debug("Camera operation queue is full");
        }
    }

    private void submitPtzWork(Runnable task, boolean stop) {
        ThreadPoolExecutor worker = ptzWorker;
        if (worker == null || worker.isShutdown()) {
            return;
        }
        LinkedBlockingDeque<Runnable> queue = (LinkedBlockingDeque<Runnable>) worker.getQueue();
        if (stop) {
            queue.clear();
            queue.offerFirst(task);
        } else if (!queue.offerLast(task)) {
            logger.debug("Camera PTZ operation queue is full");
        }
    }

    private String option(String name) {
        Object value = getConfig().get(name);
        return value instanceof String text ? text : "";
    }

    private @Nullable OnvifCameraClient newClient(long current) throws IOException {
        String service = option("onvifService");
        URI endpoint;
        if (!service.isBlank()) {
            try {
                endpoint = URI.create(service);
            } catch (IllegalArgumentException e) {
                logger.debug("Invalid camera ONVIF configuration");
                return null;
            }
        } else {
            String configuredAddress = option("cameraIp");
            String address = configuredAddress.isBlank() ? cameraIPv4 : configuredAddress;
            if (address == null || address.isBlank()) {
                logger.debug("Camera ONVIF endpoint unavailable: no camera IPv4 address");
                return null;
            }
            InetAddress expected = ipv4Literal(address);
            if (expected == null) {
                logger.debug("Invalid camera IPv4 address");
                return null;
            }
            DiscoveredEndpoint cached = discoveredEndpoint;
            if (cached != null && cached.address().equals(address)) {
                endpoint = cached.service();
            } else {
                var result = OnvifDiscovery.discover(expected, Duration.ofSeconds(3));
                if (generation.get() != current || (configuredAddress.isBlank() && !address.equals(cameraIPv4))) {
                    return null;
                }
                if (result.isEmpty()) {
                    logger.debug("Camera ONVIF endpoint unavailable: WS-Discovery returned no matching endpoint");
                    return null;
                }
                endpoint = result.get();
                synchronized (this) {
                    if (generation.get() != current || (configuredAddress.isBlank() && !address.equals(cameraIPv4))) {
                        return null;
                    }
                    discoveredEndpoint = new DiscoveredEndpoint(address, endpoint);
                }
            }
        }
        if (generation.get() != current) {
            return null;
        }
        try {
            return new OnvifCameraClient(endpoint, option("onvifUser"), option("onvifPassword"));
        } catch (IllegalArgumentException e) {
            logger.debug("Invalid camera ONVIF configuration");
            return null;
        }
    }

    private void clearDiscoveredEndpoint(long current) {
        synchronized (this) {
            if (generation.get() == current) {
                discoveredEndpoint = null;
            }
        }
    }

    private static @Nullable InetAddress ipv4Literal(String value) throws IOException {
        String[] parts = value.split("\\.", -1);
        if (parts.length != 4) {
            return null;
        }
        byte[] bytes = new byte[4];
        for (int i = 0; i < parts.length; i++) {
            if (!parts[i].matches("0|[1-9][0-9]{0,2}")) {
                return null;
            }
            int octet = Integer.parseInt(parts[i]);
            if (octet > 255) {
                return null;
            }
            bytes[i] = (byte) octet;
        }
        InetAddress address = InetAddress.getByAddress(bytes);
        return address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isMulticastAddress()
                || address.isLinkLocalAddress() ? null : address;
    }

    private void refreshCamera(long current) {
        String profileAddress = cameraIPv4;
        if (generation.get() != current || !onvifBusy.compareAndSet(false, true)) {
            return;
        }
        try (OnvifCameraClient client = newClient(current)) {
            if (client == null) {
                clearProfiles(current);
                updatePreviews(current, profileAddress, null, NO_LENSES);
                return;
            }
            if (generation.get() != current) {
                return;
            }
            List<Profile> profiles = client.discover();
            if (generation.get() != current || !java.util.Objects.equals(profileAddress, cameraIPv4)) {
                return;
            }
            long ptzCount = profiles.stream().filter(Profile::ptz).count();
            logger.debug("Camera ONVIF profiles received: total={}, PTZ-capable={}", profiles.size(), ptzCount);
            publish(current, "cameraProfiles",
                    new StringType(
                            profiles.stream().map(p -> p.token() + " (" + p.name() + (p.ptz() ? ", PTZ" : "") + ")")
                                    .collect(java.util.stream.Collectors.joining(", "))));
            PreviewSettings settings = previewSettings();
            LensProfiles lenses = settings != null || option("ptzProfile").isBlank()
                    ? resolveLensProfiles(client, profiles)
                    : NO_LENSES;
            synchronized (this) {
                if (generation.get() != current || !java.util.Objects.equals(profileAddress, cameraIPv4)) {
                    return;
                }
                mappedLenses = new MappedLenses(current, profileAddress, lenses);
            }
            updatePreviews(current, profileAddress, settings, lenses);
        } catch (IOException e) {
            clearDiscoveredEndpoint(current);
            logger.debug("Camera ONVIF discovery failed");
            clearProfiles(current);
            updatePreviews(current, profileAddress, null, NO_LENSES);
        } finally {
            onvifBusy.set(false);
        }
    }

    private @Nullable PreviewSettings previewSettings() {
        String location = option("ffmpegLocation").strip();
        if (location.isEmpty()) {
            return null;
        }
        try {
            Path executable = Path.of(location);
            if (executable.isAbsolute() && Files.isRegularFile(executable) && Files.isExecutable(executable)) {
                return new PreviewSettings(location, option("onvifUser"), option("onvifPassword"));
            }
        } catch (InvalidPathException e) {
            logger.debug("Invalid camera FFmpeg path");
            return null;
        }
        logger.debug("Configured camera FFmpeg executable is unavailable");
        return null;
    }

    private record PreviewSettings(String location, String username, String password) {
    }

    private record LensPreview(URI uri, PreviewSettings settings, FfmpegMjpegStream stream) {
    }

    public synchronized @Nullable FfmpegMjpegStream getPreview(String lens) {
        LensPreview preview = previews.get(lens);
        return preview == null ? null : preview.stream();
    }

    private void updatePreviews(long current, @Nullable String address, @Nullable PreviewSettings settings,
            LensProfiles lenses) {
        updatePreview(current, address, "fixed", "fixedStream", settings, lenses.fixedUri());
        updatePreview(current, address, "ptz", "ptzStream", settings, lenses.ptzUri());
    }

    private synchronized void updatePreview(long current, @Nullable String address, String lens, String channel,
            @Nullable PreviewSettings settings, @Nullable URI uri) {
        if (generation.get() != current || !Objects.equals(address, cameraIPv4)) {
            return;
        }
        LensPreview preview = previews.get(lens);
        if (preview != null && (!preview.uri().equals(uri) || !preview.settings().equals(settings))) {
            preview.stream().close();
            previews.remove(lens);
            preview = null;
        }
        if (preview == null && settings != null && uri != null && "rtsp".equalsIgnoreCase(uri.getScheme())) {
            try {
                FfmpegMjpegStream stream = new FfmpegMjpegStream(settings.location(), uri, settings.username(),
                        settings.password());
                preview = new LensPreview(uri, settings, stream);
                previews.put(lens, preview);
            } catch (IllegalArgumentException e) {
                logger.debug("Camera FFmpeg preview configuration is invalid");
            }
        }
        updateState(channel, preview == null ? UnDefType.UNDEF
                : new StringType(CameraPreviewResource.previewUrl(getThing().getUID(), lens)));
    }

    private void closePreviews() {
        previews.values().forEach(preview -> preview.stream().close());
        previews.clear();
    }

    private void publish(long current, String channel, State state) {
        // BaseThingHandler.updateState uses this same monitor around its callback.
        // Share it with invalidation so an old generation cannot publish after disposal.
        synchronized (this) {
            if (generation.get() == current) {
                updateState(channel, state);
            }
        }
    }

    private void publishAddress(long current, @Nullable String expectedAddress, String channel, State state) {
        synchronized (this) {
            if (generation.get() == current && java.util.Objects.equals(expectedAddress, cameraIPv4)) {
                updateState(channel, state);
            }
        }
    }

    private void clearProfiles(long current) {
        publish(current, "cameraProfiles", UnDefType.UNDEF);
    }

    private void clearEvents(long current) {
        for (String channel : List.of("motion", "person", "vehicle", "animal")) {
            publish(current, channel, UnDefType.UNDEF);
        }
    }

    private void listenEvents(long current) {
        long lastEventPoll = System.nanoTime();
        boolean eventPollReceived = false;
        while (generation.get() == current && !Thread.currentThread().isInterrupted()) {
            String eventAddress = cameraIPv4;
            try (OnvifCameraClient client = newClient(current)) {
                if (client == null) {
                    if (!eventPollReceived || System.nanoTime() - lastEventPoll >= EVENT_OUTAGE_GRACE_NANOS) {
                        clearEvents(current);
                    }
                    Thread.sleep(5000);
                    continue;
                }
                client.discover();
                boolean eventPollLogged = false;
                while (generation.get() == current && !Thread.currentThread().isInterrupted()
                        && java.util.Objects.equals(eventAddress, cameraIPv4)) {
                    long pollStarted = System.nanoTime();
                    List<DetectionEvent> received = client.pollEvents();
                    if (!eventPollLogged) {
                        logger.debug("Camera ONVIF event polling succeeded");
                        eventPollLogged = true;
                    }
                    if (!java.util.Objects.equals(eventAddress, cameraIPv4)) {
                        break;
                    }
                    lastEventPoll = System.nanoTime();
                    eventPollReceived = true;
                    for (DetectionEvent event : received) {
                        publishAddress(current, eventAddress, event.type().name().toLowerCase(Locale.ROOT),
                                event.active() ? OnOffType.ON : OnOffType.OFF);
                    }
                    long pause = TimeUnit.MILLISECONDS.toNanos(100) - (System.nanoTime() - pollStarted);
                    if (pause > 0) {
                        TimeUnit.NANOSECONDS.sleep(pause);
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (IOException e) {
                clearDiscoveredEndpoint(current);
                logger.debug("Camera ONVIF event subscription unavailable");
                // Preserve the last confirmed state while the camera recreates its subscription.
                if (!eventPollReceived || System.nanoTime() - lastEventPoll >= EVENT_OUTAGE_GRACE_NANOS) {
                    clearEvents(current);
                }
                try {
                    Thread.sleep(5000);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    static String resolvePtzProfile(String configured, List<Profile> profiles) {
        if (!configured.isBlank()) {
            return configured;
        }
        List<Profile> ptzProfiles = profiles.stream().filter(Profile::ptz).toList();
        return ptzProfiles.size() == 1 ? ptzProfiles.get(0).token() : "";
    }

    private record LensProfiles(String fixed, String ptz, @Nullable URI fixedUri, @Nullable URI ptzUri) {
    }

    private record MappedLenses(long generation, @Nullable String address, LensProfiles lenses) {
    }

    /** Map only advertised RTSP paths verified for this model; never infer lens from profile order or token. */
    private LensProfiles resolveLensProfiles(OnvifCameraClient client, List<Profile> profiles) {
        String fixed = "";
        String ptz = "";
        URI fixedUri = null;
        URI ptzUri = null;
        boolean fixedAmbiguous = false;
        boolean ptzAmbiguous = false;
        int fixedMatches = 0;
        int ptzMatches = 0;
        int otherPaths = 0;
        for (Profile profile : profiles) {
            try {
                URI uri = client.streamUri(profile.token());
                String path = uri.getPath();
                if ("/av_stream1/main".equals(path) || "/av_stream1/sec".equals(path)) {
                    fixedMatches++;
                    fixedAmbiguous |= !fixed.isEmpty();
                    fixed = profile.token();
                    fixedUri = uri;
                } else if (("/av_stream0/main".equals(path) || "/av_stream0/sec".equals(path)) && profile.ptz()) {
                    ptzMatches++;
                    ptzAmbiguous |= !ptz.isEmpty();
                    ptz = profile.token();
                    ptzUri = uri;
                } else {
                    otherPaths++;
                }
            } catch (IOException e) {
                // An unavailable profile might be a second match; do not assume uniqueness.
                logger.debug("Camera profile stream mapping unavailable");
                return NO_LENSES;
            }
        }
        logger.debug("Camera profile stream mapping: fixed matches={}, PTZ matches={}, other paths={}", fixedMatches,
                ptzMatches, otherPaths);
        return new LensProfiles(fixedAmbiguous ? "" : fixed, ptzAmbiguous ? "" : ptz, fixedAmbiguous ? null : fixedUri,
                ptzAmbiguous ? null : ptzUri);
    }

    private void controlPtz(long current, String action) {
        String controlAddress = cameraIPv4;
        if (generation.get() != current) {
            return;
        }
        try (OnvifCameraClient client = newClient(current)) {
            if (client == null) {
                return;
            }
            List<Profile> profiles = client.discover();
            String configured = option("ptzProfile");
            MappedLenses cached = mappedLenses;
            String token = configured;
            if (token.isBlank() && cached != null && cached.generation() == current
                    && java.util.Objects.equals(cached.address(), controlAddress)) {
                token = cached.lenses().ptz();
            }
            if (token.isBlank()) {
                token = resolvePtzProfile(configured, profiles);
            }
            String selectedToken = token;
            if (generation.get() != current || !java.util.Objects.equals(controlAddress, cameraIPv4)
                    || profiles.stream().noneMatch(p -> p.token().equals(selectedToken) && p.ptz())) {
                return;
            }
            switch (action) {
                case "UP" -> client.move(selectedToken, 0, 0.5);
                case "DOWN" -> client.move(selectedToken, 0, -0.5);
                case "LEFT" -> client.move(selectedToken, -0.5, 0);
                case "RIGHT" -> client.move(selectedToken, 0.5, 0);
                case "STOP" -> client.stop(selectedToken);
                default -> {
                }
            }
        } catch (IOException e) {
            clearDiscoveredEndpoint(current);
            logger.debug("Camera PTZ command failed");
        }
    }

    @Override
    public void updateDevice(SonoffDeviceState newDevice) {
        boolean addressChanged;
        synchronized (this) {
            String newAddress = newDevice.getCameraIPv4();
            addressChanged = !java.util.Objects.equals(cameraIPv4, newAddress);
            if (addressChanged) {
                cameraIPv4 = newAddress;
                discoveredEndpoint = null;
                mappedLenses = null;
                updatePreviews(generation.get(), newAddress, null, NO_LENSES);
            }
        }
        if (addressChanged) {
            logger.debug("Camera reported IPv4 state changed: {}", cameraIPv4 == null ? "unavailable" : "available");
            long current = generation.get();
            clearProfiles(current);
            clearEvents(current);
            submitCameraWork(() -> refreshCamera(current), false);
        }
        cloud = newDevice.getCloud();
        updateState("cloudOnline", cloud ? new StringType("Connected") : new StringType("Disconnected"));
        updateStatus();
    }

    @Override
    public JsonArray getSubDevices() {
        SonoffAccountHandler currentAccount = account;
        if (currentAccount == null) {
            return new JsonArray();
        }
        SonoffDeviceState state = currentAccount.getState(deviceid);
        return state == null ? new JsonArray() : state.getSubDevices();
    }
}
