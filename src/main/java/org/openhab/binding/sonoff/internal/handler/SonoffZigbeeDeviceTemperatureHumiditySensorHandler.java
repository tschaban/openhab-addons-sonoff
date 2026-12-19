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
package org.openhab.binding.sonoff.internal.handler;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.openhab.core.library.types.StringType;
import org.openhab.core.thing.ChannelUID;
import org.openhab.core.thing.Thing;
import org.openhab.core.types.Command;
import org.openhab.core.types.RefreshType;
import org.openhab.core.types.State;

/**
 * The {@link SonoffZigbeeDeviceTemperatureHumiditySensorHandler} is responsible for updates and handling commands
 * to/from Zigbee Devices
 *
 * @author David Murton - Initial contribution
 * @author tschaban/SmartnyDom - Refresh linked sensor channels from cached state
 */
@NonNullByDefault
public class SonoffZigbeeDeviceTemperatureHumiditySensorHandler extends SonoffBaseZigbeeHandler {

    public SonoffZigbeeDeviceTemperatureHumiditySensorHandler(Thing thing) {
        super(thing);
    }

    @Override
    public void handleCommand(ChannelUID channelUID, Command command) {
        SonoffAccountHandler current = account;
        if (command != RefreshType.REFRESH || current == null || "local".equals(current.getMode())) {
            return;
        }

        SonoffDeviceState state = current.getState(deviceid);
        if (state != null) {
            publishChannel(channelUID, state);
        }
    }

    @Override
    public void updateDevice(SonoffDeviceState newDevice) {
        this.cloud = newDevice.getCloud();
        getThing().getChannels().forEach(channel -> publishChannel(channel.getUID(), newDevice));
        updateStatus();
    }

    private void publishChannel(ChannelUID channelUID, SonoffDeviceState device) {
        SonoffDeviceStateParameters parameters = device.getParameters();
        State state = switch (channelUID.getId()) {
            case "battery" -> parameters.getBatteryLevel();
            case "trigTime" -> parameters.getTrigTime();
            case "temperature" -> parameters.getTemperature();
            case "humidity" -> parameters.getHumidity();
            case "temperatureMax" -> parameters.getTemperatureMax();
            case "temperatureMin" -> parameters.getTemperatureMin();
            case "temperatureAvg" -> parameters.getTemperatureAvg();
            case "humidityMax" -> parameters.getHumidityMax();
            case "humidityMin" -> parameters.getHumidityMin();
            case "humidityAvg" -> parameters.getHumidityAvg();
            case "cloudOnline" -> new StringType(device.getCloud() ? "Connected" : "Disconnected");
            default -> null;
        };
        if (state != null) {
            updateState(channelUID, state);
        }
    }

    @Override
    public void startTasks() {
    }

    @Override
    public void cancelTasks() {
    }
}
