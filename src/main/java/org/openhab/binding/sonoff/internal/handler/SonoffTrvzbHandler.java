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

import static org.openhab.binding.sonoff.internal.SonoffBindingConstants.THING_TYPE_7049;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.binding.sonoff.internal.SonoffTrvzbSetting;
import org.openhab.binding.sonoff.internal.communication.SonoffCommandMessage;
import org.openhab.binding.sonoff.internal.dto.commands.AbstractCommand;
import org.openhab.core.library.types.StringType;
import org.openhab.core.thing.ChannelUID;
import org.openhab.core.thing.Thing;
import org.openhab.core.types.Command;
import org.openhab.core.types.RefreshType;
import org.openhab.core.types.State;
import org.openhab.core.types.UnDefType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

/**
 * Handles the SONOFF TRVZB and TRV-ZBT Zigbee radiator valves via their eWeLink gateway.
 *
 * @author Adrian Czabanowski - Initial contribution
 */
@NonNullByDefault
public class SonoffTrvzbHandler extends SonoffBaseZigbeeHandler {
    private static final String MANUAL_TARGET_CHANNEL = SonoffTrvzbSetting.MANUAL_TARGET.channel();
    private static final long MANUAL_TARGET_CONFIRMATION_SECONDS = 10;
    private static final long GEN2_SETTING_CONFIRMATION_SECONDS = 15;
    private static final int BOOST_DURATION_SECONDS = 300;
    private static final Set<String> GEN1_OBSOLETE_CHANNELS = Set.of("boostSupported", "timerModeSupported",
            SonoffTrvzbSetting.SCREEN_ORIENTATION.channel());
    private static final Set<String> GEN2_OBSOLETE_CHANNELS = Set.of("activePlan");

    private final Logger logger = LoggerFactory.getLogger(SonoffTrvzbHandler.class);
    private final boolean secondGeneration;
    private final Set<String> obsoleteChannels;
    private final Supplier<ZoneId> zoneId;
    private final Clock clock;

    // Guard the setting values and suspension with the handler monitor, which also serializes updateState().
    private final Map<String, ManagedSetting> managedSettings;
    private boolean settingsSuspended;

    public SonoffTrvzbHandler(Thing thing) {
        this(thing, ZoneId::systemDefault);
    }

    public SonoffTrvzbHandler(Thing thing, Supplier<ZoneId> zoneId) {
        this(thing, zoneId, Clock.systemUTC());
    }

    SonoffTrvzbHandler(Thing thing, Supplier<ZoneId> zoneId, Clock clock) {
        super(thing);
        secondGeneration = THING_TYPE_7049.equals(thing.getThingTypeUID());
        obsoleteChannels = secondGeneration ? GEN2_OBSOLETE_CHANNELS : GEN1_OBSOLETE_CHANNELS;
        this.zoneId = zoneId;
        this.clock = clock;
        managedSettings = secondGeneration
                ? Map.of(MANUAL_TARGET_CHANNEL, new ManagedSetting(), SonoffTrvzbSetting.FROST_TARGET.channel(),
                        new ManagedSetting(), SonoffTrvzbSetting.VALVE_OPENING.channel(), new ManagedSetting(),
                        SonoffTrvzbSetting.VALVE_CLOSING.channel(), new ManagedSetting(),
                        SonoffTrvzbSetting.CORRECTION.channel(), new ManagedSetting())
                : Map.of(MANUAL_TARGET_CHANNEL, new ManagedSetting());
    }

    @Override
    public void initialize() {
        var channelsToRemove = getThing().getChannels().stream()
                .filter(channel -> obsoleteChannels.contains(channel.getUID().getId())).toList();
        if (!channelsToRemove.isEmpty()) {
            updateThing(editThing().withoutChannels(channelsToRemove).build());
        }
        super.initialize();
    }

    @Override
    public void handleCommand(ChannelUID channelUID, Command command) {
        String channel = channelUID.getId();
        if (obsoleteChannels.contains(channel)) {
            return;
        }
        if (command == RefreshType.REFRESH) {
            ManagedSetting setting = managedSettings.get(channel);
            if (setting != null) {
                refreshManagedSetting(channel, setting);
                return;
            }
            SonoffDeviceState cached = cachedState();
            if (cached != null) {
                State state = "cloudOnline".equals(channel) ? connectionState(cached)
                        : cached.getTrvzbChannels().get(channel);
                if (state != null) {
                    updateState(channelUID, state);
                }
            }
            return;
        }

        JsonObject params = new JsonObject();
        SonoffTrvzbSetting descriptor = SonoffTrvzbSetting.forChannel(channel);
        JsonPrimitive value = null;
        if (descriptor != null) {
            value = descriptor.fromCommand(command, secondGeneration);
            if (value != null) {
                params.add(descriptor.parameter(), value);
            }
        } else if ("mode".equals(channel)) {
            addMode(params, command);
        } else {
            return;
        }
        if (params.isEmpty()) {
            logger.debug("Ignoring invalid command for TRVZB channel {}", channel);
            return;
        }

        String parameter = descriptor != null ? descriptor.parameter() : "workMode";
        SonoffCommandMessage message = new SonoffCommandMessage(parameter, deviceid, false,
                new ThermostatCommand(params));
        if (params.has("boostDuration")) {
            // A retry after a lost receipt can restart the valve's countdown.
            message.withoutReceiptRetry();
        } else if (descriptor != null && descriptor.verifiesWrite()) {
            message.withSettingVerification(descriptor, secondGeneration);
        }

        ManagedSetting setting = managedSettings.get(channel);
        if (setting != null && descriptor != null && value != null) {
            queueManagedSetting(message, channel, setting, descriptor.toState(value));
        } else {
            queueMessage(message);
        }
    }

    private void addMode(JsonObject params, Command command) {
        if (!(command instanceof StringType name)) {
            return;
        }
        SonoffTrvzbMode mode = SonoffTrvzbMode.fromName(name.toString());
        if (mode == null) {
            return;
        }

        boolean boost = mode == SonoffTrvzbMode.BOOST;
        String returnMode = null;
        if (boost && secondGeneration) {
            SonoffDeviceState cached = cachedState();
            returnMode = cached != null ? cached.getGen2BoostReturnMode() : null;
            if (returnMode == null) {
                logger.debug("Cannot start TRV-ZBT Boost without a reported mode to return to");
                return;
            }
        }

        params.addProperty("workMode", mode.wireCode());
        if (boost) {
            params.addProperty("boostDuration", BOOST_DURATION_SECONDS);
        }
        if (returnMode != null) {
            // eWeLink encodes the Gen2 deadline as epoch seconds adjusted by the current local UTC offset.
            Instant now = clock.instant();
            long localDeadline = now.getEpochSecond() + zoneId.get().getRules().getOffset(now).getTotalSeconds()
                    + BOOST_DURATION_SECONDS;
            params.addProperty("lastWorkMode", returnMode);
            params.addProperty("workModeTime", Long.toString(localDeadline));
        }
    }

    private synchronized void queueManagedSetting(SonoffCommandMessage message, String channel, ManagedSetting setting,
            State requested) {
        if (cloud && account != null && !settingsSuspended) {
            setting.cancelExpiry();
            try {
                Runnable expire = () -> expireManagedSetting(channel, setting, requested);
                setting.expiry = MANUAL_TARGET_CHANNEL.equals(channel) ? scheduleManualTargetExpiry(expire)
                        : scheduleSettingExpiry(expire, GEN2_SETTING_CONFIRMATION_SECONDS);
                setting.pending = requested;
                updateState(channel, requested);
            } catch (RejectedExecutionException e) {
                logger.debug("Unable to schedule confirmation for TRVZB channel {}", channel, e);
                updateState(channel, setting.confirmedOrUndef());
            }
        }
        queueMessage(message);
    }

    ScheduledFuture<?> scheduleManualTargetExpiry(Runnable task) {
        return scheduleSettingExpiry(task, MANUAL_TARGET_CONFIRMATION_SECONDS);
    }

    ScheduledFuture<?> scheduleSettingExpiry(Runnable task, long timeoutSeconds) {
        return scheduler.schedule(task, timeoutSeconds, TimeUnit.SECONDS);
    }

    private synchronized void expireManagedSetting(String channel, ManagedSetting setting, State requested) {
        if (setting.pending == requested) {
            setting.pending = null;
            setting.expiry = null;
            updateState(channel, setting.confirmedOrUndef());
        }
    }

    private synchronized void refreshManagedSetting(String channel, ManagedSetting setting) {
        if (account == null) {
            return;
        }
        State pending = setting.pending;
        if (pending != null) {
            updateState(channel, pending);
            return;
        }

        SonoffDeviceState cached = cachedState();
        State reported = cached != null ? cached.getTrvzbChannels().get(channel) : null;
        updateState(channel, reported != null ? reported : setting.confirmedOrUndef());
    }

    private void reconcileManagedSetting(String channel, ManagedSetting setting, @Nullable State reported) {
        if (settingsSuspended) {
            return;
        }

        // A partial frame preserves the cached instance, even when it happens to match a new request.
        boolean freshReport = reported != null && reported != setting.confirmed;
        if (freshReport) {
            setting.confirmed = reported;
        }

        State pending = setting.pending;
        if (pending != null) {
            if (!cloud || (freshReport && pending.equals(reported))) {
                setting.cancelExpiry();
                updateState(channel, setting.confirmedOrUndef());
            }
        } else if (freshReport) {
            updateState(channel, setting.confirmedOrUndef());
        }
    }

    private synchronized void updateManagedSettings(Map<String, State> channels, boolean cloudOnline) {
        cloud = cloudOnline;
        managedSettings.forEach((channel, setting) -> reconcileManagedSetting(channel, setting, channels.get(channel)));
    }

    @Override
    public synchronized void updateVerifiedSetting(SonoffDeviceState newDevice, String parameter) {
        SonoffTrvzbSetting descriptor = SonoffTrvzbSetting.forParameter(parameter);
        if (descriptor != null && descriptor.verifiesWrite() && !obsoleteChannels.contains(descriptor.channel())) {
            String channel = descriptor.channel();
            State reported = newDevice.getTrvzbChannels().get(channel);
            ManagedSetting setting = managedSettings.get(channel);
            if (setting != null) {
                reconcileManagedSetting(channel, setting, reported);
            } else if (reported != null) {
                updateState(channel, reported);
            }
        }
    }

    @Override
    public void updateDevice(SonoffDeviceState newDevice) {
        var channels = newDevice.getTrvzbChannels();
        updateManagedSettings(channels, newDevice.getCloud());
        channels.forEach((channel, state) -> {
            if (!managedSettings.containsKey(channel)) {
                updateState(channel, state);
            }
        });
        updateState("cloudOnline", connectionState(newDevice));
        updateStatus();
    }

    @Override
    public void startTasks() {
        SonoffDeviceState state = cachedState();
        if (state != null) {
            synchronized (this) {
                settingsSuspended = false;
            }
            updateDevice(state);
        }
    }

    @Override
    public synchronized void cancelTasks() {
        settingsSuspended = true;
        managedSettings.forEach((channel, setting) -> {
            if (setting.pending != null) {
                setting.cancelExpiry();
                updateState(channel, setting.confirmedOrUndef());
            }
        });
    }

    private @Nullable SonoffDeviceState cachedState() {
        SonoffAccountHandler current = account;
        return current != null && !"local".equals(current.getMode()) ? current.getState(deviceid) : null;
    }

    private static StringType connectionState(SonoffDeviceState state) {
        return new StringType(state.getCloud() ? "Connected" : "Disconnected");
    }

    private static final class ManagedSetting {
        private @Nullable State confirmed;
        private @Nullable State pending;
        private @Nullable ScheduledFuture<?> expiry;

        void cancelExpiry() {
            pending = null;
            ScheduledFuture<?> task = expiry;
            expiry = null;
            if (task != null) {
                task.cancel(false);
            }
        }

        State confirmedOrUndef() {
            State state = confirmed;
            return state != null ? state : UnDefType.UNDEF;
        }
    }

    private static final class ThermostatCommand extends AbstractCommand<JsonObject> {
        private final JsonObject params;

        ThermostatCommand(JsonObject params) {
            this.params = params;
        }

        @Override
        public JsonObject getCommand() {
            return this.params;
        }
    }
}
