package omscompanion.nostr;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.http.WebSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import static org.junit.Assert.*;

public class NostrRelayClientTest {
    @Test public void cancellingHandshakePreventsLateSubscriptionsAndReopening() {
        var attempts = new AtomicInteger();
        var connected = new AtomicInteger();
        var pending = new CompletableFuture<WebSocket>();
        var queue = new ArrayList<Runnable>();
        var client = new NostrRelayClient("wss://relay.example", (uri, listener) -> {
            attempts.incrementAndGet(); return pending;
        }, (event, url) -> fail("Cancelled client must not receive events"), connected::incrementAndGet,
                () -> fail("Cancelled client must not restart"), delay -> queue::add);
        assertEquals(0, attempts.get()); // Merely opening settings/constructing a client stays offline.
        client.subscribe("subscription", "topic");
        var handshake = client.connect();
        assertSame(handshake, client.connect());
        assertEquals(1, attempts.get());
        client.close();
        assertTrue(handshake.isCancelled());

        var aborted = new AtomicInteger();
        WebSocket lateSocket = (WebSocket) Proxy.newProxyInstance(WebSocket.class.getClassLoader(),
                new Class<?>[] { WebSocket.class }, (proxy, method, args) -> {
                    if (method.getName().equals("abort")) { aborted.incrementAndGet(); return null; }
                    throw new AssertionError("Late connection must not be used: " + method.getName());
                });
        client.onOpen(lateSocket);
        client.onError(lateSocket, new IOException("late error"));
        client.onClose(lateSocket, 1006, "late close");
        assertEquals(1, aborted.get());
        assertEquals(0, connected.get());
        assertFalse(client.isConnected());
        assertTrue(queue.isEmpty());
        assertThrows(CompletionException.class, () -> client.connect().join());
        assertEquals(1, attempts.get());
    }

    @Test public void failedRelaysHaveBoundedDeduplicatedRetries() {
        var attempts = new AtomicInteger();
        var queue = new ArrayList<Runnable>();
        var delays = new ArrayList<Long>();
        var client = new NostrRelayClient("wss://relay.example", (uri, listener) -> {
            attempts.incrementAndGet();
            return CompletableFuture.failedFuture(new IOException("unreachable"));
        }, (event, url) -> {}, () -> {}, () -> {}, delay -> {
            delays.add(delay); return queue::add;
        });
        client.connect();
        client.onError(null, new IOException("duplicate failure notification"));
        assertEquals(1, queue.size());
        while (!queue.isEmpty()) {
            assertTrue("Retries must stop", attempts.get() <= 4);
            queue.remove(0).run();
        }
        assertEquals(4, attempts.get());
        assertEquals(List.of(5L, 10L, 20L), delays);
        client.close();
    }

    @Test public void cancellationSuppressesAlreadyQueuedReconnect() {
        var attempts = new AtomicInteger();
        var queue = new ArrayList<Runnable>();
        var client = new NostrRelayClient("wss://relay.example", (uri, listener) -> {
            attempts.incrementAndGet();
            return CompletableFuture.failedFuture(new IOException("unreachable"));
        }, (event, url) -> {}, () -> {}, () -> {}, delay -> queue::add);
        client.connect();
        assertEquals(1, queue.size());
        client.close();
        queue.remove(0).run();
        assertEquals(1, attempts.get());
    }
}
