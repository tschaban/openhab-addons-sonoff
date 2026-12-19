/**
 * Copyright (c) 2010-2024 Contributors to the openHAB project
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

package org.openhab.binding.sonoff.internal.dto.commands;

import java.io.Serializable;

import com.google.gson.annotations.Expose;
import com.google.gson.annotations.SerializedName;

/**
 * Command DTO for UUID 226 Circuit Breaker that uses boolean switch values
 *
 * @author tschaban/SmartnyDom - Initial contribution
 */
public class CircuitBreakerSwitch extends AbstractCommand<CircuitBreakerSwitch> implements Serializable {

    @SerializedName("switch")
    @Expose
    private Boolean switch0;

    private static final long serialVersionUID = 1205249120703729171L;

    public Boolean getSwitch() {
        return switch0;
    }

    public void setSwitch(Boolean switch0) {
        this.switch0 = switch0;
    }

    @Override
    public CircuitBreakerSwitch getCommand() {
        return this;
    }
}
