/**
 * Copyright (c) 2010-2024 Contributors to the openHAB project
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
package org.openhab.binding.sonoff.internal.communication;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingDeque;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import javax.jmdns.ServiceEvent;
import javax.jmdns.ServiceInfo;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.binding.sonoff.internal.SonoffCacheProvider;
import org.openhab.binding.sonoff.internal.SonoffThermostatModel;
import org.openhab.binding.sonoff.internal.communication.SonoffCommandMessage.SettingVerification;
import org.openhab.binding.sonoff.internal.connection.SonoffConnectionManagerListener;
import org.openhab.binding.sonoff.internal.dto.commands.CircuitBreakerSwitch;
import org.openhab.binding.sonoff.internal.dto.commands.MultiSwitch;
import org.openhab.binding.sonoff.internal.dto.commands.SingleSwitch;
import org.openhab.binding.sonoff.internal.dto.requests.WebsocketRequest;
import org.openhab.binding.sonoff.internal.dto.responses.LanResponse;
import org.openhab.binding.sonoff.internal.handler.SonoffCoreSettings;
import org.openhab.binding.sonoff.internal.handler.SonoffDeviceListener;
import org.openhab.binding.sonoff.internal.handler.SonoffDeviceState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

/**
 * The {@link SonoffCommunicationManager} provides a sequential queue for outgoing messages accross connections and
 * allows for retrying when messages are not delivered correctly
 *
 * @author David Murton - Initial contribution
 */
@NonNullByDefault
public class SonoffCommunicationManager implements Runnable, SonoffConnectionManagerListener {

    private static final int QUEUE_SIZE = 100;

    private final Logger logger = LoggerFactory.getLogger(SonoffCommunicationManager.class);
    private final String diagnosticSalt = UUID.randomUUID().toString();
    private final BlockingDeque<SonoffCommandMessage> queue = new LinkedBlockingDeque<>(QUEUE_SIZE);
    private final ConcurrentMap<Long, String> messageTypes = new ConcurrentHashMap<>();
    private final ConcurrentMap<Long, Pending> pending = new ConcurrentHashMap<>();
    private final ConcurrentMap<Long, ScheduledFuture<?>> scheduled = new ConcurrentHashMap<>();
    private final ConcurrentMap<Long, Boolean> cloudSends = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, SonoffCommandMessage> latestVerificationCommands = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, DeviceEvents> deviceEvents = new ConcurrentHashMap<>();
    private final AtomicLong lifecycle = new AtomicLong();
    private final AtomicLong taskIds = new AtomicLong();
    private final AtomicReference<SonoffCommandMessage> legacyInFlight = new AtomicReference<>();
    private final ScheduledExecutorService scheduler;
    private static final long RECEIPT_TIMEOUT_MS = 1000;
    private volatile long verificationDelayMs = 1000;
    private volatile boolean running;
    private final Object sendGate = new Object();
    private int activeSubmissions;
    private @Nullable Retirement retirement;

    private static final class Retirement {
        final Consumer<Consumer<@Nullable Throwable>> close;
        final CompletableFuture<Void> complete = new CompletableFuture<>();
        boolean scheduled;

        Retirement(Consumer<Consumer<@Nullable Throwable>> close) {
            this.close = close;
        }
    }

    private boolean acquireSubmission(SonoffCommandMessage message, long generation) {
        synchronized (sendGate) {
            if (!isCurrent(message, generation)) {
                return false;
            }
            activeSubmissions++;
            return true;
        }
    }

    private void releaseSubmission() {
        synchronized (sendGate) {
            activeSubmissions--;
        }
        scheduleRetirement();
    }

    private void scheduleRetirement() {
        Retirement task;
        synchronized (sendGate) {
            task = retirement;
            if (task == null || task.scheduled || activeSubmissions != 0 || running) {
                return;
            }
            task.scheduled = true;
        }
        try {
            scheduler.execute(() -> {
                try {
                    task.close.accept(error -> {
                        if (error == null) {
                            task.complete.complete(null);
                        } else {
                            task.complete.completeExceptionally(error);
                        }
                    });
                } catch (Throwable e) {
                    task.complete.completeExceptionally(e);
                    logger.warn("Failed to close retired Sonoff connections", e);
                }
            });
        } catch (RuntimeException e) {
            task.complete.completeExceptionally(e);
            logger.warn("Unable to schedule connection retirement", e);
        }
    }

    public void stop(Runnable close) {
        stopAsync(done -> {
            close.run();
            done.accept(null);
        });
    }

    public void stopAsync(Consumer<Consumer<@Nullable Throwable>> close) {
        synchronized (sendGate) {
            if (retirement == null || retirement.complete.isDone()) {
                retirement = new Retirement(close);
            }
        }
        stop();
        scheduleRetirement();
    }

    public void afterRetirement(Runnable action) {
        afterRetirement(action, error -> logger.warn("Sonoff connection retirement failed", error));
    }

    public void afterRetirement(Runnable action, Consumer<Throwable> onFailure) {
        Retirement current;
        boolean retry = false;
        synchronized (sendGate) {
            current = retirement;
            if (current != null && current.complete.isCompletedExceptionally()) {
                current = new Retirement(current.close);
                retirement = current;
                retry = true;
            }
        }
        if (current == null) {
            action.run();
            return;
        }
        if (retry) {
            scheduleRetirement();
        }
        current.complete.whenCompleteAsync((ignored, error) -> {
            if (error == null) {
                action.run();
            } else {
                onFailure.accept(error);
            }
        }, scheduler);
    }

    private void submitMessage(SonoffCommandMessage message, long generation) {
        Consumer<String> sender = listener.captureWebsocketSender();
        if (sender == null) {
            sender = listener::sendWebsocketMessage;
        }
        if (acquireSubmission(message, generation)) {
            try {
                sendMessage(message, sender);
            } finally {
                releaseSubmission();
            }
        }
    }

    private static final class DeviceEvent {
        final Runnable action;
        final @Nullable SonoffCommandMessage message;

        DeviceEvent(Runnable action, @Nullable SonoffCommandMessage message) {
            this.action = action;
            this.message = message;
        }
    }

    private final class DeviceEvents {
        final String deviceid;
        final ArrayDeque<DeviceEvent> events = new ArrayDeque<>();
        final Map<String, SonoffCommandMessage> rejected = new HashMap<>();
        boolean draining;
        boolean overloaded;

        DeviceEvents(String deviceid) {
            this.deviceid = deviceid;
        }

        void drain() {
            while (true) {
                DeviceEvent event = null;
                Map<String, SonoffCommandMessage> rejectedCommands = null;
                Set<SonoffCommandMessage> discarded = new HashSet<>();
                synchronized (deviceEvents) {
                    if (overloaded) {
                        overloaded = false;
                        rejectedCommands = new HashMap<>(rejected);
                        rejected.clear();
                        for (DeviceEvent queued : events) {
                            if (queued.message != null) {
                                discarded.add(queued.message);
                            }
                        }
                        events.clear();
                    } else {
                        event = events.poll();
                        if (event == null) {
                            draining = false;
                            deviceEvents.remove(deviceid, this);
                            return;
                        }
                    }
                }
                try {
                    if (rejectedCommands != null) {
                        failOverloadedDevice(deviceid, rejectedCommands, discarded);
                    } else if (event != null) {
                        event.action.run();
                    }
                } catch (RuntimeException e) {
                    logger.warn("Device event failed", e);
                    if (event != null && event.message != null) {
                        event.message.cancel();
                    }
                    synchronized (deviceEvents) {
                        overloaded = true;
                        if (event != null && event.message != null) {
                            String key = verificationKey(event.message);
                            if (key != null) {
                                rejected.put(key, event.message);
                            }
                        }
                    }
                }
            }
        }
    }

    private boolean deviceEvent(String deviceid, Runnable event, @Nullable SonoffCommandMessage rejectedCommand) {
        DeviceEvents dispatcher;
        boolean accepted;
        boolean start;
        synchronized (deviceEvents) {
            dispatcher = deviceEvents.computeIfAbsent(deviceid, DeviceEvents::new);
            accepted = dispatcher.events.size() < QUEUE_SIZE;
            if (accepted) {
                dispatcher.events.add(new DeviceEvent(event, rejectedCommand));
            } else {
                dispatcher.overloaded = true;
                if (rejectedCommand != null) {
                    rejectedCommand.cancel();
                    String key = verificationKey(rejectedCommand);
                    if (key != null) {
                        dispatcher.rejected.put(key, rejectedCommand);
                    }
                }
            }
            start = !dispatcher.draining;
            dispatcher.draining = true;
        }
        if (!accepted) {
            logger.warn("Device event queue full for {}; pending operations will be marked unverified", deviceid);
        }
        if (start) {
            scheduler.execute(dispatcher::drain);
        }
        return accepted;
    }

    private boolean deviceEvent(String deviceid, Runnable event) {
        return deviceEvent(deviceid, event, null);
    }

    private boolean deviceEvent(SonoffCommandMessage message, Runnable event) {
        return deviceEvent(message.getDeviceid(), event, message);
    }

    private void failOverloadedDevice(String deviceid, Map<String, SonoffCommandMessage> rejected,
            Set<SonoffCommandMessage> discarded) {
        discarded.forEach(SonoffCommandMessage::cancel);
        rejected.values().forEach(SonoffCommandMessage::cancel);
        pending.forEach((sequence, request) -> {
            if (request.message.getDeviceid().equals(deviceid) && pending.remove(sequence, request)) {
                request.message.cancel();
                if (request.message.isCoreSettingVerification()) {
                    discarded.add(request.message);
                }
                cloudSends.remove(sequence);
                legacyInFlight.compareAndSet(request.message, null);
            }
        });
        queue.removeIf(message -> {
            if (message.getDeviceid().equals(deviceid)) {
                message.cancel();
                discarded.add(message);
                return true;
            }
            return false;
        });
        SonoffCommandMessage active = legacyInFlight.get();
        if (active != null && active.getDeviceid().equals(deviceid)) {
            active.cancel();
            legacyInFlight.compareAndSet(active, null);
        }
        latestVerificationCommands.forEach((key, message) -> {
            if (message.getDeviceid().equals(deviceid) && latestVerificationCommands.remove(key, message)) {
                message.cancel();
                if (message.isCoreSettingVerification()) {
                    discarded.add(message);
                }
                relayStatus(message, "UNVERIFIED");
            }
        });
        Map<String, SonoffCommandMessage> unverified = new HashMap<>();
        for (SonoffCommandMessage message : discarded) {
            String key = verificationKey(message);
            if (key != null) {
                unverified.put(key, message);
            }
        }
        unverified.putAll(rejected);
        unverified.values().forEach(message -> relayStatus(message, "UNVERIFIED"));
        discarded.forEach(message -> message.completeCoreSettingVerification(false));
        rejected.values().forEach(message -> message.completeCoreSettingVerification(false));
    }

    private void scheduleDevice(SonoffCommandMessage message, long delay, Runnable event) {
        schedule(delay, () -> deviceEvent(message, event));
    }

    private static final class Pending {
        final SonoffCommandMessage message;
        final int attempt;
        final long generation;
        final boolean query;

        Pending(SonoffCommandMessage message, int attempt, long generation, boolean query) {
            this.message = message;
            this.attempt = attempt;
            this.generation = generation;
            this.query = query;
        }
    }

    private final Gson gson;
    private final SonoffCommunicationManagerListener listener;

    private String mode = "";
    private String apiKey = "";

    private volatile Boolean lanConnected = false;
    private volatile Boolean cloudConnected = false;

    public SonoffCommunicationManager(SonoffCommunicationManagerListener listener, Gson gson,
            ScheduledExecutorService scheduler) {
        this.gson = gson;
        this.listener = listener;
        this.scheduler = scheduler;
    }

    public synchronized void start(String mode) {
        this.mode = mode;
        startRunning();
    }

    public synchronized void stop() {
        stopRunning();
        queue.clear();
        scheduled.values().forEach(task -> task.cancel(false));
        scheduled.clear();
        pending.clear();
        legacyInFlight.set(null);
        cloudSends.clear();
        messageTypes.clear();
    }

    public synchronized void startRunning() {
        if (!running) {
            synchronized (sendGate) {
                lifecycle.incrementAndGet();
                this.running = true;
            }
        }
    }

    public synchronized void stopRunning() {
        if (running) {
            synchronized (sendGate) {
                this.running = false;
                lifecycle.incrementAndGet();
                SonoffCommandMessage queued;
                while ((queued = queue.poll()) != null) {
                    queued.cancel();
                }
                latestVerificationCommands.values().forEach(SonoffCommandMessage::cancel);
                pending.values().forEach(request -> request.message.cancel());
                legacyInFlight.set(null);
            }
            scheduled.values().forEach(task -> task.cancel(false));
            scheduled.clear();
            pending.clear();
            cloudSends.clear();
            messageTypes.clear();
            latestVerificationCommands.forEach((key, message) -> deviceEvent(message, () -> {
                if (latestVerificationCommands.remove(key, message)) {
                    relayStatus(message, "UNVERIFIED");
                    message.completeCoreSettingVerification(false);
                }
            }));
        }
    }

    @Override
    public void run() {
        final SonoffCommandMessage message;
        final long generation;
        synchronized (sendGate) {
            if (legacyInFlight.get() != null || !running) {
                return;
            }
            message = queue.poll();
            if (message == null) {
                return;
            }
            generation = message.getQueueGeneration();
            if (generation != lifecycle.get() || message.isCancelled()) {
                return;
            }
            if (!message.isRelayVerification() && !message.isSettingVerification()
                    && !message.getCommand().equals("devices") && !message.getCommand().equals("device")
                    && !message.getCommand().equals("consumption") && !message.getCommand().equals("uiActive")) {
                legacyInFlight.set(message);
            }
        }
        deviceEvent(message, () -> {
            if (!isCurrent(message, generation)) {
                legacyInFlight.compareAndSet(message, null);
                message.completeCoreSettingVerification(false);
                return;
            }
            if (message.getSequence().equals(0L)) {
                message.setSequence();
            }
            if (message.getCommand().equals("devices") || message.getCommand().equals("device")) {
                submitMessage(message, generation);
            } else if (message.getCommand().equals("consumption") || message.getCommand().equals("uiActive")) {
                messageTypes.put(message.getSequence(), message.getCommand());
                submitMessage(message, generation);
            } else {
                sendAttempt(message, 1, generation);
            }
        });
    }

    private boolean isCurrent(SonoffCommandMessage message, long generation) {
        String key = verificationKey(message);
        return !message.isCancelled() && running && lifecycle.get() == generation
                && (key == null || latestVerificationCommands.get(key) == message);
    }

    private synchronized void schedule(long delay, Runnable task) {
        if (!running) {
            return;
        }
        long id = taskIds.incrementAndGet();
        ScheduledFuture<?> future = scheduler.schedule(() -> {
            try {
                task.run();
            } finally {
                synchronized (SonoffCommunicationManager.this) {
                    scheduled.remove(id);
                }
            }
        }, Math.max(1, delay), TimeUnit.MILLISECONDS);
        scheduled.put(id, future);
    }

    private void sendAttempt(SonoffCommandMessage message, int attempt, long generation) {
        if (!isCurrent(message, generation)) {
            return;
        }
        if (message.isLanPoll()) {
            submitMessage(message, generation);
            finish(message);
            return;
        }
        if (attempt > 1) {
            message.setSequence();
        }
        Long sequence = message.getSequence();
        Pending request = new Pending(message, attempt, generation, false);
        pending.put(sequence, request);
        scheduleDevice(message, RECEIPT_TIMEOUT_MS, () -> {
            if (pending.remove(sequence, request)) {
                boolean cloud = Boolean.TRUE.equals(cloudSends.remove(sequence));
                if (cloud && message.isSettingVerification() && !canRetry(request)) {
                    if (isCurrent(message, generation)) {
                        logSettingResult(message, "receipt-timeout", null);
                        scheduleDevice(message, verificationDelayMs, () -> queryState(request));
                    }
                } else {
                    commandFailed(request, "receipt timed out", true, "UNVERIFIED");
                }
            }
        });
        if (isCurrent(message, generation)) {
            submitMessage(message, generation);
        } else {
            pending.remove(sequence, request);
        }
    }

    private void commandFailed(Pending request, String reason, boolean retryable, String finalStatus) {
        SonoffCommandMessage message = request.message;
        if (!isCurrent(message, request.generation)) {
            return;
        }
        if (message.isSettingVerification()) {
            logSettingResult(message, retryable ? "receipt-timeout" : "receipt-rejected", null);
        } else {
            logger.warn("Command {} for device {} was not confirmed: {} (attempt {})", message.getCommand(),
                    message.getDeviceid(), reason, request.attempt);
        }
        if (retryable && canRetry(request)) {
            scheduleDevice(message, RECEIPT_TIMEOUT_MS * request.attempt,
                    () -> sendAttempt(message, request.attempt + 1, request.generation));
        } else {
            relayStatus(message, finalStatus);
            finish(message);
        }
    }

    private static boolean canRetry(Pending request) {
        SonoffCommandMessage message = request.message;
        return request.attempt < 3 && message.allowsReceiptRetry()
                && (!message.isRelayVerification() || message.isRelayRetry());
    }

    private void relayStatus(SonoffCommandMessage message, String status) {
        if (message.isRelayVerification()) {
            SonoffDeviceListener deviceListener = listener.getListener(message.getDeviceid());
            Object params = message.getParams();
            int outlet = params instanceof MultiSwitch multi ? multi.getSwitches().get(0).getOutlet() : 0;
            if (deviceListener != null) {
                deviceListener.updateRelayVerification(outlet, status);
            }
        }
    }

    private void finish(SonoffCommandMessage message) {
        finish(message, false);
    }

    private void finish(SonoffCommandMessage message, boolean usableCoreSnapshot) {
        legacyInFlight.compareAndSet(message, null);
        String key = verificationKey(message);
        if (key != null) {
            latestVerificationCommands.remove(key, message);
        }
        message.completeCoreSettingVerification(usableCoreSnapshot && !message.isCancelled());
    }

    private void receipt(Long sequence, JsonObject response, boolean cloud) {
        Pending request = pending.get(sequence);
        if (request == null) {
            cloudSends.remove(sequence);
            return;
        }
        if (!request.query && request.message.isSettingVerification() && !hasReceiptCode(response)) {
            // A state update can echo the sequence without acknowledging the write.
            return;
        }
        if (!pending.remove(sequence, request)) {
            return;
        }
        cloudSends.remove(sequence);
        if (!isCurrent(request.message, request.generation)) {
            request.message.completeCoreSettingVerification(false);
            return;
        }
        if (request.query) {
            handleQuery(request, response);
        } else if (!isSuccess(response)) {
            JsonElement error = response.get("error");
            String status = error == null || error.isJsonNull() || !error.isJsonPrimitive() ? "UNVERIFIED" : "FAILED";
            commandFailed(request, "receipt was rejected or malformed", false, status);
        } else if (cloud && verificationKey(request.message) != null) {
            scheduleDevice(request.message, verificationDelayMs, () -> queryState(request));
        } else {
            relayStatus(request.message, "NOT_VERIFIED");
            finish(request.message);
        }
    }

    private @Nullable String verificationKey(SonoffCommandMessage message) {
        if (message.isSettingVerification()) {
            return message.getDeviceid() + ":setting:" + message.getCommand();
        }
        if (!message.isRelayVerification()) {
            return null;
        }
        Object params = message.getParams();
        if (params instanceof SingleSwitch) {
            return message.getDeviceid() + ":switch";
        }
        if (params instanceof MultiSwitch multi && multi.getSwitches().size() == 1) {
            return message.getDeviceid() + ":" + multi.getSwitches().get(0).getOutlet();
        }
        return null;
    }

    private static boolean hasReceiptCode(JsonObject response) {
        JsonElement error = response.get("error");
        return error != null && error.isJsonPrimitive() && error.getAsString().matches("-?[0-9]{1,9}");
    }

    private static boolean isSuccess(JsonObject response) {
        JsonElement error = response.get("error");
        return error != null && error.isJsonPrimitive() && "0".equals(error.getAsString());
    }

    private void queryState(Pending command) {
        SonoffCommandMessage message = command.message;
        if (!isCurrent(message, command.generation)) {
            message.completeCoreSettingVerification(false);
            return;
        }
        if (!cloudConnected) {
            if (message.isSettingVerification()) {
                logSettingResult(message, "disconnected", null);
            } else {
                logger.warn("Could not verify command for device {}: cloud disconnected", message.getDeviceid());
            }
            relayStatus(message, "UNVERIFIED");
            finish(message);
            return;
        }
        Long sequence = SonoffCommandMessageUtilities.getSequence();
        Pending query = new Pending(message, command.attempt, command.generation, true);
        pending.put(sequence, query);
        scheduleDevice(message, RECEIPT_TIMEOUT_MS * 5, () -> {
            if (pending.remove(sequence, query) && isCurrent(message, command.generation)) {
                if (message.isSettingVerification()) {
                    logSettingResult(message, "timeout", null);
                } else {
                    logger.warn("Could not verify command for device {}: query timed out", message.getDeviceid());
                }
                relayStatus(message, "UNVERIFIED");
                finish(message);
            }
        });
        JsonObject request = new JsonObject();
        request.addProperty("action", "query");
        request.addProperty("apikey", ownerApiKey(message.getDeviceid()));
        request.addProperty("selfApikey", apiKey);
        request.addProperty("deviceid", message.getDeviceid());
        request.addProperty("userAgent", "app");
        request.addProperty("sequence", sequence);
        request.add("params", new JsonArray());
        Consumer<String> sender = listener.captureWebsocketSender();
        if (sender == null) {
            sender = listener::sendWebsocketMessage;
        }
        if (acquireSubmission(message, command.generation)) {
            try {
                sender.accept(gson.toJson(request));
            } finally {
                releaseSubmission();
            }
        } else {
            pending.remove(sequence, query);
            message.completeCoreSettingVerification(false);
        }
    }

    private void handleQuery(Pending request, JsonObject response) {
        SonoffCommandMessage message = request.message;
        JsonObject expectedCoreSettings = message.getExpectedCoreSettings();
        if (expectedCoreSettings != null) {
            handleCoreSettingQuery(request, response, expectedCoreSettings);
            return;
        }
        SettingVerification verification = message.getSettingVerification();
        if (verification != null) {
            handleSettingQuery(request, response, verification);
            return;
        }
        logQueryResponse(message, response);
        JsonElement id = response.get("deviceid");
        if ((response.has("error") && !isSuccess(response))
                || (id != null && !id.isJsonNull()
                        && (!id.isJsonPrimitive() || !id.getAsJsonPrimitive().isString()
                                || !message.getDeviceid().equals(id.getAsString())))
                || !response.has("params") || !response.get("params").isJsonObject()) {
            logger.warn("Could not verify command for device {}: invalid query response", message.getDeviceid());
            relayStatus(message, "UNVERIFIED");
            finish(message);
            return;
        }
        JsonObject params = response.getAsJsonObject("params");
        Boolean matches = matchesRelay(message, params);
        if (matches == null) {
            logger.warn("Could not verify command for device {}: requested state missing or invalid",
                    message.getDeviceid());
            relayStatus(message, "UNVERIFIED");
            finish(message);
            return;
        }
        // A query may include other outlets whose newer commands are in flight. Publish only the requested outlet.
        JsonObject filtered = new JsonObject();
        Object command = message.getParams();
        if (command instanceof SingleSwitch) {
            filtered.add("switch", params.get("switch").deepCopy());
        } else if (command instanceof MultiSwitch multi) {
            int outlet = multi.getSwitches().get(0).getOutlet();
            JsonArray switches = new JsonArray();
            JsonObject entry = new JsonObject();
            entry.addProperty("outlet", outlet);
            entry.addProperty("switch", relayObservation(message, params));
            switches.add(entry);
            filtered.add("switches", switches);
        }
        if (!isCurrent(message, request.generation)) {
            return;
        }
        JsonObject state = new JsonObject();
        state.addProperty("deviceid", message.getDeviceid());
        state.add("params", filtered);
        SonoffDeviceState deviceState = listener.getState(message.getDeviceid());
        SonoffDeviceListener deviceListener = listener.getListener(message.getDeviceid());
        if (deviceState != null && deviceListener != null && isCurrent(message, request.generation)) {
            deviceState.updateState(state);
            int outlet = command instanceof MultiSwitch multi ? multi.getSwitches().get(0).getOutlet() : 0;
            deviceListener.updateVerifiedRelay(deviceState, outlet);
        }
        if (matches) {
            logger.debug("Verified command for device {}", message.getDeviceid());
            relayStatus(message, "VERIFIED");
            finish(message);
        } else {
            commandFailed(request, "device reported a different state", true, "FAILED");
        }
    }

    private void handleSettingQuery(Pending query, JsonObject response, SettingVerification verification) {
        SonoffCommandMessage message = query.message;
        JsonElement id = response.get("deviceid");
        if (id != null && (!id.isJsonPrimitive() || !id.getAsJsonPrimitive().isString()
                || !message.getDeviceid().equals(id.getAsString()))) {
            logSettingResult(message, "wrong-device", null);
            finish(message);
            return;
        }
        if (response.has("error") && !isSuccess(response)) {
            logSettingResult(message, "query-rejected", null);
            finish(message);
            return;
        }

        String parameter = message.getCommand();
        JsonElement params = response.get("params");
        JsonElement value = params != null && params.isJsonObject() ? params.getAsJsonObject().get(parameter) : null;
        JsonPrimitive observed = verification.setting().normalize(value, true, verification.model());
        if (observed == null) {
            String outcome = value != null && !"Boolean".equals(verification.setting().diagnosticType())
                    ? "invalid-value"
                    : "missing";
            logSettingResult(message, outcome, null);
            finish(message);
            return;
        }

        SonoffDeviceState state = listener.getState(message.getDeviceid());
        if (!isCurrent(message, query.generation)) {
            return;
        }
        if (state != null && !verification.matchesUiid(state.getUiid())) {
            logSettingResult(message, "wrong-model", null);
            finish(message);
            return;
        }
        if (state != null) {
            SonoffDeviceListener deviceListener = listener.getListener(message.getDeviceid());
            JsonObject filtered = new JsonObject();
            filtered.add(parameter, observed);
            JsonObject report = new JsonObject();
            report.addProperty("deviceid", message.getDeviceid());
            report.add("params", filtered);
            state.updateState(report);
            if (deviceListener != null) {
                deviceListener.updateVerifiedSetting(state, parameter);
            }
        }
        logSettingResult(message, verification.expected().equals(observed) ? "verified" : "mismatch", observed);
        finish(message);
    }

    private void handleCoreSettingQuery(Pending query, JsonObject response, JsonObject expected) {
        SonoffCommandMessage message = query.message;
        String deviceId = message.getDeviceid();
        JsonElement id = response.get("deviceid");
        if (id != null && (!id.isJsonPrimitive() || !id.getAsJsonPrimitive().isString()
                || !deviceId.equals(id.getAsString()))) {
            logSettingResult(message, "wrong-device", null);
            finish(message);
            return;
        }
        if (response.has("error") && !isSuccess(response)) {
            logSettingResult(message, "query-rejected", null);
            finish(message);
            return;
        }
        String group = message.getCommand();
        JsonElement params = response.get("params");
        if (params == null || !params.isJsonObject()) {
            logSettingResult(message, "missing", null);
            finish(message);
            return;
        }
        JsonObject settings = params.getAsJsonObject();
        JsonObject filtered = new JsonObject();
        if ("temControlThresholds".equals(group)) {
            copySetting(settings, filtered, "temControlMinValue");
            copySetting(settings, filtered, "temControlMaxValue");
        } else {
            copySetting(settings, filtered, group);
        }
        if (!SonoffCoreSettings.isUsableSnapshot(group, filtered)) {
            logSettingResult(message, "missing-or-invalid", null);
            finish(message);
            return;
        }
        SonoffDeviceState state = listener.getState(deviceId);
        SonoffDeviceListener deviceListener = listener.getListener(deviceId);
        if (state == null || state.getUiid() != SonoffThermostatModel.THERMOSTAT_CORE.uiid()
                || deviceListener == null) {
            logSettingResult(message, "wrong-model-or-unavailable", null);
            finish(message);
            return;
        }
        if (!isCurrent(message, query.generation)) {
            finish(message);
            return;
        }
        JsonObject report = new JsonObject();
        report.addProperty("deviceid", deviceId);
        report.add("params", filtered);
        state.updateState(report);
        deviceListener.updateVerifiedSetting(state, group);
        logSettingResult(message, matchesCoreSettings(expected, filtered) ? "verified" : "mismatch", null);
        finish(message, true);
    }

    private static void copySetting(JsonObject settings, JsonObject filtered, String key) {
        JsonElement field = settings.get(key);
        if (field != null) {
            filtered.add(key, field.deepCopy());
        }
    }

    private static boolean matchesCoreSettings(JsonElement expected, @Nullable JsonElement observed) {
        if (observed == null) {
            return false;
        }
        if (expected.isJsonObject() && observed.isJsonObject()) {
            JsonObject parameters = observed.getAsJsonObject();
            return expected.getAsJsonObject().entrySet().stream()
                    .allMatch(entry -> matchesCoreSettings(entry.getValue(), parameters.get(entry.getKey())));
        }
        if (expected.isJsonPrimitive() && observed.isJsonPrimitive()) {
            JsonPrimitive requested = expected.getAsJsonPrimitive();
            JsonPrimitive response = observed.getAsJsonPrimitive();
            if (requested.isNumber() && response.isNumber()) {
                return requested.getAsBigDecimal().compareTo(response.getAsBigDecimal()) == 0;
            }
            return requested.equals(response);
        }
        if (expected.isJsonArray() && observed.isJsonArray()) {
            JsonArray expectedEntries = expected.getAsJsonArray();
            JsonArray observedEntries = observed.getAsJsonArray();
            if (expectedEntries.size() != observedEntries.size()) {
                return false;
            }
            for (int index = 0; index < expectedEntries.size(); index++) {
                if (!matchesCoreSettings(expectedEntries.get(index), observedEntries.get(index))) {
                    return false;
                }
            }
            return true;
        }
        return expected.isJsonNull() && observed.isJsonNull();
    }

    private void logSettingResult(SonoffCommandMessage message, String outcome, @Nullable JsonPrimitive observed) {
        SettingVerification verification = message.getSettingVerification();
        if (logger.isDebugEnabled() && verification != null) {
            logger.debug("Cloud {} setting device={} parameter={} outcome={} expected={} observed={}",
                    verification.setting().diagnosticType(), diagnosticDeviceTag(message), message.getCommand(),
                    outcome, verification.expected().getAsString(), observed != null ? observed.getAsString() : null);
        } else if (logger.isDebugEnabled() && message.isCoreSettingVerification()) {
            logger.debug("Cloud Core setting device={} parameter={} outcome={}", diagnosticDeviceTag(message),
                    message.getCommand(), outcome);
        }
    }

    private String diagnosticDeviceTag(SonoffCommandMessage message) {
        return UUID.nameUUIDFromBytes((diagnosticSalt + message.getDeviceid()).getBytes(StandardCharsets.UTF_8))
                .toString().substring(0, 12);
    }

    private String ownerApiKey(String deviceid) {
        SonoffDeviceState state = listener.getState(deviceid);
        String owner = state == null ? null : state.getOwnerApiKey();
        return owner == null || owner.isBlank() ? apiKey : owner;
    }

    private void logQueryResponse(SonoffCommandMessage message, JsonObject response) {
        if (!logger.isDebugEnabled()) {
            return;
        }
        String tag = diagnosticDeviceTag(message);
        Object command = message.getParams();
        String outlet = command instanceof MultiSwitch multi && multi.getSwitches().size() == 1
                ? String.valueOf(multi.getSwitches().get(0).getOutlet())
                : "single";
        JsonElement error = response.get("error");
        String errorCode = "absent";
        if (error != null) {
            String raw = error.isJsonPrimitive() ? error.getAsString() : "";
            errorCode = raw.matches("-?[0-9]{1,9}") ? raw : "invalid";
        }
        JsonElement params = response.get("params");
        String observed = params != null && params.isJsonObject() ? relayObservation(message, params.getAsJsonObject())
                : "missing";
        logger.debug("Cloud relay query device={} outlet={} error={} observed={}", tag, outlet, errorCode, observed);
    }

    private String relayObservation(SonoffCommandMessage message, JsonObject params) {
        Object command = message.getParams();
        if (command instanceof SingleSwitch) {
            return switchValue(params.get("switch"));
        }
        if (command instanceof MultiSwitch multi && multi.getSwitches().size() == 1) {
            Integer target = multi.getSwitches().get(0).getOutlet();
            JsonElement switches = params.get("switches");
            if (target == null || switches == null || !switches.isJsonArray()) {
                return "missing";
            }
            String observed = "missing";
            boolean found = false;
            for (JsonElement element : switches.getAsJsonArray()) {
                if (!element.isJsonObject()) {
                    continue;
                }
                JsonObject entry = element.getAsJsonObject();
                JsonElement outlet = entry.get("outlet");
                if (outlet == null || !outlet.isJsonPrimitive() || !target.toString().equals(outlet.getAsString())) {
                    continue;
                }
                if (found) {
                    return "invalid";
                }
                found = true;
                observed = switchValue(entry.get("switch"));
            }
            return observed;
        }
        return "invalid";
    }

    private static String switchValue(@Nullable JsonElement value) {
        if (value == null || value.isJsonNull()) {
            return "missing";
        }
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            return "invalid";
        }
        String raw = value.getAsString();
        return raw.equals("on") || raw.equals("off") ? raw : "invalid";
    }

    private @Nullable Boolean matchesRelay(SonoffCommandMessage message, JsonObject params) {
        String observed = relayObservation(message, params);
        if (!observed.equals("on") && !observed.equals("off")) {
            return null;
        }
        Object command = message.getParams();
        String expected = command instanceof SingleSwitch single ? single.getSwitch()
                : command instanceof MultiSwitch multi && multi.getSwitches().size() == 1
                        ? multi.getSwitches().get(0).getSwitch()
                        : null;
        return expected == null || (!expected.equals("on") && !expected.equals("off")) ? null
                : expected.equals(observed);
    }

    void setVerificationDelayMs(long delay) {
        verificationDelayMs = delay;
    }

    // Add the messsage to the queue
    public void queueMessage(SonoffCommandMessage message) {
        long generation = lifecycle.get();
        deviceEvent(message.getDeviceid(), () -> {
            boolean queued = false;
            String key = null;
            SonoffCommandMessage previous = null;
            synchronized (sendGate) {
                if (!message.isCancelled() && running && lifecycle.get() == generation) {
                    message.setSequence();
                    message.setQueueGeneration(generation);
                    key = verificationKey(message);
                    if (key != null) {
                        previous = latestVerificationCommands.put(key, message);
                    }
                    queued = addToQueue(message);
                    if (!queued && key != null) {
                        latestVerificationCommands.remove(key, message);
                    }
                }
            }
            if (previous != null && previous != message) {
                previous.completeCoreSettingVerification(false);
            }
            if (key != null) {
                relayStatus(message, queued ? "PENDING" : "UNVERIFIED");
            }
            if (!queued) {
                message.completeCoreSettingVerification(false);
            }
        }, message);
    }

    private boolean addToQueue(SonoffCommandMessage message) {
        boolean priority = false;
        Object params = message.getParams();
        if (message.getCommand().equals("switch")) {
            if (params instanceof SingleSwitch single) {
                priority = single.getSwitch() != null;
            } else if (params instanceof CircuitBreakerSwitch breaker) {
                priority = breaker.getSwitch() != null;
            }
        } else if (message.getCommand().equals("switches") && params instanceof MultiSwitch multi) {
            priority = !multi.getSwitches().isEmpty();
        }
        boolean added = priority ? queue.offerFirst(message) : queue.offerLast(message);
        if (!added) {
            if (message.isCoreSettingVerification()) {
                logSettingResult(message, "queue-full", null);
            } else {
                logger.warn("Command queue full; command for device {} was not queued", message.getDeviceid());
            }
            message.cancel();
        }
        return added;
    }

    /**
     * Forward messages to the appropriate connection
     */
    public void sendMessage(SonoffCommandMessage message) {
        sendMessage(message, listener::sendWebsocketMessage);
    }

    private void sendMessage(SonoffCommandMessage message, Consumer<String> sender) {
        logger.debug("************* SEND MESSAGE START *************");
        if (message.isCoreSettingVerification()) {
            logSettingResult(message, "sending", null);
        } else {
            logger.debug("Command: {}, DeviceID: {}, Sequence: {}", message.getCommand(), message.getDeviceid(),
                    message.getSequence());
        }
        logger.debug("LAN supported: {}, LAN connected: {}, Cloud connected: {}, Mode: {}", message.getLanSupported(),
                lanConnected, cloudConnected, mode);

        if (message.isLanPoll() && (!message.getLanSupported() || !lanConnected)) {
            logger.debug("Skipping LAN poll while LAN is unavailable");
            return;
        }

        // Send Api Device requests
        if (message.getCommand().equals("device") || message.getCommand().equals("devices")) {
            logger.debug("API request - forwarding to API handler");
            listener.sendApiMessage(message.getDeviceid());
            logger.debug("************* SEND MESSAGE END (API) *************");
            return;
        }

        // Dont send commands if not supported by local mode
        if (!message.getLanSupported() && mode.equals("local")) {
            if (message.isCoreSettingVerification()) {
                logSettingResult(message, "cloud-required", null);
            } else {
                logger.warn("Cannot send command {} for device {}, Not supported by local mode", message.getCommand(),
                        message.getDeviceid());
            }
            logger.debug("************* SEND MESSAGE END (UNSUPPORTED) *************");
            return;
        }

        // If local supported see if we can send it
        String ipaddress = "";
        String deviceKey = "";
        String url = "";
        if (message.getLanSupported() && lanConnected) {
            logger.debug("Attempting LAN transmission...");
            SonoffDeviceState state = listener.getState(message.getDeviceid());
            if (state != null) {
                deviceKey = state.getDeviceKey();
                ipaddress = state.getIpAddress().toString();
                if (!ipaddress.equals("")) {
                    url = "http://" + ipaddress + ":8081/zeroconf/" + message.getCommand();
                    logger.debug("Device state found - IP: {}, URL: {}", ipaddress, url);
                } else {
                    logger.debug("No IP address available for deviceid: {}", message.getDeviceid());
                }
            } else {
                logger.debug("Device state NOT found for deviceid: {}", message.getDeviceid());
            }

            // Send LAN Message
            if (!ipaddress.equals("")) {
                logger.debug("Sending message via LAN to: {}", url);
                String paramsJson = gson.toJson(message.getParams());
                logger.debug("LAN Command params JSON (before encryption): {}", paramsJson);
                listener.sendLanMessage(url, new SonoffCommandMessageEncryptionUtilities().encrypt(paramsJson,
                        deviceKey, message.getDeviceid(), message.getSequence()));
                logger.debug("************* SEND MESSAGE END (LAN) *************");
                return;
            } else {
                logger.debug("LAN transmission skipped - no IP address available");
            }
        }

        if (message.isLanPoll()) {
            logger.debug("Skipping LAN poll without a usable LAN endpoint");
            return;
        }

        // Send Websocket Message
        if (cloudConnected) {
            logger.debug("Sending message via Cloud WebSocket");

            // Special logging for consumption polling requests
            if (message.getCommand().equals("consumption")) {
                logger.info("========== CONSUMPTION POLLING REQUEST ==========");
                logger.info("Device ID: {}", message.getDeviceid());
                logger.info("Sequence: {}", message.getSequence());
                logger.info("Command: {}", message.getCommand());
            }

            String params = gson.toJson(message.getParams().getCommand());
            if (!message.isCoreSettingVerification()) {
                logger.debug("Command params JSON: {}", params);
            }
            WebsocketRequest request = new WebsocketRequest(message.getSequence(), ownerApiKey(message.getDeviceid()),
                    apiKey, message.getDeviceid(), gson.fromJson(params, JsonObject.class));
            String fullRequest = gson.toJson(request);

            // Log full consumption request
            if (message.getCommand().equals("consumption")) {
                logger.debug("Consumption request prepared for sequence {}", message.getSequence());
                logger.info("=================================================");
            } else {
                logger.debug("WebSocket request prepared for sequence {}", message.getSequence());
            }

            if (pending.containsKey(message.getSequence())) {
                cloudSends.put(message.getSequence(), Boolean.TRUE);
            }
            sender.accept(fullRequest);
            logger.debug("************* SEND MESSAGE END (CLOUD) *************");
            return;
        }

        if (message.isCoreSettingVerification()) {
            logSettingResult(message, "disconnected", null);
            return;
        }

        // Log if we cant send
        logger.error("************* SEND MESSAGE FAILED *************");
        logger.error("Cannot send command {}, all connections are offline for deviceid {}", message.getCommand(),
                message.getDeviceid());
        logger.error("LAN connected: {}, Cloud connected: {}, Mode: {}", lanConnected, cloudConnected, mode);
        logger.error("************* SEND MESSAGE END (OFFLINE) *************");
    }

    /**
     * Processes and forwards incoming states to the appropriate device handler
     */
    private void processState(JsonObject device, Boolean encrypted) {
        JsonElement id = device.get("deviceid");
        if (id == null || id.isJsonNull()) {
            logger.debug("Cannot process state without device id");
            return;
        }
        long generation = lifecycle.get();
        deviceEvent(id.getAsString(), () -> {
            if (running && generation == lifecycle.get()) {
                processStateNow(device, encrypted);
            }
        });
    }

    private void processStateNow(JsonObject device, Boolean encrypted) {
        JsonElement deviceidElement = device.get("deviceid");
        if (deviceidElement == null || deviceidElement.isJsonNull()) {
            logger.warn("Cannot process state - device object missing 'deviceid' field: {}", device);
            return;
        }

        String deviceid = deviceidElement.getAsString();
        SonoffDeviceState state = listener.getState(deviceid);
        if (state == null) {
            logger.debug("The device {} doesnt exist, unable to set state", deviceid);
            return;
        }

        // LAN messages need to be decrypted first
        if (encrypted) {
            logger.trace("Decrypting LAN message for {}", deviceid);
            String ipAddress = device.get("localAddress") != null ? device.get("localAddress").getAsString() : "";
            JsonObject params = gson.fromJson(
                    new SonoffCommandMessageEncryptionUtilities().decrypt(device, state.getDeviceKey()),
                    JsonObject.class);
            device.add("params", params);
            if (!ipAddress.equals("")) {
                device.addProperty("ipaddress", ipAddress);
            }
            logger.trace("LAN message decrypted for {}", deviceid);
        }

        state.updateState(device);
        logger.debug("Updated state for {}", deviceid);
        SonoffDeviceListener deviceListener = listener.getListener(deviceid);
        if (deviceListener != null) {
            deviceListener.updateDevice(state);
            logger.trace("Forwarded state to device {}", deviceid);
        } else {
            logger.debug("Unable to forward state for {} as no listener present", deviceid);
        }
    }

    @Override
    public void websocketMessage(String message) {
        String messageType = "";
        String messageAction = "";
        String messageErrorCode = "";
        String messageError = "";

        JsonObject response = gson.fromJson(message, JsonObject.class);
        if (response != null) {
            JsonElement action = response.get("action"); // .getAsString();
            JsonElement seq = response.get("sequence"); // .getAsString();
            JsonElement errorCode = response.get("error"); // .getAsInt();
            if (response.get("reason") != null) {
                messageError = response.get("reason") != null ? response.get("reason").getAsString() : "No reason";
            }
            if (seq != null) {
                Long sequence = Long.parseLong(seq.getAsString());
                String type = messageTypes.get(sequence);
                messageType = type != null ? type : messageType;
                Pending current = pending.get(sequence);
                if (current != null) {
                    boolean query = current.query;
                    boolean cloud = Boolean.TRUE.equals(cloudSends.get(sequence));
                    deviceEvent(current.message, () -> receipt(sequence, response, cloud));
                    if (query) {
                        return;
                    }
                }
            }
            if (action != null) {
                messageAction = action.getAsString();
            }
            if (errorCode != null) {
                messageErrorCode = errorCode.getAsString();
            }

            if (messageType.equals("query")) {
                return;
            }

            // Process any state messages
            if (messageAction.equals("update") || messageAction.equals("sysmsg")) {
                JsonObject device = gson.fromJson(response, JsonObject.class);
                if (device != null) {
                    processState(device, false);
                }
                return;
            }

            // Process Other messages
            if (seq != null) {

                // Process streaming data activation
                if (messageType.equals("uiActive")) {
                    messageTypes.remove(Long.parseLong(seq.getAsString()));
                    if (!messageErrorCode.equals("0")) {
                        JsonElement deviceid = response.get("deviceid");
                        String id = deviceid != null ? deviceid.getAsString() : "unknown";
                        logger.trace("Streaming Data Activation Error {} - {} ,For Device:{}", messageErrorCode,
                                messageError, id);
                    }

                    return;
                }

                // Consumption message
                if (messageType.equals("consumption")) {
                    messageTypes.remove(Long.parseLong(seq.getAsString()));
                    logger.info("========== CONSUMPTION POLLING RESPONSE ==========");
                    logger.debug("Consumption response received");

                    JsonObject device = gson.fromJson(response, JsonObject.class);
                    if (device != null) {
                        JsonElement deviceidElement = device.get("deviceid");
                        String deviceid = deviceidElement != null && !deviceidElement.isJsonNull()
                                ? deviceidElement.getAsString()
                                : "unknown";
                        logger.info("Device ID: {}", deviceid);

                        // Safely get config field - may be null for some devices
                        JsonElement configElement = device.get("config");
                        logger.info("Config field present: {}, is null: {}", configElement != null,
                                configElement != null ? configElement.isJsonNull() : "n/a");

                        if (configElement != null && !configElement.isJsonNull()) {
                            try {
                                JsonObject params = configElement.getAsJsonObject();
                                logger.info("Consumption config data: {}", params.toString());
                                device.add("params", params);
                                processState(device, false);
                            } catch (Exception e) {
                                logger.error("Failed to parse consumption config for device {}: {}", deviceid,
                                        e.getMessage());
                                logger.error("Config element type: {}, value: {}", configElement.getClass().getName(),
                                        configElement);
                            }
                        } else {
                            logger.warn(
                                    "Consumption response for device {} has null/missing 'config' field - cannot process",
                                    deviceid);
                            logger.warn("Available fields in response: {}", device.keySet());
                        }
                    } else {
                        logger.error("Failed to parse consumption response as JsonObject");
                    }
                    logger.info("==================================================");
                    return;
                }

                // All other message (may need this for new device payloads)
                logger.trace("Websocket processed {} type message", messageType);
            }
        } else {
            logger.error("Websocket message didnt have any content");
        }
    }

    @Override
    public void apiMessage(JsonObject thingResponse) {
        JsonElement dataElement = thingResponse.get("data");
        if (dataElement == null || dataElement.isJsonNull()) {
            logger.warn("API response missing 'data' field");
            return;
        }

        JsonObject data = dataElement.getAsJsonObject();
        JsonElement thingListElement = data.get("thingList");
        if (thingListElement == null || thingListElement.isJsonNull()) {
            logger.warn("API response missing 'thingList' field");
            return;
        }

        JsonArray thingList = thingListElement.getAsJsonArray();
        SonoffCacheProvider cacheProvider = new SonoffCacheProvider();
        for (int i = 0; i < thingList.size(); i++) {
            JsonElement thingElement = thingList.get(i);
            if (thingElement == null || thingElement.isJsonNull()) {
                logger.warn("Skipping null thing at index {}", i);
                continue;
            }

            JsonObject thing = thingElement.getAsJsonObject();
            JsonElement itemDataElement = thing.get("itemData");
            if (itemDataElement == null || itemDataElement.isJsonNull()) {
                logger.warn("Thing at index {} missing 'itemData' field", i);
                continue;
            }

            JsonObject device = itemDataElement.getAsJsonObject();

            JsonElement deviceIdElement = device.get("deviceid");
            if (deviceIdElement == null || deviceIdElement.isJsonNull()) {
                continue;
            }
            String deviceid = deviceIdElement.getAsString();
            long generation = lifecycle.get();
            deviceEvent(deviceid, () -> {
                if (!running || generation != lifecycle.get()) {
                    return;
                }
                SonoffDeviceState existingState = listener.getState(deviceid);
                if (existingState == null) {
                    if (!cacheProvider.checkFile(deviceid)) {
                        cacheProvider.newFile(deviceid, gson.toJson(device));
                        logger.info("Auto-created cache file for device {} from API response", deviceid);
                    }
                    try {
                        SonoffDeviceState newState = new SonoffDeviceState(device);
                        listener.addState(deviceid, newState);
                        logger.info("Added device {} (uiid: {}) to in-memory state map", deviceid, newState.getUiid());
                    } catch (Exception e) {
                        logger.warn("Failed to create device state for {}: {}", deviceid, e.getMessage());
                    }
                }
                processStateNow(device, false);
            });
        }
    }

    @Override
    public void lanResponse(String message) {
        LanResponse response = gson.fromJson(message, LanResponse.class);
        if (response != null) {
            if (response.getSequence() != null) {
                Long sequence = Long.parseLong(response.getSequence());
                JsonObject receipt = new JsonObject();
                if (response.getError() != null) {
                    receipt.addProperty("error", response.getError());
                }
                Pending current = pending.get(sequence);
                if (current != null) {
                    deviceEvent(current.message, () -> receipt(sequence, receipt, false));
                }
            }
        } else {
            logger.error("LAN response returned null for message: {}", message);
        }
    }

    @Override
    public void serviceAdded(@Nullable ServiceEvent event) {
        if (event != null) {
            logger.trace("Sonoff - LAN Service added:{}", event.getInfo());
        }
    }

    @Override
    public void serviceRemoved(@Nullable ServiceEvent event) {
        if (event != null) {
            logger.debug("Sonoff - LAN Service removed:{}", event.getInfo());
        }
    }

    @Override
    public void serviceResolved(@Nullable ServiceEvent event) {
        if (event != null) {
            ServiceInfo eventInfo = event.getInfo();
            String localAddress = eventInfo.getInet4Addresses()[0].getHostAddress();
            logger.trace("Lan event received from {} with payload {}", localAddress, eventInfo);
            JsonObject device = new JsonObject();
            Enumeration<String> info = eventInfo.getPropertyNames();
            while (info.hasMoreElements()) {
                final @Nullable String name = info.nextElement();
                String value = eventInfo.getPropertyString(name);
                device.addProperty(name.equals("id") ? "deviceid" : name, value);
            }
            device.addProperty("localAddress", localAddress.equals("null") ? "" : localAddress);
            processState(device, true);
        }
    }

    @Override
    public void setApiKey(String apiKey) {
        this.apiKey = apiKey;
    }

    @Override
    public void isConnected(Boolean lanConnected, Boolean cloudConnected) {
        this.lanConnected = lanConnected;
        this.cloudConnected = cloudConnected;
    }
}
