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

/**
 * Decodes the eWeLink parameters reported by the TRVZB and TRV-ZBT. Cloud messages may report only changed fields.
 *
 * @author Adrian Czabanowski - Initial contribution
 */
@NonNullByDefault
final class SonoffTrvzbState {
    private static final Pattern WINDOW_ALERT_CODE = Pattern.compile("[a-zA-Z0-9_-]{1,24}");
    private static final List<String> FAULT_KEYS = List.of("error1", "error2", "error3", "error4", "error5", "error6");
    private static final SonoffTrvzbSetting[] SETTINGS = SonoffTrvzbSetting.values();

    private final boolean secondGeneration;
    private final Map<String, Boolean> reportedFaults = new HashMap<>();
    private volatile Map<String, State> channels = Map.of();
    private @Nullable SonoffTrvzbMode gen2WorkMode;
    private @Nullable SonoffTrvzbMode gen2LastWorkMode;

    SonoffTrvzbState(boolean secondGeneration) {
        this.secondGeneration = secondGeneration;
    }

    Map<String, State> getChannels() {
        return channels;
    }

    synchronized @Nullable String getGen2BoostReturnMode() {
        SonoffTrvzbMode current = gen2WorkMode;
        SonoffTrvzbMode returnMode = current == SonoffTrvzbMode.BOOST ? gen2LastWorkMode : current;
        return returnMode != null && returnMode != SonoffTrvzbMode.BOOST ? returnMode.wireCode() : null;
    }

    synchronized void update(JsonObject params) {
        Map<String, State> next = new HashMap<>(channels);
        putTemperature(next, "temperature", integer(params, "temperature"));
        putTemperature(next, "targetTemperature", integer(params, "curTargetTemp"));
        for (SonoffTrvzbSetting setting : SETTINGS) {
            if (!secondGeneration && setting == SonoffTrvzbSetting.SCREEN_ORIENTATION) {
                continue;
            }
            State value = setting.reportedState(params.get(setting.parameter()), secondGeneration);
            if (value != null) {
                next.put(setting.channel(), value);
            }
        }

        Integer workMode = integer(params, "workMode");
        SonoffTrvzbMode mode = SonoffTrvzbMode.fromCode(workMode);
        if (secondGeneration) {
            if (params.has("workMode")) {
                gen2WorkMode = mode;
            }
            if (params.has("lastWorkMode")) {
                gen2LastWorkMode = SonoffTrvzbMode.fromCode(integer(params, "lastWorkMode"));
            }
        }
        if (workMode != null) {
            next.put("mode", mode != null ? new StringType(mode.name()) : UnDefType.UNDEF);
        }
        Integer workState = integer(params, "workState");
        if (workState != null && (workState == 0 || workState == 1)) {
            next.put("heating", workState == 1 ? OnOffType.ON : OnOffType.OFF);
        }

        putPercentage(next, "battery", integer(params, "battery"));
        putNumber(next, "rssi", integer(params, "subDevRssi"));

        if (secondGeneration) {
            updateGen2Diagnostics(next, params);
        } else {
            updateGen1Diagnostics(next, params);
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
        String windowAlert = string(params, "windowSwitchAlert");
        if (windowAlert != null && WINDOW_ALERT_CODE.matcher(windowAlert).matches()) {
            next.put("windowAlert", new StringType(windowAlert));
        }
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
