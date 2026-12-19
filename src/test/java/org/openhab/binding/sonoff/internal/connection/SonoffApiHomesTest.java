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
package org.openhab.binding.sonoff.internal.connection;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import org.eclipse.jetty.client.BufferingResponseListener;
import org.eclipse.jetty.client.HttpClient;
import org.eclipse.jetty.client.Request;
import org.eclipse.jetty.client.Response;
import org.eclipse.jetty.client.Result;
import org.eclipse.jetty.io.Content;
import org.junit.jupiter.api.Test;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

class SonoffApiHomesTest {
    private static final String ONE = "{\"index\":1,\"itemType\":1,\"itemData\":{\"deviceid\":\"one\"}}";
    private static final String TWO = "{\"index\":2,\"itemType\":1,\"itemData\":{\"deviceid\":\"two\"}}";

    private static String page(String items, int total) {
        return "{\"error\":0,\"data\":{\"total\":" + total + ",\"thingList\":[" + items + "]}}";
    }

    private SonoffApiConnection connection(List<String> urls, Function<String, String> responses) {
        return connection(urls, responses, mock(SonoffApiConnectionListener.class));
    }

    private SonoffApiConnection connection(List<String> urls, Function<String, String> responses,
            SonoffApiConnectionListener listener) {
        HttpClient client = mock(HttpClient.class);
        when(client.newRequest(anyString())).thenAnswer(invocation -> {
            String url = invocation.getArgument(0);
            urls.add(url);
            Request request = mock(Request.class, RETURNS_SELF);
            doAnswer(send -> {
                BufferingResponseListener receiver = (BufferingResponseListener) send.getArgument(0);
                Response response = mock(Response.class);
                when(response.getStatus()).thenReturn(200);
                Result result = mock(Result.class);
                when(result.getResponse()).thenReturn(response);
                String body = responses.apply(url);
                receiver.onContent(response,
                        Content.Chunk.from(ByteBuffer.wrap(body.getBytes(StandardCharsets.UTF_8)), true), () -> {
                        });
                receiver.onComplete(result);
                return null;
            }).when(request).send(any(Response.CompleteListener.class));
            return request;
        });
        return new SonoffApiConnection(listener, client);
    }

    @Test
    void enumeratesHomesAndDeduplicatesDevices() throws Exception {
        List<String> urls = new ArrayList<>();
        SonoffApiConnection api = connection(urls, url -> {
            if (url.endsWith("/v2/family")) {
                return "{\"error\":0,\"data\":{\"familyList\":[{\"id\":\"a\"},{\"id\":\"b\"}]}}";
            }
            if (!url.contains("beginIndex=-9999999")) {
                return page("", 0);
            }
            return url.contains("familyid=a") ? page(ONE, 1) : page(ONE + "," + TWO, 2);
        });
        JsonObject result = JsonParser.parseString(api.createCache()).getAsJsonObject();
        assertEquals(2, result.getAsJsonObject("data").getAsJsonArray("thingList").size());
        assertTrue(urls.stream().anyMatch(url -> url.contains("familyid=a")));
        assertTrue(urls.stream().anyMatch(url -> url.contains("familyid=b")));
    }

    @Test
    void unavailableFamilyListFallsBackToActiveHome() throws Exception {
        List<String> urls = new ArrayList<>();
        SonoffApiConnection api = connection(urls, url -> url.endsWith("/v2/family") ? "{\"error\":1}"
                : (url.contains("beginIndex=-9999999") ? page(ONE, 1) : page("", 0)));
        JsonObject result = JsonParser.parseString(api.createCache()).getAsJsonObject();
        assertEquals(1, result.getAsJsonObject("data").getAsJsonArray("thingList").size());
        assertTrue(urls.stream().anyMatch(url -> url.contains("/v2/device/thing?") && !url.contains("familyid=")));
    }

    @Test
    void shortOverlappingPagesContinueUntilAllPagesAreRead() throws Exception {
        List<String> urls = new ArrayList<>();
        SonoffApiConnection api = connection(urls, url -> {
            if (url.endsWith("/v2/family")) {
                return "{\"error\":0,\"data\":{\"familyList\":[{\"id\":\"a\"}]}}";
            }
            if (url.contains("beginIndex=-9999999")) {
                return page(ONE, 3);
            }
            if (url.contains("beginIndex=1")) {
                return page("{\"index\":2,\"itemType\":1,\"itemData\":{\"deviceid\":\"one\"}}", 3);
            }
            return url.contains("beginIndex=2")
                    ? page("{\"index\":3,\"itemType\":1,\"itemData\":{\"deviceid\":\"two\"}}", 3)
                    : page("", 3);
        });
        JsonObject result = JsonParser.parseString(api.createCache()).getAsJsonObject();
        assertEquals(2, result.getAsJsonObject("data").getAsJsonArray("thingList").size());
        assertTrue(urls.stream().anyMatch(url -> url.contains("beginIndex=2")));
    }

    @Test
    void deviceListAuthenticationErrorDisconnectsAndDoesNotPublishEmptySuccess() {
        SonoffApiConnectionListener listener = mock(SonoffApiConnectionListener.class);
        SonoffApiConnection api = connection(new ArrayList<>(),
                url -> url.endsWith("/v2/family") ? "{\"error\":0,\"data\":{\"familyList\":[{\"id\":\"a\"}]}}"
                        : "{\"error\":401,\"msg\":\"unauthorized\"}",
                listener);
        api.getDevices();
        verify(listener).apiConnected(false, "", "");
        verify(listener, never()).apiMessage(any());
        verify(listener, never()).apiMessage(any(), anyLong());
    }

    @Test
    void malformedItemDoesNotDiscardOtherValidDevices() throws Exception {
        SonoffApiConnection api = connection(new ArrayList<>(),
                url -> url.endsWith("/v2/family") ? "{\"error\":0,\"data\":{\"familyList\":[{\"id\":\"a\"}]}}"
                        : page(ONE + ",null", 2));
        JsonObject result = JsonParser.parseString(api.createCache()).getAsJsonObject();
        assertEquals(1, result.getAsJsonObject("data").getAsJsonArray("thingList").size());
    }

    @Test
    void malformedMiddleItemDoesNotPreventLaterPages() throws Exception {
        List<String> urls = new ArrayList<>();
        SonoffApiConnection api = connection(urls, url -> {
            if (url.endsWith("/v2/family")) {
                return "{\"error\":0,\"data\":{\"familyList\":[{\"id\":\"a\"}]}}";
            }
            if (url.contains("beginIndex=-9999999")) {
                return page("null," + ONE, 3);
            }
            return url.contains("beginIndex=1") ? page(TWO, 3) : page("", 3);
        });
        JsonObject result = JsonParser.parseString(api.createCache()).getAsJsonObject();
        assertEquals(2, result.getAsJsonObject("data").getAsJsonArray("thingList").size());
        assertTrue(urls.stream().anyMatch(url -> url.contains("beginIndex=1")));
    }

    @Test
    void invalidCursorPreservesPreviouslyReadDevices() throws Exception {
        SonoffApiConnection api = connection(new ArrayList<>(), url -> {
            if (url.endsWith("/v2/family")) {
                return "{\"error\":0,\"data\":{\"familyList\":[{\"id\":\"a\"}]}}";
            }
            return page(ONE + ",{\"itemType\":1,\"itemData\":{\"deviceid\":\"two\"}}", 2);
        });
        JsonObject result = JsonParser.parseString(api.createCache()).getAsJsonObject();
        assertEquals(2, result.getAsJsonObject("data").getAsJsonArray("thingList").size());
    }

    @Test
    void invalidatedDeviceResponseCannotDisconnectNewSessionOrPublishState() throws Exception {
        HttpClient client = mock(HttpClient.class);
        SonoffApiConnectionListener listener = mock(SonoffApiConnectionListener.class);
        List<BufferingResponseListener> held = new ArrayList<>();
        when(client.newRequest(anyString())).thenAnswer(invocation -> {
            String url = invocation.getArgument(0);
            Request request = mock(Request.class, RETURNS_SELF);
            doAnswer(send -> {
                BufferingResponseListener receiver = (BufferingResponseListener) send.getArgument(0);
                if (!url.endsWith("/v2/family")) {
                    held.add(receiver);
                } else {
                    complete(receiver, "{\"error\":0,\"data\":{\"familyList\":[{\"id\":\"a\"}]}}");
                }
                return null;
            }).when(request).send(any(Response.CompleteListener.class));
            return request;
        });
        SonoffApiConnection api = new SonoffApiConnection(listener, client);
        api.getDevices();
        assertEquals(1, held.size());
        api.invalidateDeviceRequests();
        complete(held.get(0), "{\"error\":401,\"msg\":\"expired\"}");
        verify(listener, never()).apiConnected(anyBoolean(), anyString(), anyString());
        verify(listener, never()).apiMessage(any(), anyLong());
    }

    private static void complete(BufferingResponseListener receiver, String body) throws Exception {
        Response response = mock(Response.class);
        when(response.getStatus()).thenReturn(200);
        Result result = mock(Result.class);
        when(result.getResponse()).thenReturn(response);
        receiver.onContent(response, Content.Chunk.from(ByteBuffer.wrap(body.getBytes(StandardCharsets.UTF_8)), true),
                () -> {
                });
        receiver.onComplete(result);
    }
}
