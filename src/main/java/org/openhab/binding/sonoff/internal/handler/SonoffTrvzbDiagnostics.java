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

import java.util.Set;
import java.util.regex.Pattern;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.JsonObject;

/**
 * Logs selected eWeLink TRVZB report fields for thermostat diagnostics.
 *
 * @author Adrian Czabanowski - Initial contribution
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
    }
}
