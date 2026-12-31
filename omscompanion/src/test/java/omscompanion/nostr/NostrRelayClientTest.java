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
    @Test public void managementKindsAreOptInAndSubscriptionsSurviveReconnection() throws Exception {
        List<String> sent=new ArrayList<>();
        WebSocket socket=(WebSocket)Proxy.newProxyInstance(WebSocket.class.getClassLoader(),new Class<?>[]{WebSocket.class},(proxy,method,args) -> {
            if(method.getName().equals("sendText")) { sent.add(args[0].toString()); return CompletableFuture.completedFuture(proxy); }
            if(method.getName().equals("request") || method.getName().equals("abort")) return null;
            if(method.getName().equals("isOutputClosed")) return false;
            throw new AssertionError(method.getName());
        });
        var client=new NostrRelayClient("wss://relay.example",(uri,listener) -> CompletableFuture.completedFuture(socket),
                (event,url) -> {},() -> {},() -> {},delay -> Runnable::run);
        client.subscribe("pairing","pairing-topic"); client.subscribeManagement("remote","remote-topic");
        for(int reconnect=0;reconnect<2;reconnect++) {
            sent.clear(); client.onOpen(socket);
            assertEquals(2,sent.size());
            for(String req:sent) {
                var json=new com.fasterxml.jackson.databind.ObjectMapper().readTree(req);
                var kinds=json.get(2).path("kinds");
                if(json.get(1).asText().equals("pairing")) { assertEquals(1,kinds.size()); assertEquals(25000,kinds.get(0).asInt()); }
                else { assertEquals(2,kinds.size()); assertEquals(30078,kinds.get(1).asInt()); }
            }
        }
        client.close();
    }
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
