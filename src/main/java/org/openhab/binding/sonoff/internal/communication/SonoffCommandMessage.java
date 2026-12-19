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
package org.openhab.binding.sonoff.internal.communication;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.binding.sonoff.internal.SonoffTrvzbSetting;
import org.openhab.binding.sonoff.internal.dto.commands.AbstractCommand;

import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

/**
 * The {@link SonoffCommandMessage} creates a new message to be sent to Ewelink devices
 *
 * @author David Murton - Initial contribution
 */
@NonNullByDefault
public class SonoffCommandMessage {

    private final String command;
    private final @Nullable AbstractCommand<?> params;
    private String deviceid = "";
    private Long sequence = 0L;
    private Boolean lanSupported = false;
    private boolean relayVerification;
    private boolean relayRetry;
    private @Nullable SettingVerification settingVerification;
    private boolean receiptRetry = true;
    private boolean lanPoll;
    private volatile boolean cancelled;
    private long queueGeneration;

    // Api device message
    public SonoffCommandMessage(String deviceid) {
        this.command = "device";
        this.deviceid = deviceid;
        this.params = null;
    }

    // Api devices message
    public SonoffCommandMessage() {
        this.command = "devices";
        this.params = null;
    }

    // Device Message Type
    public SonoffCommandMessage(String command, String deviceid, Boolean lanSupported, AbstractCommand<?> params) {
        this.command = command;
        this.deviceid = deviceid;
        this.lanSupported = lanSupported;
        this.params = params;
    }

    // WebSocket Login Message Type
    public SonoffCommandMessage(String command, AbstractCommand<?> params) {
        this.command = command;
        this.params = params;
    }

    public String getCommand() {
        return this.command;
    }

    public String getDeviceid() {
        return this.deviceid;
    }

    public Long getSequence() {
        return this.sequence;
    }

    public void setSequence() {
        this.sequence = SonoffCommandMessageUtilities.getSequence();
    }

    public Boolean getLanSupported() {
        return this.lanSupported;
    }

    public SonoffCommandMessage withLanPoll() {
        lanPoll = true;
        return this;
    }

    public boolean isLanPoll() {
        return lanPoll;
    }

    public SonoffCommandMessage withRelayVerification() {
        relayVerification = true;
        return this;
    }

    public boolean isRelayVerification() {
        return relayVerification;
    }

    public SonoffCommandMessage withRelayRetry() {
        relayRetry = true;
        return this;
    }

    public boolean isRelayRetry() {
        return relayRetry;
    }

    public SonoffCommandMessage withSettingVerification(SonoffTrvzbSetting setting, boolean secondGeneration) {
        AbstractCommand<?> params = this.params;
        JsonPrimitive expected = null;
        if (!lanSupported && setting.verifiesWrite() && setting.parameter().equals(command) && params != null
                && params.getCommand() instanceof JsonObject settings && settings.size() == 1) {
            expected = setting.normalize(settings.get(command), false, secondGeneration);
        }
        settingVerification = expected == null ? null : new SettingVerification(setting, secondGeneration, expected);
        return this;
    }

    public boolean isSettingVerification() {
        return settingVerification != null;
    }

    @Nullable
    SettingVerification getSettingVerification() {
        return settingVerification;
    }

    record SettingVerification(SonoffTrvzbSetting setting, boolean secondGeneration, JsonPrimitive expected) {
        boolean matchesUiid(int uiid) {
            return uiid == (secondGeneration ? 7049 : 7017);
        }
    }

    public SonoffCommandMessage withoutReceiptRetry() {
        receiptRetry = false;
        return this;
    }

    boolean allowsReceiptRetry() {
        return receiptRetry;
    }

    void setQueueGeneration(long generation) {
        queueGeneration = generation;
    }

    long getQueueGeneration() {
        return queueGeneration;
    }

    void cancel() {
        cancelled = true;
    }

    boolean isCancelled() {
        return cancelled;
    }

    public @Nullable AbstractCommand<?> getParams() {
        return this.params;
    }
}
