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

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.regex.Pattern;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.binding.sonoff.internal.SonoffThermostatModel;
import org.openhab.binding.sonoff.internal.SonoffTrvzbSetting;
import org.openhab.core.library.types.DecimalType;
import org.openhab.core.library.types.OnOffType;
import org.openhab.core.library.types.QuantityType;
import org.openhab.core.library.types.StringType;
import org.openhab.core.library.unit.SIUnits;
import org.openhab.core.library.unit.Units;
import org.openhab.core.types.State;
import org.openhab.core.types.UnDefType;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

/**
 * Decodes the eWeLink parameters reported by SONOFF Zigbee thermostats, including partial reports.
 *
 * @author tschaban/SmartnyDom - Initial contribution
 */
@NonNullByDefault
final class SonoffTrvzbState {
    static final int SECONDS_PER_MINUTE = 60;
    static final String TIMER_DURATION_CHANNEL = "timerDuration";
    static final String TIMER_TARGET_CHANNEL = "timerTargetTemperature";

    private static final int MAX_TIMER_SECONDS = 24 * 60 * SECONDS_PER_MINUTE;
    private static final Pattern WINDOW_ALERT_CODE = Pattern.compile("[a-zA-Z0-9_-]{1,24}");
    private static final List<String> FAULT_KEYS = List.of("error1", "error2", "error3", "error4", "error5", "error6");
    private static final SonoffTrvzbSetting[] SETTINGS = SonoffTrvzbSetting.values();

    private final SonoffThermostatModel model;
    private final @Nullable SonoffCoreSettings coreSettings;
    private final Map<String, Boolean> reportedFaults = new HashMap<>();
    private volatile Map<String, State> channels = Map.of();
    private @Nullable SonoffTrvzbMode currentWorkMode;
    private @Nullable SonoffTrvzbMode lastWorkMode;

    SonoffTrvzbState(SonoffThermostatModel model) {
        this.model = model;
        coreSettings = model == SonoffThermostatModel.THERMOSTAT_CORE ? new SonoffCoreSettings() : null;
    }

    Map<String, State> getChannels() {
        return channels;
    }

    synchronized @Nullable String getTimedReturnMode() {
        SonoffTrvzbMode current = currentWorkMode;
        SonoffTrvzbMode returnMode = current != null && current.isTimed() ? lastWorkMode : current;
        return returnMode != null && !returnMode.isTimed() ? returnMode.wireCode() : null;
    }

    synchronized void invalidateCoreSettingWrites() {
        SonoffCoreSettings settings = coreSettings;
        if (settings != null) {
            settings.invalidateLiveGroups();
        }
    }

    synchronized @Nullable JsonObject prepareCoreSettingWrite(SonoffCoreSettings.Group group,
            Map<SonoffCoreSettings.Field, JsonPrimitive> changes) {
        SonoffCoreSettings settings = coreSettings;
        return settings != null ? settings.prepareWrite(group, changes) : null;
    }

    synchronized void update(JsonObject params, boolean live) {
        Map<String, State> next = new HashMap<>(channels);
        putTemperature(next, "temperature", integer(params, "temperature"));
        putTemperature(next, "targetTemperature", integer(params, "curTargetTemp"));
        for (SonoffTrvzbSetting setting : SETTINGS) {
            State value = setting.reportedState(params.get(setting.parameter()), model);
            if (value != null) {
                next.put(setting.channel(), value);
            }
        }

        Integer workMode = integer(params, "workMode");
        SonoffTrvzbMode mode = SonoffTrvzbMode.fromCode(workMode);
        if (mode != null && !mode.isSupportedBy(model)) {
            mode = null;
        }
        if (model != SonoffThermostatModel.TRVZB) {
            if (params.has("workMode")) {
                currentWorkMode = mode;
            }
            SonoffTrvzbMode current = currentWorkMode;
            if (model == SonoffThermostatModel.THERMOSTAT_CORE && (current == null || !current.isTimed())) {
                // A later partial Timer/Boost report must not reuse a completed session's return mode.
                lastWorkMode = null;
            } else if (params.has("lastWorkMode")) {
                lastWorkMode = SonoffTrvzbMode.fromCode(integer(params, "lastWorkMode"));
            }
        }
        if (workMode != null) {
            next.put("mode", mode != null ? new StringType(mode.name()) : UnDefType.UNDEF);
        }
        Integer workState = integer(params, "workState");
        if (workState != null && (workState == 0 || workState == 1)) {
            next.put("heating", workState == 1 ? OnOffType.ON : OnOffType.OFF);
        }

        putNumber(next, "rssi", integer(params, "subDevRssi"));
        if (model != SonoffThermostatModel.THERMOSTAT_CORE) {
            putPercentage(next, "battery", integer(params, "battery"));
        }

        switch (model) {
            case TRVZB -> updateGen1Diagnostics(next, params);
            case TRV_ZBT -> updateGen2Diagnostics(next, params);
            case THERMOSTAT_CORE -> updateCoreDiagnostics(next, params);
        }
        SonoffCoreSettings settings = coreSettings;
        if (settings != null) {
            settings.update(params, next, live);
        }
        channels = Map.copyOf(next);
    }

    private static void updateGen1Diagnostics(Map<String, State> next, JsonObject params) {
        Integer timerTarget = integer(params, "timerTargetTemp");
        if (timerTarget != null) {
            if (timerTarget == 0) {
                next.put("timerTargetTemperature", UnDefType.UNDEF);
            } else if (timerTarget >= 40 && timerTarget <= 350) {
                putTemperature(next, "timerTargetTemperature", timerTarget);
            }
        }
        putNumber(next, "fault", integer(params, "fault"));
    }

    private void updateGen2Diagnostics(Map<String, State> next, JsonObject params) {
        String lowBattery = string(params, "lowBatteryStatus");
        if ("on".equals(lowBattery)) {
            next.put("lowBattery", OnOffType.ON);
        } else if ("off".equals(lowBattery)) {
            next.put("lowBattery", OnOffType.OFF);
        }
        putWindowAlert(next, params);
        putNumber(next, "calibrationStatus", integer(params, "calibState"));

        StringJoiner activeFaults = new StringJoiner(", ");
        for (String key : FAULT_KEYS) {
            JsonElement flag = params.get(key);
            if (flag != null && flag.isJsonPrimitive() && flag.getAsJsonPrimitive().isBoolean()) {
                reportedFaults.put(key, flag.getAsBoolean());
            }
            if (Boolean.TRUE.equals(reportedFaults.get(key))) {
                activeFaults.add(key);
            }
        }
        if (activeFaults.length() > 0) {
            next.put("faultCodes", new StringType(activeFaults.toString()));
        } else if (reportedFaults.size() == FAULT_KEYS.size()) {
            next.put("faultCodes", new StringType("NONE"));
        } else if (next.containsKey("faultCodes")) {
            next.put("faultCodes", UnDefType.UNDEF);
        }
    }

    static boolean isValidTimerDuration(int seconds) {
        return seconds >= SECONDS_PER_MINUTE && seconds <= MAX_TIMER_SECONDS && seconds % SECONDS_PER_MINUTE == 0;
    }

    private static void updateCoreDiagnostics(Map<String, State> next, JsonObject params) {
        Integer timerSeconds = integer(params, "timerDuration");
        if (timerSeconds != null && isValidTimerDuration(timerSeconds)) {
            next.put(TIMER_DURATION_CHANNEL, new QuantityType<>(timerSeconds / SECONDS_PER_MINUTE, Units.MINUTE));
        }
        Integer timerTarget = integer(params, "timerTargetTemp");
        SonoffTrvzbSetting target = SonoffTrvzbSetting.MANUAL_TARGET;
        if (timerTarget != null) {
            JsonPrimitive normalized = target.normalize(new JsonPrimitive(timerTarget), false,
                    SonoffThermostatModel.THERMOSTAT_CORE);
            if (normalized != null) {
                next.put(TIMER_TARGET_CHANNEL, target.toState(normalized));
            }
        }

        putWindowAlert(next, params);
        putBoolean(next, "dryContactOutput", params.get("dryContactOutput"));
        putBoolean(next, "floorHeatingOutput", params.get("floorHeatingOutput"));
        putBoolean(next, "overheatProtectionEnabled", params.get("overheatEnable"));

        // Core reports the remote sensor in hundredths and its measured and setpoint temperatures in tenths.
        Integer remoteTemperature = integer(params, "remoteTemperature");
        if (remoteTemperature != null) {
            next.put("remoteTemperature",
                    new QuantityType<>(BigDecimal.valueOf(remoteTemperature, 2), SIUnits.CELSIUS));
        }
    }

    private static void putWindowAlert(Map<String, State> next, JsonObject params) {
        String alert = string(params, "windowSwitchAlert");
        if (alert != null && WINDOW_ALERT_CODE.matcher(alert).matches()) {
            next.put("windowAlert", new StringType(alert));
        }
    }

    private static void putBoolean(Map<String, State> next, String channel, @Nullable JsonElement value) {
        if (value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean()) {
            next.put(channel, value.getAsBoolean() ? OnOffType.ON : OnOffType.OFF);
        }
    }

    private static @Nullable String string(JsonObject params, String key) {
        JsonElement element = params.get(key);
        return element != null && element.isJsonPrimitive() && element.getAsJsonPrimitive().isString()
                ? element.getAsString()
                : null;
    }

    private static void putTemperature(Map<String, State> target, String channel, @Nullable Integer tenths) {
        if (tenths != null) {
            target.put(channel, new QuantityType<>(BigDecimal.valueOf(tenths, 1), SIUnits.CELSIUS));
        }
    }

    private static void putPercentage(Map<String, State> target, String channel, @Nullable Integer percent) {
        if (percent != null && percent >= 0 && percent <= 100) {
            target.put(channel, new QuantityType<>(percent, Units.PERCENT));
        }
    }

    private static void putNumber(Map<String, State> target, String channel, @Nullable Integer value) {
        if (value != null) {
            target.put(channel, new DecimalType(value));
        }
    }

    private static @Nullable Integer integer(JsonObject params, String key) {
        return SonoffDeviceState.integerValue(params.get(key));
    }
}
