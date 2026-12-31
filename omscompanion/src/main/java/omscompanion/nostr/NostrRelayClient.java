package omscompanion.nostr;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.LongFunction;
import java.util.logging.Level;
import java.util.logging.Logger;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

public class NostrRelayClient implements WebSocket.Listener {
	private static final Logger logger = Logger.getLogger(NostrRelayClient.class.getName());
	private static final ObjectMapper MAPPER = new ObjectMapper();

	private final String relayUrl;
	private final BiFunction<URI, WebSocket.Listener, CompletableFuture<WebSocket>> connector;
	private final LongFunction<Executor> retryExecutor;
	private final BiConsumer<NostrEvent, String> eventConsumer;
	private final Runnable onConnectCallback;
	private final Runnable onDisconnectCallback;

	private volatile WebSocket webSocket;
	private CompletableFuture<WebSocket> connectingFuture;
	private CompletableFuture<Void> reconnectTask;
	private int reconnectAttempts;
	private final StringBuilder messageBuffer = new StringBuilder();
	private final AtomicBoolean connected = new AtomicBoolean(false);
	private final AtomicBoolean closing = new AtomicBoolean(false);
	private final Map<String, String> activeSubscriptions = new ConcurrentHashMap<>();
    private final java.util.Set<String> managementSubscriptions = ConcurrentHashMap.newKeySet();

	public NostrRelayClient(String relayUrl, HttpClient httpClient, BiConsumer<NostrEvent, String> eventConsumer,
			Runnable onConnectCallback, Runnable onDisconnectCallback) {
		this(relayUrl, (uri, listener) -> httpClient.newWebSocketBuilder()
				.connectTimeout(Duration.ofSeconds(10)).buildAsync(uri, listener), eventConsumer,
				onConnectCallback, onDisconnectCallback, delay -> CompletableFuture.delayedExecutor(delay, TimeUnit.SECONDS));
	}

	NostrRelayClient(String relayUrl, BiFunction<URI, WebSocket.Listener, CompletableFuture<WebSocket>> connector,
			BiConsumer<NostrEvent, String> eventConsumer, Runnable onConnectCallback, Runnable onDisconnectCallback,
			LongFunction<Executor> retryExecutor) {
		this.relayUrl = relayUrl;
		this.connector = connector;
		this.retryExecutor = retryExecutor;
		this.eventConsumer = eventConsumer;
		this.onConnectCallback = onConnectCallback;
		this.onDisconnectCallback = onDisconnectCallback;
	}

	public synchronized CompletableFuture<WebSocket> connect() {
		if (closing.get()) return CompletableFuture.failedFuture(new IllegalStateException("Nostr relay client is closed"));
		if (isConnected()) return CompletableFuture.completedFuture(webSocket);
		if (connectingFuture != null && !connectingFuture.isDone()) return connectingFuture;
		try {
			URI uri = URI.create(relayUrl);
			connectingFuture = connector.apply(uri, this);
			connectingFuture.whenComplete((ws, err) -> {
					synchronized (this) {
						if (closing.get()) {
							if (ws != null) ws.abort();
							return;
						}
						if (err != null) {
							logger.log(Level.WARNING, "Failed to connect to " + relayUrl + ": " + err.getMessage());
							connected.set(false);
							scheduleReconnect();
						} else {
							this.webSocket = ws;
						}
					}
					});
			return connectingFuture;
		} catch (Exception e) {
			logger.log(Level.WARNING, "Error initiating connection to " + relayUrl, e);
			scheduleReconnect();
			CompletableFuture<WebSocket> failed = new CompletableFuture<>();
			failed.completeExceptionally(e);
			return failed;
		}
	}

	private synchronized void scheduleReconnect() {
		if (closing.get() || isConnected() || (reconnectTask != null && !reconnectTask.isDone())) return;
		if (reconnectAttempts >= 3) {
			logger.warning("Stopped retrying unreachable Nostr relay " + relayUrl + "; start a new pairing to retry.");
			return;
		}
		long delaySeconds = 5L << reconnectAttempts++;
		reconnectTask = CompletableFuture.runAsync(() -> {
			synchronized (this) {
				reconnectTask = null;
				if (closing.get() || isConnected()) return;
				logger.fine("Attempting automatic reconnect to " + relayUrl + "...");
				connect();
			}
		}, retryExecutor.apply(delaySeconds));
	}

	public boolean isConnected() {
		return connected.get() && webSocket != null;
	}

	public String getRelayUrl() {
		return relayUrl;
	}

	public void subscribeManagement(String subId, String topic) {
        managementSubscriptions.add(subId); subscribe(subId, topic);
    }
    public void subscribe(String subId, String topic) {
		activeSubscriptions.put(subId, topic);
		if (isConnected()) {
			sendSubscription(subId, topic);
		}
	}

	private void sendSubscription(String subId, String topic) {
		try {
			// ["REQ", "<sub_id>", {"kinds": [25000], "#t": ["<topic>"]}]
			List<Object> req = List.of(
					"REQ",
					subId,
					Map.of(
							"kinds", managementSubscriptions.contains(subId) ? List.of(25000, org.onemoresecret.protocol.RemoteManagement.KIND) : List.of(25000),
							"#t", List.of(topic)
					)
			);
			String reqJson = MAPPER.writeValueAsString(req);
			sendText(reqJson);
			logger.fine("Subscribed on " + relayUrl);
		} catch (Exception e) {
			logger.log(Level.WARNING, "Error sending subscription to " + relayUrl, e);
		}
	}

	public void unsubscribe(String subId) {
		activeSubscriptions.remove(subId);
        managementSubscriptions.remove(subId);
		if (isConnected()) {
			try {
				List<Object> close = List.of("CLOSE", subId);
				sendText(MAPPER.writeValueAsString(close));
			} catch (Exception e) {
				logger.log(Level.WARNING, "Error sending CLOSE to " + relayUrl, e);
			}
		}
	}

	public CompletableFuture<WebSocket> publish(NostrEvent event) {
		if (isConnected()) {
			try {
				List<Object> msg = List.of("EVENT", event);
				String json = MAPPER.writeValueAsString(msg);
				return sendText(json);
			} catch (Exception e) {
				logger.log(Level.WARNING, "Error publishing event to " + relayUrl, e);
			}
		}
		return CompletableFuture.completedFuture(null);
	}

	public CompletableFuture<WebSocket> sendText(String text) {
		if (webSocket != null && !webSocket.isOutputClosed()) {
			return webSocket.sendText(text, true);
		}
		return CompletableFuture.completedFuture(null);
	}

	public synchronized void close() {
		closing.set(true);
		connected.set(false);
		if (reconnectTask != null) reconnectTask.cancel(false);
		if (connectingFuture != null) connectingFuture.cancel(true);
		activeSubscriptions.clear();
        managementSubscriptions.clear();
		if (webSocket != null) {
			try {
				webSocket.abort();
			} catch (Exception e) {
				// ignore
			}
		}
		webSocket = null;
	}

	@Override
	public synchronized void onOpen(WebSocket webSocket) {
		if (closing.get()) {
			webSocket.abort();
			return;
		}
		reconnectAttempts = 0;
		if (reconnectTask != null) reconnectTask.cancel(false);
		messageBuffer.setLength(0);
		logger.info("Connected to " + relayUrl);
		this.webSocket = webSocket;
		this.connected.set(true);
		if (onConnectCallback != null) {
			onConnectCallback.run();
		}
		// Re-send any pending subscriptions
		for (Map.Entry<String, String> entry : activeSubscriptions.entrySet()) {
			sendSubscription(entry.getKey(), entry.getValue());
		}
		webSocket.request(1);
	}

	@Override
	public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
		if (closing.get()) return null;
		messageBuffer.append(data);
		if (last) {
			String fullMessage = messageBuffer.toString();
			messageBuffer.setLength(0);
			processIncomingMessage(fullMessage);
		}
		webSocket.request(1);
		return null;
	}

	private void processIncomingMessage(String message) {
		try {
			List<Object> list = MAPPER.readValue(message, new TypeReference<List<Object>>() {});
			if (list == null || list.isEmpty()) {
				return;
			}
			String type = String.valueOf(list.get(0));
			if ("EVENT".equals(type) && list.size() >= 3) {
				// ["EVENT", "<sub_id>", {event_object}]
				String eventJson = MAPPER.writeValueAsString(list.get(2));
				NostrEvent event = MAPPER.readValue(eventJson, NostrEvent.class);
				if (event != null && eventConsumer != null) {
					eventConsumer.accept(event, relayUrl);
				}
			} else if ("OK".equals(type)) {
				logger.fine("Relay " + relayUrl + " OK response: " + message);
			} else if ("NOTICE".equals(type) && list.size() >= 2) {
				logger.info("Relay " + relayUrl + " NOTICE: " + list.get(1));
			} else if ("CLOSED".equals(type) && list.size() >= 3) {
				logger.warning("Relay " + relayUrl + " CLOSED subscription " + list.get(1) + ": " + list.get(2));
			}
		} catch (Exception e) {
			logger.log(Level.FINE, "Error parsing message from " + relayUrl + ": " + message, e);
		}
	}

	@Override
	public synchronized CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
		if (closing.get() || (this.webSocket != null && this.webSocket != webSocket)) return null;
		logger.info("Relay closed " + relayUrl + " (status " + statusCode + "): " + reason);
		connected.set(false);
		if (!closing.get()) {
			if (onDisconnectCallback != null) {
				onDisconnectCallback.run();
			}
			scheduleReconnect();
		}
		return null;
	}

	@Override
	public synchronized void onError(WebSocket webSocket, Throwable error) {
		if (closing.get() || (this.webSocket != null && this.webSocket != webSocket)) return;
		logger.log(Level.WARNING, "WebSocket error on " + relayUrl + ": " + error.getMessage());
		connected.set(false);
		if (!closing.get()) {
			if (onDisconnectCallback != null) {
				onDisconnectCallback.run();
			}
			scheduleReconnect();
		}
	}
}
