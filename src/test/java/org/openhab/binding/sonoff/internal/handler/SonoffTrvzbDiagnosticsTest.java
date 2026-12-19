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

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * Verifies model scope and filtering of the Thermostat Core diagnostics.
 *
 * @author tschaban/SmartnyDom - Initial contribution
 */
@Isolated
@NonNullByDefault
class SonoffTrvzbDiagnosticsTest {
    private static final String CORE_LINE = "Thermostat Core settings report uiid=7050 values=";

    @Test
    void coreDiagnosticsKeepOnlyAllowlistedValuesAndPreserveScalarTypes() {
        List<String> messages = capture(7050, Level.DEBUG, """
                {
                  "temControl": true, "temControlMinValue": "-5", "temControlMaxValue": 10,
                  "deviceid": "test-secret", "temperaturePassword": "test-secret", "ignore": 8,
                  "radarSetting": {
                    "enabled": false, "sensitivity": "HIGH", "disturbEnable": "on",
                    "startTime": "23:30", "endTime": "7:00", "token": "test-secret", "extra": 5
                  },
                  "screenSetting": {
                    "standByBr": "25", "runBr": 70, "disturbEnable": false, "disturbBr": 15,
                    "startTime": "02:05", "endTime": "07:15:30", "nested": {"runBr": "test-secret"}
                  }
                }
                """);

        assertCoreValues(messages, """
                {
                  "temControl": true, "temControlMinValue": "-5", "temControlMaxValue": 10,
                  "radarSetting": {
                    "enabled": false, "sensitivity": "HIGH", "disturbEnable": "on",
                    "startTime": "23:30", "endTime": "7:00"
                  },
                  "screenSetting": {
                    "standByBr": "25", "runBr": 70, "disturbEnable": false, "disturbBr": 15,
                    "startTime": "02:05", "endTime": "07:15:30"
                  }
                }
                """);
        assertTrue(messages.stream().noneMatch(message -> message.contains("test-secret")));
    }

    @Test
    void partialReportsKeepExplicitNullsAndOmitMalformedOrAbsentFields() {
        List<String> messages = capture(7050, Level.DEBUG, """
                {
                  "temControlMinValue": null, "temControlMaxValue": 1e2, "radarSetting": null,
                  "screenSetting": {
                    "standByBr": {"value": 20}, "runBr": null, "disturbEnable": "OFF",
                    "disturbBr": "test-secret", "startTime": "25:00", "endTime": " 07:00"
                  }
                }
                """);

        assertCoreValues(messages, """
                {
                  "temControlMinValue": null, "radarSetting": null,
                  "screenSetting": {"runBr": null, "disturbEnable": "OFF"}
                }
                """);
        assertTrue(messages.stream().noneMatch(message -> message.contains("test-secret")));
    }

    @Test
    void unrelatedOrRejectedFieldsDoNotEmitCoreSettingsLine() {
        List<String> messages = capture(7050, Level.DEBUG, """
                {
                  "workMode": "0", "temControl": "test-secret",
                  "radarSetting": {"sensitivity": "test-secret", "enabled": [true]},
                  "screenSetting": {"runBr": "123456", "unknown": "test-secret", "endTime": "11:60"}
                }
                """);

        assertNoCoreLine(messages);
        assertTrue(messages.stream().anyMatch(message -> message.startsWith("TRVZB report ")));
        assertTrue(messages.stream().noneMatch(message -> message.contains("test-secret")));
    }

    @ParameterizedTest
    @ValueSource(ints = { 7017, 7049 })
    void otherThermostatModelsDoNotEmitCoreSettingsLine(int uiid) {
        List<String> messages = capture(uiid, Level.DEBUG, """
                {"workMode":"0","temControl":false,"screenSetting":{"runBr":60},"radarSetting":{"enabled":true}}
                """);

        assertNoCoreLine(messages);
        assertTrue(messages.stream().anyMatch(message -> message.startsWith("TRVZB report ")));
    }

    @Test
    void coreSettingsDiagnosticsRequireDebugLogging() {
        assertTrue(capture(7050, Level.INFO, """
                {"workMode":"0","temControl":true,"radarSetting":{"enabled":false}}
                """).isEmpty());
    }

    private static void assertCoreValues(List<String> messages, String expectedValues) {
        List<String> reports = messages.stream().filter(message -> message.startsWith(CORE_LINE)).toList();
        assertEquals(1, reports.size());
        assertEquals(json(expectedValues), json(reports.getFirst().substring(CORE_LINE.length())));
    }

    private static void assertNoCoreLine(List<String> messages) {
        assertTrue(messages.stream().noneMatch(message -> message.startsWith("Thermostat Core settings report ")));
    }

    private static List<String> capture(int uiid, Level level, String payload) {
        Logger logger = (Logger) LoggerFactory.getLogger(SonoffTrvzbDiagnostics.class);
        Level previous = logger.getLevel();
        Thread callingThread = Thread.currentThread();
        var appender = new ListAppender<ILoggingEvent>() {
            @Override
            protected void append(ILoggingEvent event) {
                if (Thread.currentThread() == callingThread) {
                    super.append(event);
                }
            }
        };
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(level);
        try {
            SonoffTrvzbDiagnostics.report(uiid, json(payload));
            return appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(previous);
            appender.stop();
        }
    }

    private static JsonObject json(String value) {
        return JsonParser.parseString(value).getAsJsonObject();
    }
}
