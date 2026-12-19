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
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.openhab.binding.sonoff.internal.SonoffBindingConstants;
import org.openhab.core.thing.Bridge;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * Tests cloud state and child discovery data for the CAM-C44HE bridge.
 *
 * @author tschaban/SmartnyDom - Initial contribution
 */
class SonoffCameraBridgeHandlerTest {
    private static JsonObject device() {
        return JsonParser.parseString("""
                {"deviceid":"camera", "devicekey":"key", "name":"camera", "brandName":"SONOFF",
                 "productModel":"CAM-C44HE", "extra":{"uiid":279},
                 "params":{"subDevices":[{"deviceid":"child", "uiid":7003}]}}
                """).getAsJsonObject();
    }

    @Test
    void cameraIsDiscoverableCloudBridgeWithoutClaimedLanSupport() {
        assertEquals(SonoffBindingConstants.THING_TYPE_279, SonoffBindingConstants.createMap().get(279));
        assertEquals(SonoffBindingConstants.THING_TYPE_279, SonoffBindingConstants.createZigbeeBridgeMap().get(279));
        assertTrue(SonoffBindingConstants.DISCOVERABLE_THING_TYPE_UIDS.contains(SonoffBindingConstants.THING_TYPE_279));
        assertFalse(SonoffBindingConstants.LAN_IN.contains(279));
        assertFalse(SonoffBindingConstants.LAN_OUT.contains(279));
    }

    @Test
    void partialAndMalformedUpdatesPreserveChildrenUntilExplicitReplacement() {
        SonoffDeviceState state = new SonoffDeviceState(device());
        assertEquals(1, state.getSubDevices().size());
        state.updateState(JsonParser.parseString("{\"params\":{\"power\":\"on\"}}").getAsJsonObject());
        assertEquals(1, state.getSubDevices().size());
        state.updateState(JsonParser.parseString("{\"params\":{\"subDevices\":null}}").getAsJsonObject());
        assertEquals(1, state.getSubDevices().size());
        state.updateState(JsonParser.parseString("{\"params\":{\"subDevices\":[]}}").getAsJsonObject());
        assertEquals(0, state.getSubDevices().size());
    }

    @Test
    void childLookupToleratesMissingAccountAndStateAndRecovers() {
        SonoffCameraBridgeHandler handler = new SonoffCameraBridgeHandler(mock(Bridge.class));
        assertTrue(handler.getSubDevices().size() == 0);
        SonoffAccountHandler account = mock(SonoffAccountHandler.class);
        handler.account = account;
        handler.deviceid = "camera";
        when(account.getState("camera")).thenReturn(null, new SonoffDeviceState(device()));
        assertTrue(handler.getSubDevices().size() == 0);
        assertEquals("child", handler.getSubDevices().get(0).getAsJsonObject().get("deviceid").getAsString());
    }

    @Test
    void cameraThingPropertiesExcludeDeviceKeyWithoutModifyingInput() {
        class CapturingHandler extends SonoffCameraBridgeHandler {
            java.util.Map<String, String> published;

            CapturingHandler() {
                super(mock(Bridge.class));
            }

            @Override
            protected void updateProperties(java.util.Map<String, String> properties) {
                published = properties;
            }
        }
        CapturingHandler handler = new CapturingHandler();
        java.util.Map<String, String> properties = new java.util.HashMap<>();
        properties.put("Device Key", "secret-test-key");
        properties.put("Name", "Camera");
        handler.setProperties(properties);
        assertFalse(handler.published.containsKey("Device Key"));
        assertEquals("Camera", handler.published.get("Name"));
        assertEquals("secret-test-key", properties.get("Device Key"));
    }

    @Test
    void unconfiguredOnvifClearsProfilesAndMotion() throws Exception {
        Bridge bridge = mock(Bridge.class);
        when(bridge.getConfiguration()).thenReturn(new org.openhab.core.config.core.Configuration());
        java.util.concurrent.CountDownLatch published = new java.util.concurrent.CountDownLatch(2);
        java.util.Map<String, org.openhab.core.types.State> states = new java.util.concurrent.ConcurrentHashMap<>();
        SonoffCameraBridgeHandler handler = new SonoffCameraBridgeHandler(bridge) {
            @Override
            protected void updateState(String channel, org.openhab.core.types.State state) {
                if (java.util.Set.of("cameraProfiles", "motion").contains(channel)
                        && states.putIfAbsent(channel, state) == null) {
                    published.countDown();
                }
            }
        };
        java.util.concurrent.ScheduledExecutorService scheduler = mock(
                java.util.concurrent.ScheduledExecutorService.class);
        java.util.concurrent.atomic.AtomicReference<Runnable> periodic = new java.util.concurrent.atomic.AtomicReference<>();
        when(scheduler.scheduleWithFixedDelay(any(Runnable.class), anyLong(), anyLong(), any()))
                .thenAnswer(invocation -> {
                    periodic.set(invocation.getArgument(0));
                    return mock(java.util.concurrent.ScheduledFuture.class);
                });
        Class<?> type = handler.getClass();
        java.lang.reflect.Field field = null;
        while (type != null && field == null) {
            try {
                field = type.getDeclaredField("scheduler");
            } catch (NoSuchFieldException e) {
                type = type.getSuperclass();
            }
        }
        assertNotNull(field);
        field.setAccessible(true);
        field.set(handler, scheduler);
        try {
            handler.startTasks();
            assertNotNull(periodic.get());
            periodic.get().run();
            assertTrue(published.await(5, java.util.concurrent.TimeUnit.SECONDS));
            for (String channel : java.util.List.of("cameraProfiles", "motion")) {
                assertEquals(org.openhab.core.types.UnDefType.UNDEF, states.get(channel), channel);
            }
        } finally {
            handler.cancelTasks();
        }
    }

    private static void publish(SonoffCameraBridgeHandler handler, long generation, String channel) throws Exception {
        java.lang.reflect.Method method = SonoffCameraBridgeHandler.class.getDeclaredMethod("publish", long.class,
                String.class, org.openhab.core.types.State.class);
        method.setAccessible(true);
        method.invoke(handler, generation, channel, org.openhab.core.types.UnDefType.UNDEF);
    }

    @Test
    void cancelWaitsForPublicationAndRejectsPriorGeneration() throws Exception {
        java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger publications = new java.util.concurrent.atomic.AtomicInteger();
        SonoffCameraBridgeHandler handler = new SonoffCameraBridgeHandler(mock(Bridge.class)) {
            @Override
            protected void updateState(String channel, org.openhab.core.types.State state) {
                publications.incrementAndGet();
                entered.countDown();
                try {
                    if (!release.await(5, java.util.concurrent.TimeUnit.SECONDS)) {
                        throw new AssertionError("Timed out waiting to release callback");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
            }
        };
        java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var publishing = executor.submit(() -> {
                publish(handler, 0, "motion");
                return null;
            });
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS));
            var cancelStarted = new java.util.concurrent.CountDownLatch(1);
            var cancelling = executor.submit(() -> {
                cancelStarted.countDown();
                handler.cancelTasks();
                return null;
            });
            assertTrue(cancelStarted.await(5, java.util.concurrent.TimeUnit.SECONDS));
            assertThrows(java.util.concurrent.TimeoutException.class,
                    () -> cancelling.get(100, java.util.concurrent.TimeUnit.MILLISECONDS));
            release.countDown();
            publishing.get(5, java.util.concurrent.TimeUnit.SECONDS);
            cancelling.get(5, java.util.concurrent.TimeUnit.SECONDS);
            publish(handler, 0, "motion");
            assertEquals(1, publications.get());
            publish(handler, 1, "motion");
            assertEquals(2, publications.get());
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void publicationCallbackCanCancelReentrantly() throws Exception {
        java.util.concurrent.atomic.AtomicInteger publications = new java.util.concurrent.atomic.AtomicInteger();
        SonoffCameraBridgeHandler handler = new SonoffCameraBridgeHandler(mock(Bridge.class)) {
            @Override
            protected void updateState(String channel, org.openhab.core.types.State state) {
                publications.incrementAndGet();
                cancelTasks();
            }
        };
        java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            executor.submit(() -> {
                publish(handler, 0, "motion");
                return null;
            }).get(5, java.util.concurrent.TimeUnit.SECONDS);
            publish(handler, 0, "motion");
            assertEquals(1, publications.get());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void stopBypassesQueuedMovesWhileCameraWorkIsBlocked() throws Exception {
        SonoffCameraBridgeHandler handler = new SonoffCameraBridgeHandler(mock(Bridge.class));
        java.util.concurrent.ThreadPoolExecutor camera = new java.util.concurrent.ThreadPoolExecutor(1, 1, 0,
                java.util.concurrent.TimeUnit.SECONDS, new java.util.concurrent.LinkedBlockingDeque<>(8));
        java.util.concurrent.ThreadPoolExecutor ptz = new java.util.concurrent.ThreadPoolExecutor(1, 1, 0,
                java.util.concurrent.TimeUnit.SECONDS, new java.util.concurrent.LinkedBlockingDeque<>(8));
        camera.prestartCoreThread();
        ptz.prestartCoreThread();
        var snapshotStarted = new java.util.concurrent.CountDownLatch(1);
        var releaseSnapshot = new java.util.concurrent.CountDownLatch(1);
        var moveStarted = new java.util.concurrent.CountDownLatch(1);
        var releaseMove = new java.util.concurrent.CountDownLatch(1);
        var stopped = new java.util.concurrent.CountDownLatch(1);
        var queuedMoveRan = new java.util.concurrent.atomic.AtomicBoolean();
        try {
            for (var entry : java.util.Map.of("cameraWorker", camera, "ptzWorker", ptz).entrySet()) {
                var field = SonoffCameraBridgeHandler.class.getDeclaredField(entry.getKey());
                field.setAccessible(true);
                field.set(handler, entry.getValue());
            }
            var cameraSubmit = SonoffCameraBridgeHandler.class.getDeclaredMethod("submitCameraWork", Runnable.class,
                    boolean.class);
            var ptzSubmit = SonoffCameraBridgeHandler.class.getDeclaredMethod("submitPtzWork", Runnable.class,
                    boolean.class);
            cameraSubmit.setAccessible(true);
            ptzSubmit.setAccessible(true);
            Runnable snapshot = () -> {
                snapshotStarted.countDown();
                try {
                    releaseSnapshot.await(5, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            };
            Runnable runningMove = () -> {
                moveStarted.countDown();
                try {
                    releaseMove.await(5, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            };
            cameraSubmit.invoke(handler, snapshot, false);
            ptzSubmit.invoke(handler, runningMove, false);
            assertTrue(snapshotStarted.await(5, java.util.concurrent.TimeUnit.SECONDS));
            assertTrue(moveStarted.await(5, java.util.concurrent.TimeUnit.SECONDS));
            ptzSubmit.invoke(handler, (Runnable) () -> queuedMoveRan.set(true), false);
            ptzSubmit.invoke(handler, (Runnable) stopped::countDown, true);
            releaseMove.countDown();
            assertTrue(stopped.await(5, java.util.concurrent.TimeUnit.SECONDS));
            assertFalse(queuedMoveRan.get());
            assertEquals(1, releaseSnapshot.getCount());
        } finally {
            releaseSnapshot.countDown();
            releaseMove.countDown();
            handler.cancelTasks();
            camera.shutdownNow();
            ptz.shutdownNow();
        }
    }

    private static JsonObject update(String params) {
        return JsonParser.parseString("{\"params\":" + params + "}").getAsJsonObject();
    }

    @Test
    void cameraAddressTracksCompleteActiveNetworkAndRejectsAmbiguousPartialChanges() {
        SonoffDeviceState state = new SonoffDeviceState(device());
        assertNull(state.getCameraIPv4());
        state.updateState(update("{\"network\":[\"wlan\"],\"wlan\":{\"ipv4\":\"192.168.10.4\"}}"));
        assertEquals("192.168.10.4", state.getCameraIPv4());
        state.updateState(update("{\"power\":\"on\"}"));
        assertEquals("192.168.10.4", state.getCameraIPv4());
        state.updateState(update("{\"network\":[\"ethernet\"]}"));
        assertNull(state.getCameraIPv4());
        state.updateState(update("{\"network\":[\"ethernet\"],\"ethernet\":{\"ipv4\":\"192.168.10.8\"}}"));
        assertEquals("192.168.10.8", state.getCameraIPv4());
        state.updateState(update("{\"wlan\":{\"ipv4\":\"192.168.10.4\"}}"));
        assertNull(state.getCameraIPv4());
        state.updateState(update("{\"network\":[\"wlan\",\"ethernet\"],"
                + "\"wlan\":{\"ipv4\":\"192.168.10.4\"},\"ethernet\":{\"ipv4\":\"192.168.10.8\"}}"));
        assertNull(state.getCameraIPv4());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = { "0.1.2.3", "127.0.0.1", "169.254.1.1", "224.0.0.1",
            "255.255.255.255", "192.168.1.256", "192.168.01.1", "example.com", "1.2.3" })
    void cameraRejectsUnsafeOrMalformedAddresses(String address) {
        SonoffDeviceState state = new SonoffDeviceState(device());
        JsonObject params = new JsonObject();
        var interfaces = new com.google.gson.JsonArray();
        interfaces.add("wlan");
        params.add("network", interfaces);
        JsonObject wlan = new JsonObject();
        wlan.addProperty("ipv4", address);
        params.add("wlan", wlan);
        JsonObject payload = new JsonObject();
        payload.add("params", params);
        state.updateState(payload);
        assertNull(state.getCameraIPv4());
    }

    @Test
    void nonCameraDoesNotUseCameraAddress() {
        JsonObject data = device();
        data.getAsJsonObject("extra").addProperty("uiid", 1);
        SonoffDeviceState state = new SonoffDeviceState(data);
        state.updateState(update("{\"network\":[\"wlan\"],\"wlan\":{\"ipv4\":\"192.168.10.4\"}}"));
        assertNull(state.getCameraIPv4());
    }

    @Test
    void ptzProfileRequiresExplicitChoiceWhenAutomaticSelectionIsAmbiguous() {
        var fixed = new org.openhab.binding.sonoff.internal.camera.OnvifCameraClient.Profile("fixed", "Fixed", false);
        var ptz = new org.openhab.binding.sonoff.internal.camera.OnvifCameraClient.Profile("ptz", "Moving", true);
        var second = new org.openhab.binding.sonoff.internal.camera.OnvifCameraClient.Profile("other", "Other", true);
        assertEquals("ptz", SonoffCameraBridgeHandler.resolvePtzProfile("", java.util.List.of(fixed, ptz)));
        assertEquals("", SonoffCameraBridgeHandler.resolvePtzProfile("", java.util.List.of(fixed)));
        assertEquals("", SonoffCameraBridgeHandler.resolvePtzProfile("", java.util.List.of(ptz, second)));
        assertEquals("other", SonoffCameraBridgeHandler.resolvePtzProfile("other", java.util.List.of(ptz, second)));
    }

    private static java.util.List<String> mappedLenses(SonoffCameraBridgeHandler handler,
            org.openhab.binding.sonoff.internal.camera.OnvifCameraClient client,
            java.util.List<org.openhab.binding.sonoff.internal.camera.OnvifCameraClient.Profile> profiles)
            throws Exception {
        var method = SonoffCameraBridgeHandler.class.getDeclaredMethod("resolveLensProfiles",
                org.openhab.binding.sonoff.internal.camera.OnvifCameraClient.class, java.util.List.class);
        method.setAccessible(true);
        Object mapping = method.invoke(handler, client, profiles);
        var fixed = mapping.getClass().getDeclaredMethod("fixed");
        var ptz = mapping.getClass().getDeclaredMethod("ptz");
        fixed.setAccessible(true);
        ptz.setAccessible(true);
        return java.util.List.of((String) fixed.invoke(mapping), (String) ptz.invoke(mapping));
    }

    @Test
    void streamPathsMapLensesWithoutAssumingProfileTokenOrOrder() throws Exception {
        var handler = new SonoffCameraBridgeHandler(mock(Bridge.class));
        var client = mock(org.openhab.binding.sonoff.internal.camera.OnvifCameraClient.class);
        var fixed = new org.openhab.binding.sonoff.internal.camera.OnvifCameraClient.Profile("zero", "A", true);
        var ptz = new org.openhab.binding.sonoff.internal.camera.OnvifCameraClient.Profile("one", "B", true);
        when(client.streamUri("zero")).thenReturn(java.net.URI.create("rtsp://192.0.2.1/av_stream1/main"));
        when(client.streamUri("one")).thenReturn(java.net.URI.create("rtsp://192.0.2.1/av_stream0/main"));
        assertEquals(java.util.List.of("zero", "one"), mappedLenses(handler, client, java.util.List.of(ptz, fixed)));
    }

    @Test
    void secondaryStreamPathsMapLensesWithoutAssumingProfileOrder() throws Exception {
        var handler = new SonoffCameraBridgeHandler(mock(Bridge.class));
        var client = mock(org.openhab.binding.sonoff.internal.camera.OnvifCameraClient.class);
        var ptz = new org.openhab.binding.sonoff.internal.camera.OnvifCameraClient.Profile("a", "A", true);
        var fixed = new org.openhab.binding.sonoff.internal.camera.OnvifCameraClient.Profile("b", "B", true);
        when(client.streamUri("a")).thenReturn(java.net.URI.create("rtsp://192.0.2.1/av_stream0/sec"));
        when(client.streamUri("b")).thenReturn(java.net.URI.create("rtsp://192.0.2.1/av_stream1/sec"));
        assertEquals(java.util.List.of("b", "a"), mappedLenses(handler, client, java.util.List.of(ptz, fixed)));
    }

    @Test
    void ambiguousAndUnknownPathsAreNotAssignedToLenses() throws Exception {
        var handler = new SonoffCameraBridgeHandler(mock(Bridge.class));
        var client = mock(org.openhab.binding.sonoff.internal.camera.OnvifCameraClient.class);
        var first = new org.openhab.binding.sonoff.internal.camera.OnvifCameraClient.Profile("first", "A", true);
        var second = new org.openhab.binding.sonoff.internal.camera.OnvifCameraClient.Profile("second", "B", true);
        when(client.streamUri("first")).thenReturn(java.net.URI.create("rtsp://192.0.2.1/av_stream0/main"));
        when(client.streamUri("second")).thenReturn(java.net.URI.create("rtsp://192.0.2.1/av_stream0/main"));
        assertEquals(java.util.List.of("", ""), mappedLenses(handler, client, java.util.List.of(first, second)));
        when(client.streamUri("second")).thenReturn(java.net.URI.create("rtsp://192.0.2.1/unrelated"));
        assertEquals(java.util.List.of("", "first"), mappedLenses(handler, client, java.util.List.of(first, second)));
    }

    @Test
    void failedStreamLookupDoesNotAssumeOtherProfileIsUnique() throws Exception {
        var handler = new SonoffCameraBridgeHandler(mock(Bridge.class));
        var client = mock(org.openhab.binding.sonoff.internal.camera.OnvifCameraClient.class);
        var first = new org.openhab.binding.sonoff.internal.camera.OnvifCameraClient.Profile("first", "A", true);
        var second = new org.openhab.binding.sonoff.internal.camera.OnvifCameraClient.Profile("second", "B", true);
        when(client.streamUri("first")).thenReturn(java.net.URI.create("rtsp://192.0.2.1/av_stream1/main"));
        when(client.streamUri("second")).thenThrow(new java.io.IOException("not available"));
        assertEquals(java.util.List.of("", ""), mappedLenses(handler, client, java.util.List.of(first, second)));
    }

    private static Object newClient(SonoffCameraBridgeHandler handler, long generation) throws Exception {
        var method = SonoffCameraBridgeHandler.class.getDeclaredMethod("newClient", long.class);
        method.setAccessible(true);
        return method.invoke(handler, generation);
    }

    private static java.net.URI clientEndpoint(Object client) throws Exception {
        var field = org.openhab.binding.sonoff.internal.camera.OnvifCameraClient.class
                .getDeclaredField("deviceService");
        field.setAccessible(true);
        return (java.net.URI) field.get(client);
    }

    @Test
    void explicitOnvifEndpointTakesPrecedenceAndStaleGenerationIsRejected() throws Exception {
        Bridge bridge = mock(Bridge.class);
        when(bridge.getConfiguration()).thenReturn(new org.openhab.core.config.core.Configuration(java.util.Map
                .of("onvifService", "http://192.168.10.8/onvif/device_service", "cameraIp", "not-an-address")));
        SonoffCameraBridgeHandler handler = new SonoffCameraBridgeHandler(bridge);
        Object client = newClient(handler, 0);
        assertNotNull(client);
        assertEquals(java.net.URI.create("http://192.168.10.8/onvif/device_service"), clientEndpoint(client));
        ((AutoCloseable) client).close();
        handler.cancelTasks();
        assertNull(newClient(handler, 0));
    }

    @Test
    void invalidExplicitEndpointDoesNotFallBackToAnotherAddress() throws Exception {
        Bridge bridge = mock(Bridge.class);
        when(bridge.getConfiguration()).thenReturn(new org.openhab.core.config.core.Configuration(
                java.util.Map.of("onvifService", "invalid URI", "cameraIp", "192.168.10.8")));
        SonoffCameraBridgeHandler handler = new SonoffCameraBridgeHandler(bridge);
        assertNull(newClient(handler, 0));
    }

    @Test
    void cachedDiscoveredEndpointIsUsedOnlyForMatchingCameraAddress() throws Exception {
        Bridge bridge = mock(Bridge.class);
        when(bridge.getConfiguration()).thenReturn(new org.openhab.core.config.core.Configuration(java.util.Map.of()));
        SonoffCameraBridgeHandler handler = new SonoffCameraBridgeHandler(bridge);
        var address = SonoffCameraBridgeHandler.class.getDeclaredField("cameraIPv4");
        address.setAccessible(true);
        address.set(handler, "192.168.10.8");
        Class<?> entryClass = Class.forName(SonoffCameraBridgeHandler.class.getName() + "$DiscoveredEndpoint");
        var constructor = entryClass.getDeclaredConstructor(String.class, java.net.URI.class);
        constructor.setAccessible(true);
        var cache = SonoffCameraBridgeHandler.class.getDeclaredField("discoveredEndpoint");
        cache.setAccessible(true);
        cache.set(handler, constructor.newInstance("192.168.10.8",
                java.net.URI.create("http://192.168.10.8/onvif/device_service")));
        Object client = newClient(handler, 0);
        assertNotNull(client);
        assertEquals(java.net.URI.create("http://192.168.10.8/onvif/device_service"), clientEndpoint(client));
        ((AutoCloseable) client).close();
        address.set(handler, null);
        assertNull(newClient(handler, 0));
    }
}
