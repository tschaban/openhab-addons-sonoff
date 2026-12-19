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

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.binding.sonoff.internal.SonoffThermostatModel;

/**
 * Operating modes reported by SONOFF Zigbee thermostats.
 *
 * @author tschaban/SmartnyDom - Initial contribution
 */
@NonNullByDefault
enum SonoffTrvzbMode {
    MANUAL(0),
    OFF(1),
    AUTO(2),
    BOOST(3),
    TIMER(4);

    private static final SonoffTrvzbMode[] MODES = values();

    private final int code;

    SonoffTrvzbMode(int code) {
        this.code = code;
    }

    String wireCode() {
        return Integer.toString(code);
    }

    boolean isTimed() {
        return this == BOOST || this == TIMER;
    }

    boolean isSupportedBy(SonoffThermostatModel model) {
        return this != TIMER || model == SonoffThermostatModel.THERMOSTAT_CORE;
    }

    static @Nullable SonoffTrvzbMode fromCode(@Nullable Integer code) {
        if (code != null) {
            for (SonoffTrvzbMode mode : MODES) {
                if (mode.code == code) {
                    return mode;
                }
            }
        }
        return null;
    }

    static @Nullable SonoffTrvzbMode fromName(String name) {
        for (SonoffTrvzbMode mode : MODES) {
            if (mode.name().equals(name)) {
                return mode;
            }
        }
        return null;
    }
}
