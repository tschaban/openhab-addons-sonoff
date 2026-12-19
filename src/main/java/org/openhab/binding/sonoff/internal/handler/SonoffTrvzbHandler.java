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
import static org.openhab.binding.sonoff.internal.SonoffBindingConstants.THING_TYPE_7050;
import static org.openhab.binding.sonoff.internal.handler.SonoffTrvzbState.SECONDS_PER_MINUTE;
import static org.openhab.binding.sonoff.internal.handler.SonoffTrvzbState.TIMER_DURATION_CHANNEL;
import static org.openhab.binding.sonoff.internal.handler.SonoffTrvzbState.TIMER_TARGET_CHANNEL;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.EnumMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.binding.sonoff.internal.SonoffThermostatModel;
import org.openhab.binding.sonoff.internal.SonoffTrvzbSetting;
import org.openhab.binding.sonoff.internal.communication.SonoffCommandMessage;
import org.openhab.binding.sonoff.internal.dto.commands.AbstractCommand;
import org.openhab.core.library.types.DecimalType;
import org.openhab.core.library.types.QuantityType;
import org.openhab.core.library.types.StringType;
import org.openhab.core.library.unit.Units;
import org.openhab.core.thing.ChannelUID;
import org.openhab.core.thing.Thing;
import org.openhab.core.types.Command;
import org.openhab.core.types.RefreshType;
import org.openhab.core.types.State;
import org.openhab.core.types.Type;
import org.openhab.core.types.UnDefType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

/**
 * Handles SONOFF Zigbee thermostats via their eWeLink gateway.
 *
 * @author tschaban/SmartnyDom - Initial contribution
 */
@NonNullByDefault
public class SonoffTrvzbHandler extends SonoffBaseZigbeeHandler {
    private static final String MANUAL_TARGET_CHANNEL = SonoffTrvzbSetting.MANUAL_TARGET.channel();
    private static final long MANUAL_TARGET_CONFIRMATION_SECONDS = 10;
    private static final long SETTING_CONFIRMATION_SECONDS = 15;
    private static final int BOOST_DURATION_SECONDS = 300;
    private static final Set<String> GEN1_OBSOLETE_CHANNELS = Set.of("boostSupported", "timerModeSupported",
            SonoffTrvzbSetting.SCREEN_ORIENTATION.channel());
    private static final Set<String> GEN2_OBSOLETE_CHANNELS = Set.of("activePlan");

    private final Logger logger = LoggerFactory.getLogger(SonoffTrvzbHandler.class);
    private final SonoffThermostatModel model;
    private final Set<String> obsoleteChannels;
    private final Supplier<ZoneId> zoneId;
    private final Clock clock;

    // The handler monitor guards pending writes, staging and suspension, and serializes updateState().
    private final Map<String, ManagedSetting> managedSettings;
    private final Map<SonoffCoreSettings.Group, CoreSettingWrite> coreSettingWrites = new EnumMap<>(
            SonoffCoreSettings.Group.class);
    private boolean settingsSuspended;
    private @Nullable Integer stagedTimerSeconds;
    private @Nullable Integer stagedTimerTarget;

    public SonoffTrvzbHandler(Thing thing, Supplier<ZoneId> zoneId) {
        this(thing, zoneId, Clock.systemUTC());
    }

    SonoffTrvzbHandler(Thing thing, Supplier<ZoneId> zoneId, Clock clock) {
        super(thing);
        var thingType = thing.getThingTypeUID();
        if (THING_TYPE_7050.equals(thingType)) {
            model = SonoffThermostatModel.THERMOSTAT_CORE;
        } else if (THING_TYPE_7049.equals(thingType)) {
            model = SonoffThermostatModel.TRV_ZBT;
        } else {
            model = SonoffThermostatModel.TRVZB;
        }
        obsoleteChannels = switch (model) {
            case TRVZB -> GEN1_OBSOLETE_CHANNELS;
            case TRV_ZBT -> GEN2_OBSOLETE_CHANNELS;
            case THERMOSTAT_CORE -> Set.of();
        };
        this.zoneId = zoneId;
        this.clock = clock;
        managedSettings = switch (model) {
            case TRVZB -> Map.of(MANUAL_TARGET_CHANNEL, new ManagedSetting());
            case TRV_ZBT ->
                Map.of(MANUAL_TARGET_CHANNEL, new ManagedSetting(), SonoffTrvzbSetting.FROST_TARGET.channel(),
                        new ManagedSetting(), SonoffTrvzbSetting.VALVE_OPENING.channel(), new ManagedSetting(),
                        SonoffTrvzbSetting.VALVE_CLOSING.channel(), new ManagedSetting(),
                        SonoffTrvzbSetting.CORRECTION.channel(), new ManagedSetting());
            case THERMOSTAT_CORE ->
                Map.of(MANUAL_TARGET_CHANNEL, new ManagedSetting(), SonoffTrvzbSetting.FROST_TARGET.channel(),
                        new ManagedSetting(), SonoffTrvzbSetting.CORRECTION.channel(), new ManagedSetting());
        };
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
    public void dispose() {
        synchronized (this) {
            settingsSuspended = true;
            stagedTimerSeconds = null;
            stagedTimerTarget = null;
        }
        super.dispose();
    }

    @Override
    public void handleCommand(ChannelUID channelUID, Command command) {
        String channel = channelUID.getId();
        if (obsoleteChannels.contains(channel)) {
            return;
        }
        if (isCoreTimerChannel(channel)) {
            handleTimerSetting(channelUID, command);
            return;
        }
        SonoffCoreSettings.Field coreField = SonoffCoreSettings.Field.forChannel(channel);
        if (coreField != null && model == SonoffThermostatModel.THERMOSTAT_CORE) {
            if (command == RefreshType.REFRESH) {
                refreshCoreSetting(coreField);
            } else {
                handleCoreSetting(coreField, command);
            }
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
            value = descriptor.fromCommand(command, model);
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
        if (params.has("boostDuration") || params.has("timerDuration")) {
            // A retry after a lost receipt can restart the thermostat's countdown.
            message.withoutReceiptRetry();
        } else if (descriptor != null && descriptor.verifiesWrite()) {
            message.withSettingVerification(descriptor, model);
        }

        ManagedSetting setting = managedSettings.get(channel);
        if (setting != null && descriptor != null && value != null) {
            queueManagedSetting(message, channel, setting, descriptor.toState(value));
        } else {
            queueMessage(message);
        }
    }

    private synchronized void handleCoreSetting(SonoffCoreSettings.Field field, Command command) {
        JsonPrimitive value = field.fromCommand(command);
        if (value == null || settingsSuspended) {
            return;
        }

        SonoffCoreSettings.Group group = field.group();
        CoreSettingWrite write = coreSettingWrites.computeIfAbsent(group, key -> new CoreSettingWrite());
        write.pending.put(field, value);
        if (write.inFlight == null) {
            sendCoreSetting(group, write);
        } else if (group != SonoffCoreSettings.Group.RADAR) {
            updateState(field.channel(), field.toState(value));
        }
    }

    private void sendCoreSetting(SonoffCoreSettings.Group group, CoreSettingWrite write) {
        SonoffDeviceState cached = cachedState();
        JsonObject params = cached != null && cached.getCloud() ? cached.prepareCoreSettingWrite(group, write.pending)
                : null;
        if (params == null) {
            coreSettingWrites.remove(group);
            restoreCoreSettings(group, write.pending.keySet());
            logger.debug("Cannot change Thermostat Core {} without a complete live report for the group",
                    group.parameter());
            return;
        }

        Map<SonoffCoreSettings.Field, JsonPrimitive> sent = new EnumMap<>(write.pending);
        write.inFlight = sent;
        write.pending.clear();
        if (group != SonoffCoreSettings.Group.RADAR) {
            sent.forEach((field, value) -> updateState(field.channel(), field.toState(value)));
        }
        queueMessage(new SonoffCommandMessage(group.parameter(), deviceid, false, new ThermostatCommand(params))
                .withCoreSettingVerification(params, reliable -> completeCoreSetting(group, sent, reliable)));
    }

    private synchronized void completeCoreSetting(SonoffCoreSettings.Group group,
            Map<SonoffCoreSettings.Field, JsonPrimitive> sent, boolean reliable) {
        CoreSettingWrite write = coreSettingWrites.get(group);
        if (settingsSuspended || write == null || write.inFlight != sent) {
            return;
        }
        if (!reliable || write.pending.isEmpty()) {
            coreSettingWrites.remove(group);
            restoreCoreSettings(group, sent.keySet());
            restoreCoreSettings(group, write.pending.keySet());
            return;
        }

        // Rebase pending commands on the genuine snapshot the transport has already applied.
        write.inFlight = null;
        restoreCoreSettings(group, sent.keySet());
        sendCoreSetting(group, write);
    }

    private synchronized void refreshCoreSetting(SonoffCoreSettings.Field field) {
        JsonPrimitive requested = pendingCoreSetting(field);
        if (requested != null) {
            updateState(field.channel(), field.toState(requested));
            return;
        }
        SonoffDeviceState cached = cachedState();
        if (cached != null) {
            publishCoreReport(field, cached.getTrvzbChannels().get(field.channel()));
        }
    }

    private @Nullable JsonPrimitive pendingCoreSetting(SonoffCoreSettings.Field field) {
        CoreSettingWrite write = coreSettingWrites.get(field.group());
        if (write == null || field.group() == SonoffCoreSettings.Group.RADAR) {
            return null;
        }
        JsonPrimitive latest = write.pending.get(field);
        Map<SonoffCoreSettings.Field, JsonPrimitive> sent = write.inFlight;
        return latest == null && sent != null ? sent.get(field) : latest;
    }

    private synchronized void publishCoreReport(SonoffCoreSettings.Field field, @Nullable State reported) {
        if (reported != null && pendingCoreSetting(field) == null) {
            updateState(field.channel(), reported);
        }
    }

    private void restoreCoreSettings(SonoffCoreSettings.Group group, Set<SonoffCoreSettings.Field> fields) {
        if (group == SonoffCoreSettings.Group.RADAR || fields.isEmpty()) {
            return;
        }
        SonoffDeviceState cached = cachedState();
        Map<String, State> channels = cached != null ? cached.getTrvzbChannels() : Map.of();
        fields.forEach(field -> publishCoreReport(field, channels.getOrDefault(field.channel(), UnDefType.UNDEF)));
    }

    private void addMode(JsonObject params, Command command) {
        if (!(command instanceof StringType name)) {
            return;
        }
        SonoffTrvzbMode mode = SonoffTrvzbMode.fromName(name.toString());
        if (mode == null || !mode.isSupportedBy(model)) {
            return;
        }

        SonoffDeviceState cached = null;
        String returnMode = null;
        if (mode.isTimed() && model != SonoffThermostatModel.TRVZB) {
            cached = cachedState();
            returnMode = cached != null ? cached.getTimedReturnMode() : null;
            if (returnMode == null) {
                logger.debug("Cannot start timed thermostat mode {} without a reported mode to return to", mode);
                return;
            }
        }

        int duration = BOOST_DURATION_SECONDS;
        Integer timerTarget = null;
        if (mode == SonoffTrvzbMode.TIMER) {
            Map<String, State> reported = cached != null ? cached.getTrvzbChannels() : Map.of();
            synchronized (this) {
                Integer timerSeconds = stagedTimerSeconds;
                if (timerSeconds == null) {
                    timerSeconds = timerSeconds(reported.get(TIMER_DURATION_CHANNEL));
                }
                timerTarget = stagedTimerTarget;
                if (timerTarget == null && reported.get(TIMER_TARGET_CHANNEL) instanceof QuantityType<?> target) {
                    JsonPrimitive value = SonoffTrvzbSetting.MANUAL_TARGET.fromCommand(target, model);
                    if (value != null) {
                        timerTarget = value.getAsInt();
                    }
                }
                if (timerSeconds == null || timerTarget == null) {
                    logger.debug("Cannot start Thermostat Core Timer without a duration and target temperature");
                    return;
                }
                duration = timerSeconds;
            }
        }

        params.addProperty("workMode", mode.wireCode());
        if (mode == SonoffTrvzbMode.BOOST) {
            params.addProperty("boostDuration", duration);
        } else if (mode == SonoffTrvzbMode.TIMER) {
            params.addProperty("timerDuration", duration);
            params.addProperty("timerTargetTemp", timerTarget);
        }
        if (returnMode != null) {
            // eWeLink encodes the deadline as epoch seconds adjusted by the current local UTC offset.
            Instant now = clock.instant();
            long localDeadline = now.getEpochSecond() + zoneId.get().getRules().getOffset(now).getTotalSeconds()
                    + duration;
            params.addProperty("lastWorkMode", returnMode);
            params.addProperty("workModeTime", Long.toString(localDeadline));
        }
    }

    private synchronized void handleTimerSetting(ChannelUID channelUID, Command command) {
        String channel = channelUID.getId();
        if (TIMER_DURATION_CHANNEL.equals(channel)) {
            if (command != RefreshType.REFRESH) {
                Integer seconds = timerSeconds(command);
                if (seconds == null) {
                    return;
                }
                stagedTimerSeconds = seconds;
            }
            Integer seconds = stagedTimerSeconds;
            updateState(channelUID, seconds != null ? new QuantityType<>(seconds / SECONDS_PER_MINUTE, Units.MINUTE)
                    : cachedTimerSetting(channel));
        } else {
            SonoffTrvzbSetting target = SonoffTrvzbSetting.MANUAL_TARGET;
            if (command != RefreshType.REFRESH) {
                JsonPrimitive value = target.fromCommand(command, model);
                if (value == null) {
                    return;
                }
                stagedTimerTarget = value.getAsInt();
            }
            Integer tenths = stagedTimerTarget;
            updateState(channelUID,
                    tenths != null ? target.toState(new JsonPrimitive(tenths)) : cachedTimerSetting(channel));
        }
    }

    private State cachedTimerSetting(String channel) {
        SonoffDeviceState cached = cachedState();
        State reported = cached != null ? cached.getTrvzbChannels().get(channel) : null;
        return reported != null ? reported : UnDefType.UNDEF;
    }

    private static @Nullable Integer timerSeconds(@Nullable Type command) {
        BigDecimal seconds;
        if (command instanceof QuantityType<?> quantity) {
            QuantityType<?> converted = quantity.toUnit(Units.SECOND);
            if (converted == null) {
                return null;
            }
            seconds = converted.toBigDecimal();
        } else if (command instanceof DecimalType minutes) {
            seconds = minutes.toBigDecimal().multiply(BigDecimal.valueOf(SECONDS_PER_MINUTE));
        } else {
            return null;
        }

        try {
            int value = seconds.intValueExact();
            return SonoffTrvzbState.isValidTimerDuration(value) ? value : null;
        } catch (ArithmeticException e) {
            return null;
        }
    }

    private synchronized void queueManagedSetting(SonoffCommandMessage message, String channel, ManagedSetting setting,
            State requested) {
        if (cloud && account != null && !settingsSuspended) {
            setting.cancelExpiry();
            try {
                Runnable expire = () -> expireManagedSetting(channel, setting, requested);
                long timeoutSeconds = MANUAL_TARGET_CHANNEL.equals(channel) ? MANUAL_TARGET_CONFIRMATION_SECONDS
                        : SETTING_CONFIRMATION_SECONDS;
                setting.expiry = scheduleSettingExpiry(expire, timeoutSeconds);
                setting.pending = requested;
                updateState(channel, requested);
            } catch (RejectedExecutionException e) {
                logger.debug("Unable to schedule confirmation for TRVZB channel {}", channel, e);
                updateState(channel, setting.confirmedOrUndef());
            }
        }
        queueMessage(message);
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
        if (!cloudOnline) {
            coreSettingWrites.clear();
        }
        managedSettings.forEach((channel, setting) -> reconcileManagedSetting(channel, setting, channels.get(channel)));
    }

    @Override
    public synchronized void updateVerifiedSetting(SonoffDeviceState newDevice, String parameter) {
        SonoffCoreSettings.Group group = SonoffCoreSettings.Group.forParameter(parameter);
        if (group != null) {
            if (model == SonoffThermostatModel.THERMOSTAT_CORE && !settingsSuspended) {
                Map<String, State> channels = newDevice.getTrvzbChannels();
                for (SonoffCoreSettings.Field field : SonoffCoreSettings.Field.values()) {
                    if (field.group() == group) {
                        publishCoreReport(field, channels.get(field.channel()));
                    }
                }
            }
            return;
        }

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

    private boolean isCoreTimerChannel(String channel) {
        return model == SonoffThermostatModel.THERMOSTAT_CORE
                && (TIMER_DURATION_CHANNEL.equals(channel) || TIMER_TARGET_CHANNEL.equals(channel));
    }

    private synchronized void updateReportedTimerSetting(String channel, State state) {
        Integer staged = TIMER_DURATION_CHANNEL.equals(channel) ? stagedTimerSeconds : stagedTimerTarget;
        if (staged == null) {
            updateState(channel, state);
        }
    }

    @Override
    public void updateDevice(SonoffDeviceState newDevice) {
        var channels = newDevice.getTrvzbChannels();
        updateManagedSettings(channels, newDevice.getCloud());
        channels.forEach((channel, state) -> {
            if (isCoreTimerChannel(channel)) {
                updateReportedTimerSetting(channel, state);
            } else if (!managedSettings.containsKey(channel)) {
                SonoffCoreSettings.Field coreField = model == SonoffThermostatModel.THERMOSTAT_CORE
                        ? SonoffCoreSettings.Field.forChannel(channel)
                        : null;
                if (coreField != null) {
                    publishCoreReport(coreField, state);
                } else {
                    updateState(channel, state);
                }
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
        if (model == SonoffThermostatModel.THERMOSTAT_CORE) {
            var coreWrites = Map.copyOf(coreSettingWrites);
            coreSettingWrites.clear();
            SonoffDeviceState cached = cachedState();
            if (cached != null) {
                cached.invalidateCoreSettingWrites();
            }
            coreWrites.forEach((group, write) -> {
                Map<SonoffCoreSettings.Field, JsonPrimitive> sent = write.inFlight;
                if (sent != null) {
                    restoreCoreSettings(group, sent.keySet());
                }
                restoreCoreSettings(group, write.pending.keySet());
            });
        }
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

    private static final class CoreSettingWrite {
        private final Map<SonoffCoreSettings.Field, JsonPrimitive> pending = new EnumMap<>(
                SonoffCoreSettings.Field.class);
        private @Nullable Map<SonoffCoreSettings.Field, JsonPrimitive> inFlight;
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
