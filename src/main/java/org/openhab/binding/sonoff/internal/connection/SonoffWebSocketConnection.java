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

import java.net.URI;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.eclipse.jetty.websocket.api.Callback;
import org.eclipse.jetty.websocket.api.Session;
import org.eclipse.jetty.websocket.api.annotations.OnWebSocketClose;
import org.eclipse.jetty.websocket.api.annotations.OnWebSocketError;
import org.eclipse.jetty.websocket.api.annotations.OnWebSocketMessage;
import org.eclipse.jetty.websocket.api.annotations.OnWebSocketOpen;
import org.eclipse.jetty.websocket.api.annotations.WebSocket;
import org.eclipse.jetty.websocket.client.WebSocketClient;
import org.openhab.binding.sonoff.internal.dto.requests.WebsocketRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.Gson;
import com.google.gson.JsonObject;

/**
 * The {@link SonoffWebSocketConnection} class is the websocket Connection to the Ewelink API to enable streaming data
 * and uses the shared websocketClient
 *
 * @author David Murton - Initial contribution
 */
@NonNullByDefault
@WebSocket
public class SonoffWebSocketConnection {

    private final Logger logger = LoggerFactory.getLogger(SonoffWebSocketConnection.class);
    private final WebSocketClient websocketClient;
    private final SonoffWebSocketConnectionListener listener;
    private final Gson gson;
    private String url = "";
    private String apiKey = "";
    private String at = "";
    private String appId = "";

    private volatile @Nullable Session session;
    private long connectionGeneration;
    private final Executor eventExecutor;
    private final ConcurrentLinkedQueue<Runnable> events = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean draining = new AtomicBoolean();

    public SonoffWebSocketConnection(SonoffWebSocketConnectionListener listener, WebSocketClient websocketClient) {
        this(listener, websocketClient, Runnable::run);
    }

    public SonoffWebSocketConnection(SonoffWebSocketConnectionListener listener, WebSocketClient websocketClient,
            Executor eventExecutor) {
        this.eventExecutor = eventExecutor;
        this.websocketClient = websocketClient;
        this.listener = listener;
        this.gson = new Gson();
    }

    public void executeEvent(Runnable action) {
        event(action);
    }

    private void event(Runnable action) {
        events.add(action);
        if (draining.compareAndSet(false, true)) {
            eventExecutor.execute(this::drain);
        }
    }

    private void drain() {
        try {
            Runnable action;
            while ((action = events.poll()) != null) {
                try {
                    action.run();
                } catch (RuntimeException e) {
                    logger.warn("WebSocket lifecycle event failed", e);
                }
            }
        } finally {
            draining.set(false);
            if (!events.isEmpty() && draining.compareAndSet(false, true)) {
                eventExecutor.execute(this::drain);
            }
        }
    }

    public void setUrl(String url) {
        this.url = url;
    }

    public void setApiKey(String apiKey) {
        this.apiKey = apiKey;
    }

    public void setAt(String at) {
        this.at = at;
    }

    public void setAppId(String appId) {
        this.appId = appId;
    }

    public void login() {
        WebsocketRequest request = new WebsocketRequest(this.appId, this.apiKey, this.at);
        sendMessage(gson.toJson(request));
    }

    public void start() {
        if (!url.equals("")) {
            try {
                URI uri = new URI(url);
                final long generation;
                synchronized (this) {
                    generation = ++connectionGeneration;
                }
                websocketClient.connect(new SessionEndpoint(generation), uri);
            } catch (Exception e) {
                logger.error("Websocket Login Exception:{}, {}", e.getMessage(), e.getStackTrace());
                listener.websocketConnected(false);
            }
        } else {
            logger.error("Unable to start websocket as the server address is not set");
            listener.websocketConnected(false);
        }
    }

    public void sendPing() {
        sendMessage("ping");
    }

    public void stop() {
        stopAsync(error -> {
        });
    }

    public void stopAsync(Consumer<@Nullable Throwable> complete) {
        synchronized (this) {
            connectionGeneration++;
        }
        event(() -> {
            try {
                Session oldSession = this.session;
                if (oldSession != null) {
                    oldSession.close();
                }
                this.session = null;
                complete.accept(null);
            } catch (Throwable error) {
                complete.accept(error);
            }
        });
    }

    public void sendMessage(String message) {
        logger.debug("Sending websocket message");
        Session session = this.session;
        if (session != null) {
            session.sendText(message, Callback.NOOP);
        } else {
            logger.error("WebSocket couldn't send the message as the session was null");
        }
    }

    @WebSocket
    public final class SessionEndpoint {
        private final long generation;

        SessionEndpoint(long generation) {
            this.generation = generation;
        }

        @OnWebSocketOpen
        public void onOpen(Session opened) {
            event(() -> {
                boolean accepted;
                synchronized (SonoffWebSocketConnection.this) {
                    accepted = generation == connectionGeneration;
                    if (accepted) {
                        session = opened;
                    }
                }
                if (accepted) {
                    listener.websocketConnected(true);
                } else {
                    opened.close();
                }
            });
        }

        @OnWebSocketMessage
        public void onMessage(Session source, String message) {
            event(() -> {
                if (isCurrentGeneration(generation)) {
                    onSessionMessage(source, message);
                }
            });
        }

        @OnWebSocketClose
        public void onClose(Session source, int statusCode, String reason) {
            event(() -> {
                if (isCurrentGeneration(generation)) {
                    onSessionClose(source, statusCode, reason);
                }
            });
        }

        @OnWebSocketError
        public void onError(Session source, Throwable cause) {
            event(() -> {
                if (isCurrentGeneration(generation)) {
                    onSessionError(source, cause);
                }
            });
        }
    }

    private synchronized boolean isCurrentGeneration(long generation) {
        return generation == connectionGeneration;
    }

    public Consumer<String> captureSender() {
        final Session captured = this.session;
        return payload -> {
            if (captured != null && captured == this.session) {
                captured.sendText(payload, Callback.NOOP);
            }
        };
    }

    @OnWebSocketOpen
    public void onConnect(Session session) {
        synchronized (this) {
            this.session = session;
        }
        logger.debug("WebSocket Socket successfully connected to {}", session.getRemoteSocketAddress());
        listener.websocketConnected(true);
    }

    @OnWebSocketMessage
    public void onSessionMessage(Session source, String message) {
        if (source == session) {
            onMessage(message);
        }
    }

    public void onMessage(String message) {
        if (message.contains("pong")) {
            logger.debug("Pong Response received");
            return;
        }

        if (message.contains("hbInterval")) {
            logger.debug("WebSocket login response received");
            JsonObject object = gson.fromJson(message, JsonObject.class);
            int errorCode = object.get("error").getAsNumber().intValue();
            if (errorCode == 0) {
                listener.webSocketLoggedIn(true);
            } else {
                logger.warn("WebSocket login failed with error code: {}", errorCode);
                listener.websocketConnected(false);
            }
            return;
        } else {
            logger.debug("WebSocket message received");
            listener.websocketMessage(message);
        }
    }

    @OnWebSocketClose
    public void onSessionClose(Session source, int statusCode, String reason) {
        synchronized (this) {
            if (source != session) {
                return;
            }
            session = null;
        }
        logClose(statusCode, reason);
        listener.websocketConnected(false);
    }

    public void onClose(int statusCode, String reason) {
        Session current = session;
        if (current != null) {
            onSessionClose(current, statusCode, reason);
        }
    }

    private void logClose(int statusCode, String reason) {
        if (statusCode == 1000) {
            logger.debug("Websocket successfully closed");
        } else {
            logger.debug("Websocket closed, status code: {}, reason: {}", statusCode, reason);
        }
    }

    @OnWebSocketError
    public void onSessionError(Session source, Throwable cause) {
        logger.debug("Websocket error", cause);
        onSessionClose(source, 0, "WebSocket error");
    }

    public void onError(Throwable cause) {
        Session current = session;
        if (current != null) {
            onSessionError(current, cause);
        }
    }
}
