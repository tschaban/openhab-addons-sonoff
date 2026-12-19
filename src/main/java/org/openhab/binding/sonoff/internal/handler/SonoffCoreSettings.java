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
import java.util.EnumMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.core.library.types.DecimalType;
import org.openhab.core.library.types.OnOffType;
import org.openhab.core.library.types.QuantityType;
import org.openhab.core.library.types.StringType;
import org.openhab.core.library.unit.SIUnits;
import org.openhab.core.types.Command;
import org.openhab.core.types.State;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

/**
 * Merges eWeLink Thermostat Core settings while preserving unexposed settings in each update group.
 *
 * @author tschaban/SmartnyDom - Initial contribution
 */
@NonNullByDefault
public final class SonoffCoreSettings {
    private static final String LOW_THRESHOLD = "temControlMinValue";
    private static final String HIGH_THRESHOLD = "temControlMaxValue";
    private static final Set<String> SENSITIVITIES = Set.of("low", "mid", "high");
    private static final Pattern TIME = Pattern
            .compile("(?:[01]?[0-9]|2[0-3]):[0-5][0-9](?::[0-5][0-9])?|24:00(?::00)?");

    private final Map<Group, JsonObject> liveGroups = new EnumMap<>(Group.class);

    /**
     * Checks the raw fields in one genuine device report, without filling any missing field from the cache.
     */
    public static boolean isUsableSnapshot(String groupKey, JsonObject params) {
        Group group = Group.forParameter(groupKey);
        if (group == null) {
            return false;
        }
        JsonObject reported = group.reported(params);
        return reported != null && group.isComplete(reported);
    }

    void update(JsonObject params, Map<String, State> channels, boolean live) {
        for (Group group : Group.values()) {
            JsonObject reported = group.reported(params);
            if (reported == null) {
                continue;
            }

            // Disk data is useful for display only. Do not copy its siblings into a cloud command.
            if (live) {
                JsonObject values = liveGroups.computeIfAbsent(group, key -> new JsonObject());
                reported.entrySet().forEach(entry -> {
                    String key = entry.getKey();
                    JsonElement value = entry.getValue();
                    if (!group.required.contains(key) || valid(key, value)) {
                        values.add(key, value.deepCopy());
                    }
                });
            }

            for (Field field : Field.values()) {
                if (field.group == group) {
                    JsonElement value = reported.get(field.parameter);
                    if (value != null && valid(field.parameter, value)) {
                        channels.put(field.channel, field.toState(value));
                    }
                }
            }
        }
    }

    void invalidateLiveGroups() {
        liveGroups.clear();
    }

    @Nullable
    JsonObject prepareWrite(Group group, Map<Field, JsonPrimitive> changes) {
        JsonObject snapshot = liveGroups.get(group);
        if (snapshot == null || !group.isComplete(snapshot)) {
            return null;
        }
        JsonObject patched = snapshot.deepCopy();
        changes.forEach((field, value) -> patched.add(field.parameter, value));
        if (group == Group.HYSTERESIS) {
            return patched;
        }
        JsonObject params = new JsonObject();
        params.add(group.parameter, patched);
        return params;
    }

    private static boolean valid(String parameter, @Nullable JsonElement value) {
        if (value == null || !value.isJsonPrimitive()) {
            return false;
        }
        JsonPrimitive scalar = value.getAsJsonPrimitive();
        return switch (parameter) {
            case "enabled", "disturbEnable" -> scalar.isBoolean();
            case "sensitivity" -> scalar.isString() && SENSITIVITIES.contains(scalar.getAsString());
            case "standByBr", "runBr", "disturbBr" -> numericInRange(scalar, 0, 8);
            case LOW_THRESHOLD -> numericInRange(scalar, -26, -2);
            case HIGH_THRESHOLD -> numericInRange(scalar, 0, 26);
            case "startTime", "endTime" -> validTime(scalar);
            default -> false;
        };
    }

    private static boolean validTime(JsonPrimitive value) {
        String text = value.getAsString();
        if (value.isString() && TIME.matcher(text).matches()) {
            return true;
        }
        return !value.isBoolean() && text.matches("[0-9]{1,5}") && Integer.parseInt(text) <= 86400;
    }

    private static boolean numericInRange(JsonPrimitive value, int min, int max) {
        Integer number = value.isNumber() ? SonoffDeviceState.integerValue(value) : null;
        return number != null && number >= min && number <= max;
    }

    enum Group {
        RADAR("radarSetting", Set.of("enabled", "sensitivity", "disturbEnable", "startTime", "endTime")),
        SCREEN("screenSetting", Set.of("standByBr", "runBr", "disturbEnable", "disturbBr", "startTime", "endTime")),
        HYSTERESIS("temControlThresholds", Set.of(LOW_THRESHOLD, HIGH_THRESHOLD));

        private final String parameter;
        private final Set<String> required;

        Group(String parameter, Set<String> required) {
            this.parameter = parameter;
            this.required = required;
        }

        String parameter() {
            return parameter;
        }

        static @Nullable Group forParameter(String parameter) {
            for (Group group : values()) {
                if (group.parameter.equals(parameter)) {
                    return group;
                }
            }
            return null;
        }

        private @Nullable JsonObject reported(JsonObject params) {
            if (this != HYSTERESIS) {
                JsonElement value = params.get(parameter);
                return value != null && value.isJsonObject() ? value.getAsJsonObject() : null;
            }
            JsonObject thresholds = new JsonObject();
            for (String key : required) {
                JsonElement value = params.get(key);
                if (value != null) {
                    thresholds.add(key, value);
                }
            }
            return thresholds.isEmpty() ? null : thresholds;
        }

        private boolean isComplete(JsonObject snapshot) {
            return required.stream().allMatch(key -> valid(key, snapshot.get(key)));
        }
    }

    enum Field {
        RADAR_ENABLED(Group.RADAR, "radarEnabled", "enabled", Kind.BOOLEAN),
        RADAR_SENSITIVITY(Group.RADAR, "radarSensitivity", "sensitivity", Kind.SENSITIVITY),
        HYSTERESIS_LOW(Group.HYSTERESIS, "hysteresisLow", LOW_THRESHOLD, Kind.OFFSET),
        HYSTERESIS_HIGH(Group.HYSTERESIS, "hysteresisHigh", HIGH_THRESHOLD, Kind.OFFSET),
        SCREEN_STANDBY(Group.SCREEN, "screenStandbyBrightness", "standByBr", Kind.BRIGHTNESS),
        SCREEN_ACTIVE(Group.SCREEN, "screenActiveBrightness", "runBr", Kind.BRIGHTNESS),
        SCREEN_NIGHT(Group.SCREEN, "screenNightBrightness", "disturbBr", Kind.BRIGHTNESS);

        private final Group group;
        private final String channel;
        private final String parameter;
        private final Kind kind;

        Field(Group group, String channel, String parameter, Kind kind) {
            this.group = group;
            this.channel = channel;
            this.parameter = parameter;
            this.kind = kind;
        }

        Group group() {
            return group;
        }

        String channel() {
            return channel;
        }

        static @Nullable Field forChannel(String channel) {
            for (Field field : values()) {
                if (field.channel.equals(channel)) {
                    return field;
                }
            }
            return null;
        }

        @Nullable
        JsonPrimitive fromCommand(Command command) {
            JsonPrimitive value = switch (kind) {
                case BOOLEAN -> command instanceof OnOffType onOff ? new JsonPrimitive(onOff == OnOffType.ON) : null;
                case SENSITIVITY -> command instanceof StringType string ? new JsonPrimitive(string.toString()) : null;
                case BRIGHTNESS ->
                    command instanceof DecimalType brightness ? integer(brightness.toBigDecimal()) : null;
                case OFFSET -> hysteresis(command);
            };
            return value != null && valid(parameter, value) ? value : null;
        }

        State toState(JsonElement value) {
            return switch (kind) {
                case BOOLEAN -> value.getAsBoolean() ? OnOffType.ON : OnOffType.OFF;
                case SENSITIVITY -> new StringType(value.getAsString());
                case BRIGHTNESS -> new DecimalType(value.getAsInt());
                case OFFSET -> new DecimalType(BigDecimal.valueOf(value.getAsInt(), 1));
            };
        }

        private static @Nullable JsonPrimitive hysteresis(Command command) {
            double celsius;
            if (command instanceof QuantityType<?> offset) {
                QuantityType<?> converted = offset.toUnitRelative(SIUnits.CELSIUS.toString());
                if (converted == null) {
                    return null;
                }
                celsius = converted.doubleValue();
            } else if (command instanceof DecimalType decimal) {
                celsius = decimal.doubleValue();
            } else {
                return null;
            }
            double tenths = celsius * 10;
            long whole = Math.round(tenths);
            if (!Double.isFinite(tenths) || Math.abs(tenths - whole) > 1e-8 || whole < -26 || whole > 26) {
                return null;
            }
            return new JsonPrimitive((int) whole);
        }

        private static @Nullable JsonPrimitive integer(BigDecimal decimal) {
            try {
                return new JsonPrimitive(decimal.intValueExact());
            } catch (ArithmeticException e) {
                return null;
            }
        }
    }

    private enum Kind {
        BOOLEAN,
        SENSITIVITY,
        OFFSET,
        BRIGHTNESS
    }
}
