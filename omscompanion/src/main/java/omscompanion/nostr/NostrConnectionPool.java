package omscompanion.nostr;

import java.net.http.HttpClient;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.logging.Logger;

public class NostrConnectionPool {
	private static final Logger logger = Logger.getLogger(NostrConnectionPool.class.getName());
	private static final int MAX_PROCESSED_EVENTS = 1000;

	private final HttpClient httpClient;
	private final List<NostrRelayClient> relayClients = new CopyOnWriteArrayList<>();
	private final Set<String> processedEventIds = Collections.newSetFromMap(
			Collections.synchronizedMap(new LinkedHashMap<String, Boolean>(MAX_PROCESSED_EVENTS, 0.75f, true) {
				@Override
				protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
					return size() > MAX_PROCESSED_EVENTS;
				}
			})
	);
	private final List<Consumer<NostrEvent>> eventListeners = new CopyOnWriteArrayList<>();
	private final AtomicBoolean closed = new AtomicBoolean(false);
	private String activeTopic;
    private final boolean management;
	private String subscriptionId = "oms_sub";

	public NostrConnectionPool() { this(false); }
    public NostrConnectionPool(boolean management) {
        this.management=management; this.httpClient=HttpClient.newBuilder().build();
    }

	public synchronized void connect(List<String> relayUrls) {
		close();
		closed.set(false);
		processedEventIds.clear();

		for (String url : relayUrls) {
			if (url == null || url.trim().isEmpty()) {
				continue;
			}
			String trimmedUrl = url.trim();
			NostrRelayClient client = new NostrRelayClient(
					trimmedUrl,
					httpClient,
					this::handleIncomingEvent,
					() -> onRelayConnected(trimmedUrl),
					() -> onRelayDisconnected(trimmedUrl)
			);
			relayClients.add(client);
			client.connect();
		}
	}

	public void addEventListener(Consumer<NostrEvent> listener) {
		eventListeners.add(listener);
	}

	public void removeEventListener(Consumer<NostrEvent> listener) {
		eventListeners.remove(listener);
	}

	public synchronized void subscribe(String topic) {
		this.activeTopic = topic;
		for (NostrRelayClient client : relayClients) {
			if(management) client.subscribeManagement(subscriptionId, topic); else client.subscribe(subscriptionId, topic);
		}
	}

	public synchronized void unsubscribe() {
		for (NostrRelayClient client : relayClients) {
			client.unsubscribe(subscriptionId);
		}
		this.activeTopic = null;
	}

	public List<CompletableFuture<java.net.http.WebSocket>> broadcast(NostrEvent event) {
		if (closed.get()) return List.of();
		List<CompletableFuture<java.net.http.WebSocket>> futures = new ArrayList<>();
		for (NostrRelayClient client : relayClients) {
			if (client.isConnected()) {
				futures.add(client.publish(event));
			}
		}
		return futures;
	}

	public int getConnectedCount() {
		int count = 0;
		for (NostrRelayClient client : relayClients) {
			if (client.isConnected()) {
				count++;
			}
		}
		return count;
	}

	public List<String> getRelayUrls() {
		List<String> urls = new ArrayList<>();
		for (NostrRelayClient client : relayClients) {
			urls.add(client.getRelayUrl());
		}
		return urls;
	}

	private void handleIncomingEvent(NostrEvent event, String relayUrl) {
		if (event == null || event.id == null) return;
		// De-duplicate events
		if (!processedEventIds.add(event.id)) {
			return; // already processed
		}

		logger.fine("Received event " + event.id + " from " + relayUrl + ", dispatching to listeners");
		for (Consumer<NostrEvent> listener : eventListeners) {
			try {
				listener.accept(event);
			} catch (Exception e) {
				logger.warning("Error in event listener: " + e.getMessage());
			}
		}
	}

	private void onRelayConnected(String url) {
		logger.info("Connected to " + url);
	}

	private void onRelayDisconnected(String url) {
		logger.info("Disconnected from " + url);
	}

	public synchronized void close() {
		closed.set(true);
		for (NostrRelayClient client : relayClients) {
			try {
				client.close();
			} catch (Exception e) {
				// ignore
			}
		}
		relayClients.clear();
	}
}
