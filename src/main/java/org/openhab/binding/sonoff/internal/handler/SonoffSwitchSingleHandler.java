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

import java.util.Set;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.binding.sonoff.internal.communication.SonoffCommandMessage;
import org.openhab.binding.sonoff.internal.config.DeviceConfig;
import org.openhab.binding.sonoff.internal.dto.commands.SLed;
import org.openhab.binding.sonoff.internal.dto.commands.SingleSwitch;
import org.openhab.core.library.types.OnOffType;
import org.openhab.core.library.types.StringType;
import org.openhab.core.thing.ChannelUID;
import org.openhab.core.thing.Thing;
import org.openhab.core.types.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The {@link SonoffSwitchSingleHandler} allows the handling of commands and updates to Devices with uuid's:
 * 1
 *
 * @author David Murton - Initial contribution
 */
@NonNullByDefault
public class SonoffSwitchSingleHandler extends SonoffBaseDeviceHandler {

    private final Logger logger = LoggerFactory.getLogger(SonoffSwitchSingleHandler.class);
    private @Nullable ScheduledFuture<?> localTask;

    public SonoffSwitchSingleHandler(Thing thing) {
        super(thing);
    }

    public void startTasks() {
        SonoffAccountHandler currentAccount = this.account;
        if (!isLocalIn || !isLocalOut || currentAccount == null || localTask != null) {
            return;
        }
        DeviceConfig config = this.getConfigAs(DeviceConfig.class);
        if (!Boolean.TRUE.equals(config.local)) {
            return;
        }
        Runnable localPollData = () -> {
            if (this.account != currentAccount) {
                return;
            }
            String mode = currentAccount.getMode();
            if (mode.equals("local") || (mode.equals("mixed") && !this.cloud)) {
                queueMessage(new SonoffCommandMessage("switch", this.deviceid, true, new SingleSwitch()).withLanPoll());
            }
        };
        localTask = scheduler.scheduleWithFixedDelay(localPollData, 10, config.localPoll, TimeUnit.SECONDS);
    }

    public void cancelTasks() {
        final ScheduledFuture<?> localTask = this.localTask;
        if (localTask != null) {
            localTask.cancel(true);
            this.localTask = null;
        }
    }

    @Override
    public void handleCommand(ChannelUID channelUID, Command command) {
        SonoffCommandMessage message = null;
        if (command instanceof RefreshType) {
            return;
        } else {
            switch (channelUID.getId()) {
                case "switch":
                    SingleSwitch singleSwitch = new SingleSwitch();
                    singleSwitch.setSwitch(command.toString().toLowerCase());
                    message = new SonoffCommandMessage("switch", this.deviceid, isLocalOut ? true : false,
                            singleSwitch);
                    String thingType = getThing().getThingTypeUID().getId();
                    if (command instanceof OnOffType
                            && Set.of("1", "6", "14", "27", "81", "107", "160", "209").contains(thingType)) {
                        message.withRelayVerification();
                        if (("1".equals(thingType) || "6".equals(thingType))
                                && Boolean.TRUE.equals(getConfigAs(DeviceConfig.class).retryUnconfirmedRelayCommands)) {
                            message.withRelayRetry();
                        }
                    }
                    break;
                case "sled":
                    SLed sled = new SLed();
                    sled.setSledOnline(command.toString().toLowerCase());
                    message = new SonoffCommandMessage("sledOnline", this.deviceid, false, sled);
                    break;
            }
            if (message != null) {
                queueMessage(message);
            } else {
                logger.debug("Unable to send command as was null for device {}", this.deviceid);
            }
        }
    }

    @Override
    public void updateRelayVerification(int outlet, String status) {
        updateState("commandStatus", new StringType(status));
    }

    @Override
    public void updateVerifiedRelay(SonoffDeviceState newDevice, int outlet) {
        updateState("switch", newDevice.getParameters().getSwitch0());
    }

    @Override
    public void updateDevice(SonoffDeviceState newDevice) {
        if (this.getThing().getChannel("switch") != null) {
            updateState("switch", newDevice.getParameters().getSwitch0());
        }

        updateState("rssi", newDevice.getParameters().getRssi());
        updateState("sled", newDevice.getParameters().getNetworkLED());
        updateState("ipaddress", newDevice.getIpAddress());
        // Connections
        this.cloud = newDevice.getCloud();
        this.local = newDevice.getLocal();
        updateState("cloudOnline", this.cloud ? new StringType("Connected") : new StringType("Disconnected"));
        updateState("localOnline", this.local ? new StringType("Connected") : new StringType("Disconnected"));
        updateStatus();
    }
}
