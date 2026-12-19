package net.teamfruit.eewbot.gateway;

import com.fasterxml.jackson.core.JacksonException;
import com.github.benmanes.caffeine.cache.Ticker;
import com.google.gson.JsonElement;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.JsonSyntaxException;
import net.teamfruit.eewbot.Codecs;
import net.teamfruit.eewbot.Log;
import net.teamfruit.eewbot.entity.dmdata.DmdataEEWUpdate;
import net.teamfruit.eewbot.entity.dmdata.api.DmdataContract;
import net.teamfruit.eewbot.entity.dmdata.api.DmdataError;
import net.teamfruit.eewbot.entity.dmdata.api.DmdataSocketList;
import net.teamfruit.eewbot.entity.dmdata.api.DmdataSocketStart;
import net.teamfruit.eewbot.entity.dmdata.ws.*;
import net.teamfruit.eewbot.entity.jma.JMAStatus;
import net.teamfruit.eewbot.entity.jma.telegram.AbstractEEW;
import net.teamfruit.eewbot.entity.jma.telegram.EEW;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.jetbrains.annotations.Nullable;
import org.slf4j.MDC;

import java.io.IOException;
import java.net.URI;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

public class DmdataGateway implements Gateway<DmdataEEWUpdate> {

    public static final String WS_BASE = "wss://ws.api.dmdata.jp/v2/websocket";
    public static final String WS_BASE_TOKYO = "wss://ws-tokyo.api.dmdata.jp/v2/websocket";
    public static final String WS_BASE_OSAKA = "wss://ws-osaka.api.dmdata.jp/v2/websocket";
    private static final Duration HANDSHAKE_TIMEOUT = Duration.ofSeconds(10);

    private final java.net.http.HttpClient httpClient;
    private final DmdataAPI dmdataAPI;
    private final String appName;
    private final boolean multiConnect;
    private final Listener listener;
    private final ScheduledExecutorService reconnectScheduler;
    private final String wsBaseTest;

    private volatile boolean closed;
    private final AtomicBoolean initializing = new AtomicBoolean();
    private final Object connectionLock = new Object();

    private volatile WebSocketConnection webSocket1;
    private volatile WebSocketConnection webSocket2;

    private final EewTelegramSequencer sequencer;
    private final InFlightTelegramClaims<DmdataWSData> inFlightTelegrams;

    @FunctionalInterface
    public interface Listener {
        void onNewData(DmdataEEWUpdate update);
    }

    public DmdataGateway(java.net.http.HttpClient httpClient, DmdataAPI api, long appId, boolean multiConnect, Listener listener, ScheduledExecutorService reconnectScheduler, String wsBaseTest) {
        this(httpClient, api, appId, multiConnect, listener, reconnectScheduler, wsBaseTest, Ticker.systemTicker());
    }

    DmdataGateway(java.net.http.HttpClient httpClient, DmdataAPI api, long appId, boolean multiConnect, Listener listener, ScheduledExecutorService reconnectScheduler, String wsBaseTest, Ticker ticker) {
        this.httpClient = httpClient;
        this.dmdataAPI = api;
        this.appName = "eewbot" + "-" + encodeAppId(appId);
        this.multiConnect = multiConnect;
        this.listener = listener;
        this.reconnectScheduler = reconnectScheduler;
        this.wsBaseTest = wsBaseTest != null ? wsBaseTest : "";
        this.sequencer = new EewTelegramSequencer(ticker);
        this.inFlightTelegrams = new InFlightTelegramClaims<>(this.sequencer::isCommittedTelegramId);
    }

    // Ordering, duplicate suppression and numbering live in the sequencer; the listener only
    // enqueues delivery, so Discord I/O remains asynchronous.
    void processEEW(@Nullable String telegramId, EEW eew, Supplier<String> xml) {
        if (this.closed)
            return;
        this.sequencer.accept(telegramId, eew, xml, this::onNewData);
    }

    @Override
    public void onNewData(DmdataEEWUpdate data) {
        if (this.closed)
            return;
        this.listener.onNewData(data);
    }

    public void close() {
        synchronized (this.connectionLock) {
            this.closed = true;
            cancelPendingReconnect(this.webSocket1);
            cancelPendingReconnect(this.webSocket2);
            closeWebSocketConnection(this.webSocket1);
            closeWebSocketConnection(this.webSocket2);
        }
    }

    private void cancelPendingReconnect(WebSocketConnection connection) {
        if (connection != null && connection.pendingReconnect != null) {
            connection.pendingReconnect.cancel(false);
        }
    }

    private void closeWebSocketConnection(WebSocketConnection connection) {
        if (connection != null && connection.getWebSocket() != null) {
            try {
                connection.getWebSocket().sendClose(WebSocket.NORMAL_CLOSURE, "shutdown");
            } catch (Exception e) {
                Log.logger.debug("Error closing WebSocket: {}", e.getMessage());
            }
        }
    }

    public WebSocketConnection getWebSocket1() {
        return this.webSocket1;
    }

    public WebSocketConnection getWebSocket2() {
        return this.webSocket2;
    }

    public boolean needsInitialization() {
        return !this.closed && !this.initializing.get()
                && (this.webSocket1 == null || this.multiConnect && this.webSocket2 == null);
    }

    private String encodeAppId(long appId) {
        byte[] bytes = ByteBuffer.allocate(Long.BYTES).putLong(appId).array();
        return Base64.getEncoder().encodeToString(bytes);
    }

    private String getWebSocketName(int index) {
        return this.appName + "-" + index;
    }

    @Override
    public void run() {
        if (!needsInitialization() || !this.initializing.compareAndSet(false, true))
            return;
        try {
            Thread.currentThread().setName("eewbot-dmdata-thread");
            if (this.closed)
                return;

            if (StringUtils.isEmpty(this.wsBaseTest)) {
                DmdataContract contract = this.dmdataAPI.contract();
                if (this.closed)
                    return;
                Log.logger.info(contract.toString());

                boolean hasForecastContract = contract.getItems().stream().anyMatch(item -> item.getClassification().equals("eew.forecast"));
                boolean hasWarningContract = contract.getItems().stream().anyMatch(item -> item.getClassification().equals("eew.warning"));

                if (!hasForecastContract && !hasWarningContract) {
                    Log.logger.error("DMDATA contract does not have eew.forecast or eew.warning");
                    onError(new EEWGatewayException("DMDATA contract does not have eew.forecast or eew.warning"));
                    return;
                }

                DmdataSocketList socketList = this.dmdataAPI.openSocketList();
                Log.logger.info(socketList.toString());
                if (this.multiConnect) {
                    initializeWebSocket(1, WS_BASE_TOKYO, hasForecastContract, socketList);
                    initializeWebSocket(2, WS_BASE_OSAKA, hasForecastContract, socketList);
                } else {
                    initializeWebSocket(1, WS_BASE, hasForecastContract, socketList);
                }
            } else {
                Log.logger.info("DMDATA WebSocket test mode");
                initializeWebSocket(1, this.wsBaseTest, true, null);
                if (this.multiConnect)
                    initializeWebSocket(2, this.wsBaseTest, true, null);
            }
        } catch (EEWGatewayException e) {
            onError(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            onError(new EEWGatewayException("DMDATA initialization interrupted", e));
        } catch (IOException | RuntimeException e) {
            onError(new EEWGatewayException("Failed to connect to DMDATA", e));
        } finally {
            this.initializing.set(false);
        }
    }

    private void initializeWebSocket(int index, String base, boolean forecast, @Nullable DmdataSocketList socketList) {
        if (this.closed || Thread.currentThread().isInterrupted()
                || (index == 1 ? this.webSocket1 : this.webSocket2) != null)
            return;
        String name = getWebSocketName(index);
        try {
            if (socketList != null)
                closeWebSocketIfExist(socketList, name);
            if (!this.closed)
                installConnection(null, connectWebSocket(base, name, forecast), index == 2);
        } catch (EEWGatewayException | RuntimeException e) {
            if (!this.closed)
                onError(new EEWGatewayException("Failed to initialize DMDATA WebSocket " + index + "; retrying at the next liveness check", e));
        }
    }

    private void installConnection(@Nullable WebSocketConnection previous, WebSocketConnection next, boolean second) {
        synchronized (this.connectionLock) {
            if (this.closed || (second ? this.webSocket2 : this.webSocket1) != previous) {
                next.state.replaced();
                cancelPendingReconnect(next);
                closeWebSocketConnection(next);
                return;
            }
            if (previous != null) {
                previous.state.replaced();
                cancelPendingReconnect(previous);
            }
            if (second)
                this.webSocket2 = next;
            else
                this.webSocket1 = next;
        }
    }

    private WebSocketConnection connectWebSocket(String wsBaseURI, String connectionName, boolean hasForecastContract) throws EEWGatewayException {
        List<String> types = new ArrayList<>();
        if (hasForecastContract) {
            types.add("VXSE45");
        } else {
            types.add("VXSE43");
        }

        if (StringUtils.isEmpty(this.wsBaseTest)) {
            DmdataSocketStart.Response socketStart;
            try {
                socketStart = this.dmdataAPI.socketStart(new DmdataSocketStart.Request.Builder()
                        .setAppName(connectionName)
                        .setClassifications(Collections.singletonList(hasForecastContract ? "eew.forecast" : "eew.warning"))
                        .setTypes(types)
                        .setTest("no")
                        .setFormatMode("raw")
                        .build());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new EEWGatewayException(e);
            } catch (IOException e) {
                throw new EEWGatewayException(e);
            }
            Log.logger.info(socketStart.toString());
            if (this.closed)
                throw new EEWGatewayException("DMDATA gateway is closed");

            return openWebSocket(connectionName, wsBaseURI, hasForecastContract, URI.create(wsBaseURI + "?ticket=" + socketStart.getTicket()));
        } else {
            return openWebSocket(connectionName, wsBaseURI, hasForecastContract, URI.create(wsBaseURI));
        }
    }

    private WebSocketConnection openWebSocket(String connectionName, String wsBaseURI, boolean hasForecastContract, URI uri) {
        WebSocketConnection connection = new WebSocketConnection(connectionName, wsBaseURI, hasForecastContract);
        WebSocket.Builder builder = this.httpClient.newWebSocketBuilder();
        // A handshake that never completes would leave the slot occupied with no retry signal.
        builder.connectTimeout(HANDSHAKE_TIMEOUT);
        CompletableFuture<WebSocket> future = builder.buildAsync(uri, connection.getListener());
        future.whenComplete((ws, ex) -> {
            MDC.put("gateway", "dmdata");
            MDC.put("gateway.connection", connectionName);
            try {
                if (ex != null) {
                    Log.logger.error("DMDATA WebSocket {}: handshake failed", connectionName, ex);
                    onError(new EEWGatewayException("WebSocket handshake failed", ex));
                    connection.state.handshakeFailed();
                } else {
                    connection.setWebSocket(ws);
                }
            } finally {
                MDC.clear();
            }
        });
        return connection;
    }

    /**
     * Replaces a disconnected or failed connection. Only one caller can win the transition into
     * RECONNECTING, so the delayed reconnect task and the liveness checker never run concurrently
     * for the same connection.
     */
    public void reconnectWebSocket(WebSocketConnection listener) throws EEWGatewayException {
        if (this.closed || !listener.state.beginReconnect())
            return;
        String connectionName = listener.getConnectionName();
        try {
            Log.logger.info("DMDATA WebSocket reconnecting");
            if (StringUtils.isEmpty(this.wsBaseTest)) {
                closeWebSocketIfExist(this.dmdataAPI.openSocketList(), connectionName);
            }
            if (this.closed || listener.isReplaced())
                return;
            WebSocketConnection next = connectWebSocket(listener.getWsBaseURI(), connectionName, listener.hasForecastContract());
            installConnection(listener, next, connectionName.endsWith("-2"));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EEWGatewayException("DMDATA reconnect interrupted", e);
        } catch (IOException e) {
            throw new EEWGatewayException("Failed to reconnect to DMDATA", e);
        } finally {
            // However the attempt ended (checked, unchecked or early return), a connection that
            // was not replaced goes back to FAILED so the liveness checker retries it.
            listener.state.reconnectFailed();
        }
    }

    private void closeWebSocketIfExist(DmdataSocketList socketList, String connectionName) throws EEWGatewayException {
        try {
            for (DmdataSocketList.Item item : socketList.getItems()) {
                if (Strings.CS.equals(item.getAppName(), connectionName)) {
                    Log.logger.info("DMDATA Socket closing: {}", item.getId());
                    DmdataError closeError = this.dmdataAPI.socketClose(String.valueOf(item.getId()));
                    if (closeError != null) {
                        if (closeError.getError().getCode() == 404) {
                            Log.logger.info("DMDATA Socket already closed: {}", item.getId());
                        } else {
                            throw new DmdataGatewayException(closeError);
                        }
                    } else {
                        Log.logger.info("DMDATA Socket closed: {}", item.getId());
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EEWGatewayException("DMDATA socket close interrupted", e);
        } catch (IOException e) {
            throw new EEWGatewayException("Failed to close DMDATA Socket", e);
        }
    }

    public void reconnectDeadWebSocketsBasedOnDmData() throws EEWGatewayException {
        WebSocketConnection first = this.webSocket1;
        WebSocketConnection second = this.webSocket2;
        if (this.closed || first == null && second == null)
            return;
        try {
            DmdataSocketList socketList = this.dmdataAPI.openSocketList();
            if (first != null && !first.isReplaced() && isWebSocketDead(socketList, 1)) {
                Log.logger.warn("DMDATA WebSocket 1 is dead, reconnecting...");
                first.closeAsDead();
            }
            if (this.multiConnect && second != null && !second.isReplaced() && isWebSocketDead(socketList, 2)) {
                Log.logger.warn("DMDATA WebSocket 2 is dead, reconnecting...");
                second.closeAsDead();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EEWGatewayException("DMDATA dead socket check interrupted", e);
        } catch (IOException e) {
            throw new EEWGatewayException("Failed to reconnect to DMDATA", e);
        }
    }

    private boolean isWebSocketDead(DmdataSocketList socketList, int index) {
        return socketList.getItems().stream()
                .map(DmdataSocketList.Item::getAppName)
                .noneMatch(appName -> Strings.CS.equals(appName, getWebSocketName(index)));
    }

    public class WebSocketConnection {

        private final String connectionName;
        private final String wsBaseURI;
        private final boolean hasForecastContract;

        private volatile WebSocket webSocket;

        final DmdataConnectionState state = new DmdataConnectionState();
        volatile ScheduledFuture<?> pendingReconnect;

        public WebSocketConnection(String connectionName, String wsBaseURI, boolean hasForecastContract) {
            this.connectionName = connectionName;
            this.wsBaseURI = wsBaseURI;
            this.hasForecastContract = hasForecastContract;
        }

        public String getConnectionName() {
            return this.connectionName;
        }

        public String getWsBaseURI() {
            return this.wsBaseURI;
        }

        public boolean hasForecastContract() {
            return this.hasForecastContract;
        }

        public @Nullable WebSocket getWebSocket() {
            return this.webSocket;
        }

        public void setWebSocket(WebSocket webSocket) {
            synchronized (DmdataGateway.this.connectionLock) {
                if (DmdataGateway.this.closed || isReplaced()) {
                    try {
                        webSocket.sendClose(WebSocket.NORMAL_CLOSURE, "shutdown");
                    } catch (Exception e) {
                        Log.logger.debug("Error closing late WebSocket: {}", e.getMessage());
                    }
                    return;
                }
                this.webSocket = webSocket;
                // A handshake finishing after a disconnect was already observed keeps that state.
                this.state.opened();
            }
        }

        /** True while the connection waits for the liveness checker to retry it. */
        public boolean isReconnectFailed() {
            return this.state.is(DmdataConnectionState.State.FAILED);
        }

        public boolean isReplaced() {
            return this.state.is(DmdataConnectionState.State.REPLACED);
        }

        /** The server no longer lists this socket: close it and make sure a reconnect follows. */
        void closeAsDead() {
            WebSocket socket = this.webSocket;
            if (socket == null)
                return;
            // Closing an already-closed socket produces no onClose callback, so drive the
            // transition directly instead of waiting for a signal that will never come.
            if (socket.isOutputClosed()) {
                disconnected();
                return;
            }
            socket.sendClose(1011, "Socket remains, but is not recognized by the server");
        }

        private void disconnected() {
            if (DmdataGateway.this.closed || !this.state.scheduleReconnect())
                return;
            try {
                this.pendingReconnect = DmdataGateway.this.reconnectScheduler.schedule(() -> {
                    MDC.put("gateway", "dmdata");
                    MDC.put("gateway.connection", this.connectionName);
                    MDC.put("gateway.task", "reconnect");
                    try {
                        reconnectWebSocket(this);
                    } catch (EEWGatewayException e) {
                        DmdataGateway.this.onError(e);
                    } catch (RuntimeException e) {
                        DmdataGateway.this.onError(new EEWGatewayException("Unexpected failure while reconnecting to DMDATA", e));
                    } finally {
                        MDC.clear();
                    }
                }, 3, TimeUnit.SECONDS);
            } catch (RejectedExecutionException e) {
                // Shutting down; hand the connection back so it is not stranded as "scheduled".
                this.state.scheduleFailed();
                Log.logger.debug("Reconnect scheduling skipped (executor shut down)");
            }
        }

        public WebSocketListener getListener() {
            return new WebSocketListener();
        }

        public class WebSocketListener implements WebSocket.Listener {

            @Override
            public void onOpen(WebSocket webSocket) {
                MDC.put("gateway", "dmdata");
                MDC.put("gateway.connection", WebSocketConnection.this.connectionName);
                try {
                    if (DmdataGateway.this.closed) {
                        webSocket.sendClose(WebSocket.NORMAL_CLOSURE, "shutdown");
                        return;
                    }
                    Log.logger.info("DMDATA WebSocket opened: {}", WebSocketConnection.this.connectionName);
                    WebSocket.Listener.super.onOpen(webSocket);
                } finally {
                    MDC.clear();
                }
            }

            private final StringBuilder buffer = new StringBuilder();

            @Override
            public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                if (!last) {
                    this.buffer.append(data);
                    return WebSocket.Listener.super.onText(webSocket, data, false);
                }

                String dataString;
                if (this.buffer.length() <= 0) {
                    dataString = data.toString();
                } else {
                    this.buffer.append(data);
                    dataString = this.buffer.toString();
                    this.buffer.setLength(0);
                }

                MDC.put("gateway", "dmdata");
                MDC.put("gateway.connection", WebSocketConnection.this.connectionName);
                try {
                    // Tokenize once: the DATA body (Base64 telegram) is by far the largest part of the frame.
                    JsonElement json = JsonParser.parseString(dataString);
                    DmdataWSMessage.Type type = messageType(json);
                    if (type == null) {
                        Log.logger.warn("DMDATA WebSocket {}: unknown message type: {}", WebSocketConnection.this.connectionName, dataString);
                        return WebSocket.Listener.super.onText(webSocket, data, true);
                    }
                    switch (type) {
                        case START:
                            DmdataWSStart wsStart = Codecs.GSON.fromJson(json, DmdataWSStart.class);
                            Log.logger.info("DMDATA WebSocket {}: start: {}", WebSocketConnection.this.connectionName, wsStart);
                            break;
                        case PING:
                            DmdataWSPing wsPing = Codecs.GSON.fromJson(json, DmdataWSPing.class);
                            Log.logger.trace("DMDATA WebSocket {}: ping: {}", WebSocketConnection.this.connectionName, wsPing.getPingId());

                            DmdataWSPong wsPong = new DmdataWSPong(wsPing.getPingId());
                            webSocket.sendText(Codecs.GSON.toJson(wsPong), true);
                            Log.logger.trace("DMDATA WebSocket {}: pong: {}", WebSocketConnection.this.connectionName, wsPong.getPingId());
                            break;
                        case DATA:
                            DmdataWSData wsData = Codecs.GSON.fromJson(json, DmdataWSData.class);
                            receiveData(wsData);
                            break;
                        case ERROR:
                            DmdataWSError wsError = Codecs.GSON.fromJson(json, DmdataWSError.class);
                            Log.logger.error("DMDATA WebSocket {}: error message: {}", WebSocketConnection.this.connectionName, wsError);
                            break;
                    }
                } catch (JsonParseException | JacksonException e) {
                    Log.logger.error("DMDATA WebSocket {}: failed to parse message: {}", WebSocketConnection.this.connectionName, dataString, e);
                } catch (IOException e) {
                    Log.logger.error("DMDATA WebSocket {}: failed to decompress message: {}", WebSocketConnection.this.connectionName, dataString, e);
                } catch (RuntimeException e) {
                    Log.logger.error("DMDATA WebSocket {}: failed to process message", WebSocketConnection.this.connectionName, e);
                } finally {
                    MDC.clear();
                }
                return WebSocket.Listener.super.onText(webSocket, data, true);
            }

            /** Reads {@code type} from the parsed frame; a frame that is not a JSON object is a parse error, as with Gson binding. */
            private static @Nullable DmdataWSMessage.Type messageType(JsonElement json) {
                if (!json.isJsonObject())
                    throw new JsonSyntaxException("Expected a JSON object but was " + json);
                JsonElement type = json.getAsJsonObject().get("type");
                if (type == null || !type.isJsonPrimitive() || !type.getAsJsonPrimitive().isString())
                    return null;
                return DmdataWSMessage.Type.fromWire(type.getAsString());
            }

            /**
             * Claims the ID before decoding so the copy from the other socket is not decoded in parallel;
             * that copy is parked and taken over here if this one ends without committing.
             * processEEW still deduplicates atomically (e.g. blank IDs).
             */
            private void receiveData(DmdataWSData wsData) throws IOException {
                if (!DmdataGateway.this.inFlightTelegrams.tryClaim(wsData.getId(), wsData)) {
                    Log.logger.debug("DMDATA WebSocket {}: duplicate telegram ID: {}", WebSocketConnection.this.connectionName, wsData.getId());
                    return;
                }
                try {
                    handleData(wsData);
                } finally {
                    // Runs on failure too, so the other socket's copy survives this one's failure.
                    DmdataWSData parked = DmdataGateway.this.inFlightTelegrams.release(wsData.getId());
                    if (parked != null)
                        takeOver(parked);
                }
            }

            private void takeOver(DmdataWSData parked) {
                Log.logger.info("DMDATA WebSocket {}: taking over uncommitted telegram from the other connection: {}",
                        WebSocketConnection.this.connectionName, parked.getId());
                try {
                    receiveData(parked);
                } catch (IOException | RuntimeException e) {
                    // The original frame text is not kept; the message carries the ID and type.
                    Log.logger.error("DMDATA WebSocket {}: failed to process taken-over telegram: {}",
                            WebSocketConnection.this.connectionName, parked.getId(), e);
                }
            }

            private void handleData(DmdataWSData wsData) throws IOException {
                String connectionName = WebSocketConnection.this.connectionName;
                if (!"2.0".equals(wsData.getVersion())) {
                    Log.logger.warn("DMDATA WebSocket {}: data version is not 2.0, may not be compatible", connectionName);
                }

                byte[] body = DmdataTelegramDecoder.decodeBody(wsData);
                String telegramType = wsData.getHead().getType();
                AbstractEEW eew = DmdataTelegramDecoder.parse(telegramType, body);
                if (eew == null) {
                    Log.logger.warn("DMDATA WebSocket {}: unknown telegram type: id={}, type={}", connectionName, wsData.getId(), telegramType);
                    if (Log.logger.isDebugEnabled()) {
                        Log.logger.debug("DMDATA WebSocket {}: data: {}", connectionName, wsData);
                        Log.logger.debug("DMDATA WebSocket {}: data body: {}", connectionName, new String(body, java.nio.charset.StandardCharsets.UTF_8));
                    }
                    return;
                }
                boolean isTest = wsData.getHead().isTest() || eew.getStatus() != JMAStatus.通常;
                MDC.put("event.id", eew.getEventId());
                MDC.put("event.type", "eew");

                // Enqueue delivery first. INFO carries only identifying fields: the console appender is
                // synchronous and still delays the next frame. Full content goes to DEBUG.
                try {
                    if (!isTest) {
                        processEEW(wsData.getId(), eew, eew::getRawData);
                    }
                } finally {
                    // Head fields only: body-derived flags could throw here for unusual (e.g. test) telegrams.
                    Log.logger.info("DMDATA WebSocket {}: {}: id={}, type={}, eventId={}, serial={}, infoType={}",
                            connectionName, isTest ? "test EEW" : "EEW", wsData.getId(), telegramType,
                            eew.getEventId(), eew.getSerial(), eew.getInfoType());
                    if (Log.logger.isDebugEnabled()) {
                        Log.logger.debug("DMDATA WebSocket {}: data: {}", connectionName, wsData);
                        Log.logger.debug("DMDATA WebSocket {}: EEW: {}", connectionName, eew);
                        Log.logger.debug("DMDATA WebSocket {}: data body: {}", connectionName, eew.getRawData());
                    }
                }
            }

            @Override
            public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                MDC.put("gateway", "dmdata");
                MDC.put("gateway.connection", WebSocketConnection.this.connectionName);
                try {
                    Log.logger.info("DMDATA WebSocket {}: closed: {} {}", WebSocketConnection.this.connectionName, statusCode, reason);
                    onDisconnected();
                } finally {
                    MDC.clear();
                }
                return null;
            }

            @Override
            public void onError(WebSocket webSocket, Throwable error) {
                MDC.put("gateway", "dmdata");
                MDC.put("gateway.connection", WebSocketConnection.this.connectionName);
                try {
                    Log.logger.error("DMDATA WebSocket {}: error", WebSocketConnection.this.connectionName, error);
                    DmdataGateway.this.onError(new EEWGatewayException("DMDATA WebSocket error", error));
                    if (webSocket.isOutputClosed() || webSocket.isInputClosed()) {
                        onDisconnected();
                    }
                } finally {
                    MDC.clear();
                }
            }

            private void onDisconnected() {
                WebSocketConnection.this.disconnected();
            }
        }
    }
}
