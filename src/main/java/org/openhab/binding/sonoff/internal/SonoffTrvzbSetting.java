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
package org.openhab.binding.sonoff.internal;

import java.math.BigDecimal;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.core.library.types.DecimalType;
import org.openhab.core.library.types.OnOffType;
import org.openhab.core.library.types.QuantityType;
import org.openhab.core.library.unit.SIUnits;
import org.openhab.core.library.unit.Units;
import org.openhab.core.types.Command;
import org.openhab.core.types.State;

import com.google.gson.JsonElement;
import com.google.gson.JsonPrimitive;

/**
 * Channel and eWeLink representation for a shared Zigbee thermostat setting.
 *
 * @author tschaban/SmartnyDom - Initial contribution
 */
@NonNullByDefault
public enum SonoffTrvzbSetting {
    CHILD_LOCK("childLock", "childLock"),
    WINDOW_DETECTION("windowDetection", "windowSwitch"),
    ADAPTIVE_MODE("adaptiveMode", "smartTemControl"),
    MANUAL_TARGET("manualTargetTemperature", "manTargetTemp", Kind.TEMPERATURE, new Range(40, 350, 5),
            new Range(50, 300, 5)),
    FROST_TARGET("frostProtectionTemperature", "ecoTargetTemp", Kind.TEMPERATURE, new Range(40, 350, 5),
            new Range(50, 150, 5)),
    CORRECTION("temperatureCorrection", "tempCorrection", Kind.OFFSET, new Range(-70, 70, 1), new Range(-100, 100, 2)),
    VALVE_OPENING("valveOpeningSetting", "openPercent", Kind.PERCENTAGE, new Range(0, 100, 1)),
    VALVE_CLOSING("valveClosingSetting", "closePercent", Kind.PERCENTAGE, new Range(0, 100, 1)),
    SCREEN_ORIENTATION("screenOrientation", "direction", Kind.ANGLE, null, new Range(0, 270, 90));

    private static final SonoffTrvzbSetting[] SETTINGS = values();

    private final String channel;
    private final String parameter;
    private final Kind kind;
    private final @Nullable Range gen1;
    private final @Nullable Range gen2;

    SonoffTrvzbSetting(String channel, String parameter) {
        this(channel, parameter, Kind.BOOLEAN, null, null);
    }

    SonoffTrvzbSetting(String channel, String parameter, Kind kind, Range range) {
        this(channel, parameter, kind, range, range);
    }

    SonoffTrvzbSetting(String channel, String parameter, Kind kind, @Nullable Range gen1, @Nullable Range gen2) {
        this.channel = channel;
        this.parameter = parameter;
        this.kind = kind;
        this.gen1 = gen1;
        this.gen2 = gen2;
    }

    public String channel() {
        return channel;
    }

    public String parameter() {
        return parameter;
    }

    public boolean verifiesWrite() {
        return this != MANUAL_TARGET;
    }

    public String diagnosticType() {
        return switch (kind) {
            case BOOLEAN -> "Boolean";
            case ANGLE -> "LCD";
            default -> "Numeric";
        };
    }

    public static @Nullable SonoffTrvzbSetting forParameter(String parameter) {
        for (SonoffTrvzbSetting setting : SETTINGS) {
            if (setting.parameter.equals(parameter)) {
                return setting;
            }
        }
        return null;
    }

    public static @Nullable SonoffTrvzbSetting forChannel(String channel) {
        for (SonoffTrvzbSetting setting : SETTINGS) {
            if (setting.channel.equals(channel)) {
                return setting;
            }
        }
        return null;
    }

    public @Nullable JsonPrimitive fromCommand(Command command, SonoffThermostatModel model) {
        if (!isSupported(model)) {
            return null;
        }
        if (kind == Kind.BOOLEAN) {
            return command instanceof OnOffType value ? new JsonPrimitive(value == OnOffType.ON) : null;
        }
        Range range = range(model);
        if (range == null) {
            return null;
        }

        Long number = switch (kind) {
            case ANGLE -> command instanceof DecimalType decimal ? wholeNumber(decimal.toBigDecimal()) : null;
            case PERCENTAGE -> {
                if (command instanceof QuantityType<?> quantity) {
                    QuantityType<?> converted = quantity.toUnit(Units.PERCENT);
                    yield converted != null ? wholeNumber(converted.toBigDecimal()) : null;
                }
                yield command instanceof DecimalType decimal ? wholeNumber(decimal.toBigDecimal()) : null;
            }
            case TEMPERATURE, OFFSET -> temperatureTenths(command, kind == Kind.OFFSET);
            default -> null;
        };
        if (number == null) {
            return null;
        }
        long value = number;
        // Gen2 accepts only even tenths, but some Item controls send half-degree offsets.
        if (kind == Kind.OFFSET && range.step() == 2 && value % 2 != 0) {
            value += Long.signum(value);
        }
        if (!range.accepts(value, true)) {
            return null;
        }
        return primitive((int) value);
    }

    public @Nullable JsonPrimitive normalize(@Nullable JsonElement value, boolean report, SonoffThermostatModel model) {
        if (!isSupported(model) || value == null || !value.isJsonPrimitive()) {
            return null;
        }
        JsonPrimitive scalar = value.getAsJsonPrimitive();
        if (kind == Kind.BOOLEAN) {
            return scalar.isBoolean() ? scalar : null;
        }

        Range range = range(model);
        if (range == null) {
            return null;
        }
        String text = scalar.getAsString();
        if (kind == Kind.ANGLE) {
            if (!scalar.isString() && !(report && scalar.isNumber())) {
                return null;
            }
        } else if ((!scalar.isNumber() && !(report && scalar.isString()))
                || !text.matches(scalar.isNumber() ? "-?(?:0|[1-9][0-9]*)" : "[+-]?[0-9]+")) {
            return null;
        }

        try {
            int number = Integer.parseInt(text);
            if (kind == Kind.ANGLE && !text.equals(Integer.toString(number))) {
                return null;
            }
            return range.accepts(number, kind == Kind.ANGLE || !report) ? primitive(number) : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public @Nullable State reportedState(@Nullable JsonElement value, SonoffThermostatModel model) {
        if (!isSupported(model) || value == null || !value.isJsonPrimitive()) {
            return null;
        }
        JsonPrimitive scalar = value.getAsJsonPrimitive();
        if (kind == Kind.BOOLEAN) {
            return scalar.isBoolean() ? toState(scalar) : null;
        }
        Range limit = range(model);
        if (limit == null) {
            return null;
        }
        try {
            int number = scalar.getAsBigDecimal().intValueExact();
            // Live reports historically expose raw angles and target temperatures. Query verification stays strict.
            if ((kind == Kind.OFFSET || kind == Kind.PERCENTAGE) && !limit.accepts(number, false)) {
                return null;
            }
            return toState(new JsonPrimitive(number));
        } catch (NumberFormatException | ArithmeticException e) {
            return null;
        }
    }

    public State toState(JsonPrimitive value) {
        return switch (kind) {
            case BOOLEAN -> value.getAsBoolean() ? OnOffType.ON : OnOffType.OFF;
            case ANGLE -> new DecimalType(value.getAsInt());
            case PERCENTAGE -> new QuantityType<>(value.getAsInt(), Units.PERCENT);
            // An offset is a difference. Number:Temperature would convert it as an absolute value.
            case OFFSET -> new DecimalType(BigDecimal.valueOf(value.getAsInt(), 1));
            case TEMPERATURE -> new QuantityType<>(BigDecimal.valueOf(value.getAsInt(), 1), SIUnits.CELSIUS);
        };
    }

    private boolean isSupported(SonoffThermostatModel model) {
        if (model == SonoffThermostatModel.THERMOSTAT_CORE) {
            return switch (this) {
                case CHILD_LOCK, WINDOW_DETECTION, MANUAL_TARGET, FROST_TARGET, CORRECTION -> true;
                default -> false;
            };
        }
        return true;
    }

    private @Nullable Range range(SonoffThermostatModel model) {
        return model == SonoffThermostatModel.TRVZB ? gen1 : gen2;
    }

    private JsonPrimitive primitive(int value) {
        return kind == Kind.ANGLE ? new JsonPrimitive(Integer.toString(value)) : new JsonPrimitive(value);
    }

    private static @Nullable Long wholeNumber(BigDecimal value) {
        try {
            return (long) value.intValueExact();
        } catch (ArithmeticException e) {
            return null;
        }
    }

    private static @Nullable Long temperatureTenths(Command command, boolean relative) {
        double celsius;
        if (command instanceof QuantityType<?> quantity) {
            QuantityType<?> converted = relative ? quantity.toUnitRelative(SIUnits.CELSIUS.toString())
                    : quantity.toUnit(SIUnits.CELSIUS);
            if (converted == null) {
                return null;
            }
            celsius = converted.doubleValue();
        } else if (command instanceof DecimalType decimal) {
            celsius = decimal.doubleValue();
        } else {
            return null;
        }

        double tenths = 10 * celsius;
        long wholeTenths = Math.round(tenths);
        return Double.isFinite(tenths) && Math.abs(tenths - wholeTenths) <= 1e-8 ? wholeTenths : null;
    }

    private enum Kind {
        BOOLEAN,
        TEMPERATURE,
        OFFSET,
        PERCENTAGE,
        ANGLE
    }

    private record Range(int min, int max, int step) {
        boolean accepts(long number, boolean enforceStep) {
            return number >= min && number <= max && (!enforceStep || number % step == 0);
        }
    }
}
