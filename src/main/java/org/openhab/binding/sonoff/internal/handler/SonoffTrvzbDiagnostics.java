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

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.openhab.binding.sonoff.internal.SonoffThermostatModel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * Logs selected eWeLink report fields for SONOFF Zigbee thermostat diagnostics.
 *
 * @author tschaban/SmartnyDom - Initial contribution
 */
@NonNullByDefault
final class SonoffTrvzbDiagnostics {
    private static final Logger LOGGER = LoggerFactory.getLogger(SonoffTrvzbDiagnostics.class);
    private static final Pattern DIAGNOSTIC_FIELD_NAME = Pattern
            .compile("(?i)(?=[a-z][a-z0-9_]{0,40}$)(?!.*(?:secret|password|token|key|device|account))"
                    + ".*(?:boost|timer|time|temp|mode|duration|countdown|remain|percent|direction|heating|work|smart).*");
    private static final Pattern NUMERIC_VALUE = Pattern.compile("-?[0-9]{1,14}");
    private static final Set<String> VALUE_FIELDS = Set.of("workMode", "workState", "workModeTime", "lastWorkMode",
            "curTargetTemp", "manTargetTemp", "autoTargetTemp", "ecoTargetTemp", "trigTime", "timerTargetTemp",
            "timerMode", "timerDuration", "timerTime", "timerEndTime", "temporaryMode", "temporaryModeDuration",
            "boost", "boostMode", "boostDuration", "boostTime", "boostEndTime", "isSupportBoost", "isSupportTimerMode",
            "openPercent", "closePercent", "childLock", "smartTemControl", "direction", "windowSwitch",
            "tempCorrection");
    private static final List<String> CORE_CONTROL_FIELDS = List.of("temControl", "temControlMinValue",
            "temControlMaxValue");
    private static final List<String> CORE_RADAR_FIELDS = List.of("enabled", "sensitivity", "disturbEnable",
            "startTime", "endTime");
    private static final List<String> CORE_SCREEN_FIELDS = List.of("standByBr", "runBr", "disturbEnable", "disturbBr",
            "startTime", "endTime");
    private static final Set<String> RADAR_SENSITIVITIES = Set.of("low", "mid", "middle", "medium", "high");
    private static final Pattern CORE_NUMBER = Pattern.compile("[+-]?[0-9]{1,5}(?:\\.[0-9]{1,4})?");
    private static final Pattern CORE_TIME = Pattern.compile("(?:[01]?[0-9]|2[0-3]):[0-5][0-9](?::[0-5][0-9])?");

    private SonoffTrvzbDiagnostics() {
    }

    static void report(int uiid, JsonObject params) {
        if (!LOGGER.isDebugEnabled() || params.isEmpty()) {
            return;
        }

        // Include candidate thermostat field names, but restrict their values to the known fields.
        var fields = params.keySet().stream()
                .filter(key -> VALUE_FIELDS.contains(key) || DIAGNOSTIC_FIELD_NAME.matcher(key).matches()).sorted()
                .limit(64).toList();
        JsonObject values = new JsonObject();
        for (String key : fields) {
            var value = params.get(key);
            if (VALUE_FIELDS.contains(key) && value.isJsonPrimitive()) {
                var primitive = value.getAsJsonPrimitive();
                if (primitive.isBoolean() || NUMERIC_VALUE.matcher(primitive.getAsString()).matches()) {
                    values.add(key, primitive);
                }
            }
        }
        if (!fields.isEmpty()) {
            LOGGER.debug("TRVZB report fields={} values={} uiid={}", fields, values, uiid);
        }

        if (uiid == SonoffThermostatModel.THERMOSTAT_CORE.uiid()) {
            JsonObject coreSettings = copyCoreScalars(params, CORE_CONTROL_FIELDS);
            addCoreSettingsGroup(coreSettings, params, "radarSetting", CORE_RADAR_FIELDS);
            addCoreSettingsGroup(coreSettings, params, "screenSetting", CORE_SCREEN_FIELDS);
            if (!coreSettings.isEmpty()) {
                LOGGER.debug("Thermostat Core settings report uiid={} values={}", uiid, coreSettings);
            }
        }
    }

    private static void addCoreSettingsGroup(JsonObject target, JsonObject params, String key, List<String> fields) {
        JsonElement value = params.get(key);
        if (value == null) {
            return;
        }
        if (value.isJsonNull()) {
            target.add(key, value);
        } else if (value.isJsonObject()) {
            JsonObject group = copyCoreScalars(value.getAsJsonObject(), fields);
            if (!group.isEmpty()) {
                target.add(key, group);
            }
        }
    }

    private static JsonObject copyCoreScalars(JsonObject source, List<String> fields) {
        JsonObject filtered = new JsonObject();
        for (String key : fields) {
            JsonElement value = source.get(key);
            if (value != null && isCoreScalar(key, value)) {
                filtered.add(key, value);
            }
        }
        return filtered;
    }

    private static boolean isCoreScalar(String key, JsonElement value) {
        if (value.isJsonNull()) {
            return true;
        }
        if (!value.isJsonPrimitive()) {
            return false;
        }
        var scalar = value.getAsJsonPrimitive();
        if (scalar.isBoolean() || CORE_NUMBER.matcher(scalar.getAsString()).matches()) {
            return true;
        }
        if (!scalar.isString()) {
            return false;
        }

        String token = scalar.getAsString();
        return switch (key) {
            case "sensitivity" -> RADAR_SENSITIVITIES.contains(token.toLowerCase(Locale.ROOT));
            case "startTime", "endTime" -> CORE_TIME.matcher(token).matches();
            case "enabled", "disturbEnable", "temControl" ->
                "on".equalsIgnoreCase(token) || "off".equalsIgnoreCase(token);
            default -> false;
        };
    }
}
