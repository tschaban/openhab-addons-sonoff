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

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;

/**
 * Models using the eWeLink Zigbee thermostat protocol.
 *
 * @author tschaban/SmartnyDom - Initial contribution
 */
@NonNullByDefault
public enum SonoffThermostatModel {
    TRVZB(7017),
    TRV_ZBT(7049),
    THERMOSTAT_CORE(7050);

    private final int uiid;

    SonoffThermostatModel(int uiid) {
        this.uiid = uiid;
    }

    public int uiid() {
        return uiid;
    }

    public static @Nullable SonoffThermostatModel forUiid(int uiid) {
        for (SonoffThermostatModel model : values()) {
            if (model.uiid == uiid) {
                return model;
            }
        }
        return null;
    }
}
