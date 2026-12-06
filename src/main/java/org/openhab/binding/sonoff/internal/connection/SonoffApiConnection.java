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
package org.openhab.binding.sonoff.internal.connection;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.eclipse.jetty.client.BufferingResponseListener;
import org.eclipse.jetty.client.ContentResponse;
import org.eclipse.jetty.client.HttpClient;
import org.eclipse.jetty.client.Response;
import org.eclipse.jetty.client.Result;
import org.eclipse.jetty.client.StringRequestContent;
import org.openhab.binding.sonoff.internal.communication.SonoffCommandMessageEncryptionUtilities;
import org.openhab.binding.sonoff.internal.communication.SonoffCommandMessageUtilities;
import org.openhab.binding.sonoff.internal.dto.requests.ApiLoginRequest;
import org.openhab.binding.sonoff.internal.dto.requests.GeneralRequest;
import org.openhab.binding.sonoff.internal.dto.requests.ThingList;
import org.openhab.binding.sonoff.internal.dto.requests.Things;
import org.openhab.binding.sonoff.internal.dto.responses.WsServerResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * The {@link SonoffApiConnection} class is the Http Api Connection to the Ewelink Servers and uses the shared
 * httpClient
 *
 * @author David Murton - Initial contribution
 */
@NonNullByDefault
public class SonoffApiConnection {

    private final Logger logger = LoggerFactory.getLogger(SonoffApiConnection.class);
    private final Gson gson;
    private final HttpClient httpClient;
    private final SonoffApiConnectionListener listener;
    private final AtomicLong deviceRequestGeneration = new AtomicLong();

    private String apiKey = "";
    private String at = "";
    private String countryCode = "";
    private String region = "";
    private String baseUrl = "";
    private String dispUrl = "";
    private String email = "";
    private String password = "";
    private String webSocketServer = "";
    private String appId = "";
    private String appSecret = "";

    public SonoffApiConnection(SonoffApiConnectionListener listener, HttpClient httpClient) {
        this.gson = new Gson();
        this.httpClient = httpClient;
        this.httpClient.setResponseBufferSize(86400);
        this.listener = listener;
        this.countryCode = "+1";
        this.region = "us";
        this.dispUrl = "https://us-dispa.coolkit.cc/dispatch/app";
        this.baseUrl = "https://us-apia.coolkit.cc";
    }

    public void setCountryCode(String countryCode) {
        logger.debug("Api CountryCode changed to:{}", countryCode);
        this.countryCode = countryCode;
    }

    public void setEmail(String email) {
        this.email = email;
    }

    public void setPassword(String password) {
        this.password = password;
    }

    public void setRegion(String region) {
        this.region = region;
    }

    public void setAppId(String appId) {
        this.appId = appId;
    }

    public String getAppId() {
        return appId;
    }

    public void setAppSecret(String appSecret) {
        this.appSecret = appSecret;
    }

    public String getAppSecret() {
        return appSecret;
    }

    public String getApiKey() {
        return this.apiKey;
    }

    public String getAt() {
        return this.at;
    }

    public void login() {
        Boolean regionOk = updateLogin();
        if (regionOk) {
            return;
        } else {
            updateLogin();
        }
    }

    private Boolean updateLogin() {
        String url = this.baseUrl + "/v2/user/login";
        ApiLoginRequest request = new ApiLoginRequest(this.email, this.password, this.countryCode);
        logger.debug("Sending API login request");
        try {
            String authorization = "Sign "
                    + new SonoffCommandMessageEncryptionUtilities().getAuthMac(this.appSecret, gson.toJson(request));
            ContentResponse contentResponse = httpClient.newRequest(url)
                    .headers(headers -> headers.put("accept", "application/json"))
                    .headers(headers -> headers.put("Content-Type", "application/json"))
                    .headers(headers -> headers.put("X-CK-Appid", this.appId))
                    .headers(headers -> headers.put("X-CK-Nonce", SonoffCommandMessageUtilities.getNonce()))
                    .headers(headers -> headers.put("Authorization", authorization)).method("POST")
                    .body(new StringRequestContent("application/json", gson.toJson(request))).send();
            if (contentResponse != null) {
                logger.debug("API login response received");
                JsonObject loginResponse = gson.fromJson(contentResponse.getContentAsString(), JsonObject.class);
                if (loginResponse != null) {
                    JsonElement error = loginResponse.get("error");
                    // If the region isnt correct set the new regions and re-login
                    if (error != null) {
                        if (error.getAsInt() == 10004) {
                            this.region = loginResponse.getAsJsonObject("data").get("region").getAsString();
                            this.dispUrl = "https://" + this.region + "-dispa.coolkit.cc/dispatch/app";
                            this.baseUrl = "https://" + this.region + "-apia.coolkit.cc";
                            return false;
                            // if we get any other error then disconnnect
                        } else if (error.getAsInt() > 0) {
                            listener.apiConnected(false, "", "");
                            return true;
                            // otherwise process the login request
                        } else {
                            // set the tokens
                            this.at = loginResponse.getAsJsonObject("data").get("at").getAsString();
                            this.apiKey = loginResponse.getAsJsonObject("data").getAsJsonObject("user").get("apikey")
                                    .getAsString();
                            listener.apiConnected(true, this.apiKey, this.at);
                            return true;
                        }
                    }
                }
                listener.apiConnected(false, "", "");
                return true;
            } else {
                logger.error("Api Login Response returned empty");
                listener.apiConnected(false, "", "");
                return true;
            }
        } catch (Exception e) {
            logger.trace("Api Login Exception:{}, {}", e.getMessage(), e.getStackTrace());
            listener.apiConnected(false, "", "");
            return true;
        }
    }

    public String getWebsocketServer() {
        logger.debug("Attempt to get websocket server");
        GeneralRequest request = new GeneralRequest(this.appId);
        request.setAccept("ws");
        // WsServerResponse response = new WsServerResponse();
        logger.debug("Websocket URL Request:{}", gson.toJson(request));
        try {
            ContentResponse contentResponse = httpClient.newRequest(this.dispUrl)
                    .headers(headers -> headers.put("accept", "application/json"))
                    .headers(headers -> headers.put("Content-Type", "application/json; utf-8"))
                    .headers(headers -> headers.put("Authorization", "Bearer " + this.at)).method("POST")
                    .body(new StringRequestContent("application/json", gson.toJson(request))).send();
            logger.debug("Websocket URL Response:{}", contentResponse.getContentAsString());
            WsServerResponse response = gson.fromJson(contentResponse.getContentAsString(), WsServerResponse.class);
            if (response != null) {
                if (!response.getError().equals(0) || response.getError() == null) {
                    listener.apiConnected(false, "", "");
                    return "";
                } else {
                    this.webSocketServer = "wss://" + response.getDomain() + ":" + response.getPort() + "/api/ws";
                    return this.webSocketServer;
                }
            } else {
                logger.error("Api Websocket Server Response returned empty");
                return "";
            }
        } catch (Exception e) {
            listener.apiConnected(false, "", "");
            logger.trace("Api Exception:{}", e.getMessage());
            return "";
        }
    }

    public String createCache() throws IOException, InterruptedException, TimeoutException, ExecutionException {
        CompletableFuture<JsonObject> request = fetchAllHomes(deviceRequestGeneration.get());
        try {
            return gson.toJson(request.get(180, TimeUnit.SECONDS));
        } catch (InterruptedException | TimeoutException e) {
            request.cancel(true);
            throw e;
        }
    }

    public String getDeviceCache(String deviceid) throws InterruptedException, TimeoutException, ExecutionException {
        ThingList request = new ThingList();
        Things thing = new Things();
        thing.setItemType(1);
        thing.setId(deviceid);
        request.getThings().add(thing);
        String url = this.baseUrl + "/v2/device/thing";
        logger.debug("Api Get Device Request for id:{}", deviceid);
        ContentResponse response = httpClient.newRequest(url)
                .headers(headers -> headers.put("Content-Type", "application/json"))
                .headers(headers -> headers.put("X-CK-Appid", this.appId))
                .headers(headers -> headers.put("X-CK-Nonce", SonoffCommandMessageUtilities.getNonce()))
                .headers(headers -> headers.put("Authorization", "Bearer " + this.at))
                .body(new StringRequestContent("application/json", gson.toJson(request))).method("POST").send();
        return response.getContentAsString();
    }

    public void getDevices() {
        long generation = deviceRequestGeneration.get();
        fetchAllHomes(generation).whenComplete((response, failure) -> {
            if (generation != deviceRequestGeneration.get()) {
                return;
            }
            if (failure != null) {
                logger.warn("Unable to refresh cloud device list");
            } else {
                listener.apiMessage(response, generation);
            }
        });
    }

    public void invalidateDeviceRequests() {
        deviceRequestGeneration.incrementAndGet();
    }

    public boolean isDeviceRequestCurrent(long generation) {
        return generation == deviceRequestGeneration.get();
    }

    private CompletableFuture<JsonObject> getJson(String path, long generation) {
        CompletableFuture<JsonObject> result = new CompletableFuture<>();
        if (generation != deviceRequestGeneration.get()) {
            result.completeExceptionally(new IOException("Cloud request was cancelled"));
            return result;
        }
        httpClient.newRequest(baseUrl + path).headers(headers -> headers.put("Authorization", "Bearer " + at))
                .headers(headers -> headers.put("Content-Type", "application/json"))
                .headers(headers -> headers.put("X-CK-Appid", appId))
                .headers(headers -> headers.put("X-CK-Nonce", SonoffCommandMessageUtilities.getNonce()))
                .timeout(15, TimeUnit.SECONDS).method("GET").send(new BufferingResponseListener(8 * 1024 * 1024) {
                    @Override
                    public void onComplete(@Nullable Result response) {
                        if (generation != deviceRequestGeneration.get()) {
                            result.completeExceptionally(new IOException("Cloud request was cancelled"));
                            return;
                        }
                        if (response == null || response.isFailed() || response.getResponse().getStatus() != 200) {
                            result.completeExceptionally(new IOException("Cloud request failed"));
                            return;
                        }
                        try {
                            JsonObject body = gson.fromJson(new String(getContent(), StandardCharsets.UTF_8),
                                    JsonObject.class);
                            if (body == null || !body.has("error")) {
                                throw new IOException("Cloud request returned an error");
                            }
                            int error = body.get("error").getAsInt();
                            if (error != 0) {
                                if (path.startsWith("/v2/device/thing")) {
                                    JsonElement message = body.get("msg");
                                    processError(error,
                                            message != null && message.isJsonPrimitive() ? message.getAsString()
                                                    : "Cloud request failed");
                                }
                                throw new IOException("Cloud request returned an error");
                            }
                            result.complete(body);
                        } catch (RuntimeException | IOException e) {
                            result.completeExceptionally(e);
                        }
                    }
                });
        return result;
    }

    private CompletableFuture<JsonObject> fetchAllHomes(long generation) {
        return getJson("/v2/family", generation).handle((body, failure) -> {
            List<String> homes = new ArrayList<>();
            try {
                if (failure == null) {
                    for (JsonElement family : body.getAsJsonObject("data").getAsJsonArray("familyList")) {
                        try {
                            String id = family.getAsJsonObject().get("id").getAsString();
                            if (!id.isBlank() && !homes.contains(id)) {
                                homes.add(id);
                            }
                        } catch (RuntimeException e) {
                            logger.warn("Skipping malformed home entry");
                        }
                    }
                }
            } catch (RuntimeException e) {
                homes.clear();
            }
            if (homes.isEmpty()) {
                logger.debug("Family list unavailable or empty; fetching the active home");
                homes.add("");
            }
            return homes;
        }).thenCompose(homes -> {
            JsonArray things = new JsonArray();
            Set<String> seen = new HashSet<>();
            CompletableFuture<Boolean> chain = CompletableFuture.completedFuture(false);
            for (String home : homes) {
                chain = chain
                        .thenCompose(any -> fetchHomePage(home, -9999999, things, seen, new HashSet<>(), 0, generation)
                                .handle((success, failure) -> {
                                    if (failure != null) {
                                        logger.warn(
                                                "Could not retrieve all devices in one home; retaining available results");
                                        return any;
                                    }
                                    if (!success) {
                                        logger.warn(
                                                "Device list contained malformed entries; retaining available results");
                                    }
                                    return any || success;
                                }));
            }
            return chain.thenApply(any -> {
                if (!any && things.isEmpty()) {
                    throw new IllegalStateException("No home could be retrieved");
                }
                JsonObject data = new JsonObject();
                data.add("thingList", things);
                data.addProperty("total", things.size());
                JsonObject response = new JsonObject();
                response.addProperty("error", 0);
                response.add("data", data);
                return response;
            });
        });
    }

    private CompletableFuture<Boolean> fetchHomePage(String home, int index, JsonArray things, Set<String> seen,
            Set<Integer> cursors, int pages, long generation) {
        if (pages >= 1000 || !cursors.add(index)) {
            return CompletableFuture.failedFuture(new IOException("Cloud pagination did not advance"));
        }
        String path = "/v2/device/thing?num=30&beginIndex=" + index
                + (home.isEmpty() ? "" : "&familyid=" + URLEncoder.encode(home, StandardCharsets.UTF_8));
        return getJson(path, generation).thenCompose(response -> {
            JsonObject data = response.getAsJsonObject("data");
            JsonArray page = data.getAsJsonArray("thingList");
            boolean malformed = false;
            for (JsonElement element : page) {
                try {
                    JsonObject item = element.getAsJsonObject();
                    JsonObject itemData = item.getAsJsonObject("itemData");
                    JsonElement itemType = item.get("itemType");
                    if (itemData == null || itemType == null || !itemType.isJsonPrimitive()
                            || !itemType.getAsJsonPrimitive().isNumber()) {
                        throw new IllegalArgumentException("Malformed item");
                    }
                    JsonElement id = itemData.get("deviceid");
                    String key = id == null || id.isJsonNull() ? item.toString() : id.getAsString();
                    if (seen.add(key)) {
                        things.add(item);
                    }
                } catch (RuntimeException e) {
                    malformed = true;
                }
            }
            if (page.isEmpty()) {
                return CompletableFuture.completedFuture(true);
            }
            JsonElement cursor = page.get(page.size() - 1).getAsJsonObject().get("index");
            if (cursor == null || !cursor.isJsonPrimitive() || !cursor.getAsJsonPrimitive().isNumber()) {
                return CompletableFuture.failedFuture(new IOException("Cloud pagination cursor is invalid"));
            }
            int next;
            try {
                next = cursor.getAsBigDecimal().intValueExact();
            } catch (ArithmeticException | NumberFormatException e) {
                return CompletableFuture.failedFuture(new IOException("Cloud pagination cursor is invalid", e));
            }
            boolean pageComplete = !malformed;
            return fetchHomePage(home, next, things, seen, cursors, pages + 1, generation)
                    .thenApply(remainingComplete -> pageComplete && remainingComplete);
        });
    }

    public void getDevice(String deviceid) {
        long generation = deviceRequestGeneration.get();
        ThingList request = new ThingList();
        Things thing = new Things();
        thing.setItemType(1);
        thing.setId(deviceid);
        request.getThings().add(thing);
        String url = this.baseUrl + "/v2/device/thing";
        logger.debug("Api Get Device Request for id:{}", deviceid);
        httpClient.newRequest(url).headers(headers -> headers.put("Content-Type", "application/json"))
                .headers(headers -> headers.put("X-CK-Appid", this.appId))
                .headers(headers -> headers.put("X-CK-Nonce", SonoffCommandMessageUtilities.getNonce()))
                .headers(headers -> headers.put("Authorization", "Bearer " + this.at))
                .body(new StringRequestContent("application/json", gson.toJson(request))).method("POST")
                .send(new Response.Listener() {
                    @Override
                    public void onContent(@Nullable Response contentResponse, @Nullable ByteBuffer buffer) {
                        if (generation != deviceRequestGeneration.get()) {
                            return;
                        }
                        String response = StandardCharsets.UTF_8.decode(buffer).toString();
                        logger.debug("API device response received");
                        // ThingResponse response = gson.fromJson(string, ThingResponse.class);
                        JsonObject responseObject = gson.fromJson(response, JsonObject.class);
                        if (responseObject != null) {
                            Integer error = responseObject.get("error").getAsInt();
                            if (!error.equals(0)) {
                                processError(error, responseObject.get("msg").getAsString());
                            } else {
                                listener.apiMessage(responseObject, generation);
                            }
                        }
                    }
                });
    }

    private void processError(Integer code, String message) {
        String logError = "";
        switch (code) {
            case 401:
                logError = "You cannot use more than 1 instance of Ewelink at one time, please check the app or another binding is not logged into your account";
                break;
            case 0:
                logError = "This was a serious exception and should be reported to the binding developer";
                break;
            default:
                logError = "";
        }
        logger.error("Api threw an error code {} with message {}. Additional User information: {}", code, message,
                logError);
        listener.apiConnected(false, "", "");
    }
}
