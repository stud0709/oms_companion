package omscompanion.remote;

import com.fasterxml.jackson.databind.ObjectMapper;
import omscompanion.nostr.NostrEvent;
import org.onemoresecret.protocol.RemoteAttachment;

import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.nio.ByteBuffer;
import java.util.concurrent.Flow;

/** Upload ciphertext only; no source name, path, MIME type or encryption key is sent to storage. */
public final class BlossomUploader {
    public static final String DEFAULT_SERVER="https://nostr.download";
    private static final ObjectMapper JSON = new ObjectMapper();
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    record Response(int code, byte[] body) {}
    @FunctionalInterface interface Transport { Response send(HttpRequest request, int limit) throws Exception; }
    private final Transport transport;
    public BlossomUploader() { transport=this::send; }
    BlossomUploader(Transport transport) { this.transport=transport; }
    private Response send(HttpRequest request, int limit) throws Exception {
        HttpResponse.BodyHandler<byte[]> handler=info -> new HttpResponse.BodySubscriber<>() {
            final CompletableFuture<byte[]> done=new CompletableFuture<>(); final ByteArrayOutputStream data=new ByteArrayOutputStream(); Flow.Subscription subscription;
            public CompletionStage<byte[]> getBody(){return done;}
            public void onSubscribe(Flow.Subscription value){subscription=value; value.request(1);}
            public void onNext(List<ByteBuffer> buffers){
                try { for(var buffer:buffers){if(buffer.remaining()>limit-data.size())throw new IOException("HTTP body too large"); byte[] bytes=new byte[buffer.remaining()]; buffer.get(bytes); data.write(bytes);} subscription.request(1); }
                catch(Exception ex){subscription.cancel();done.completeExceptionally(ex);}
            }
            public void onError(Throwable error){done.completeExceptionally(error);}
            public void onComplete(){done.complete(data.toByteArray());}
        };
        var future=client.sendAsync(request,handler);
        try { var response=future.get(60,TimeUnit.SECONDS); return new Response(response.statusCode(),response.body()); }
        finally { if(!future.isDone())future.cancel(true); }
    }

    public static String server(String value) {
        if (value == null || value.isBlank()) return "";
        URI uri = RemoteAttachment.url(value.trim());
        if (uri.getRawQuery() != null || !(uri.getPath().isEmpty() || uri.getPath().equals("/")))
            throw new IllegalArgumentException("Enter a Blossom HTTPS server origin without a path or query");
        return uri.resolve("/").toString();
    }
    public String upload(String server, byte[] ciphertext, byte[] signingKey) throws Exception {
        URI endpoint = URI.create(server(server)).resolve("upload");
        String hash = RemoteAttachment.sha256(ciphertext); long now = System.currentTimeMillis() / 1000;
        var auth = NostrEvent.create(signingKey, 24242, List.of(List.of("t", "upload"), List.of("x", hash),
                List.of("server", endpoint.getHost().toLowerCase(Locale.ROOT)), List.of("expiration", Long.toString(now + 120))),
                "Upload encrypted OMS execution attachment", now - 1);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(auth.toJson().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(60))
                .header("Content-Type", "application/octet-stream").header("X-SHA-256", hash)
                .header("Authorization", "Nostr " + token).PUT(HttpRequest.BodyPublishers.ofByteArray(ciphertext)).build();
        var response = transport.send(request,8192);
        {
            if (response.code() != 200 && response.code() != 201) throw new IOException("Upload returned HTTP " + response.code());
            byte[] descriptor = response.body(); if (descriptor.length > 8192) throw new IOException("Upload descriptor too large");
            var json = JSON.readTree(descriptor);
            if (!hash.equals(json.path("sha256").asText()) || json.path("size").asLong(-1) != ciphertext.length)
                throw new IOException("Upload descriptor hash/size mismatch");
            String url = json.path("url").asText(); RemoteAttachment.url(url);
            // Verify that the uploaded bytes can actually be retrieved before permitting source deletion.
            var check = transport.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(60)).GET().build(),ciphertext.length);
            {
                if (check.code() != 200) throw new IOException("Uploaded attachment cannot be retrieved");
                byte[] verified = check.body();
                if (verified.length != ciphertext.length || !hash.equals(RemoteAttachment.sha256(verified))) throw new IOException("Uploaded attachment verification failed");
            }
            return url;
        }
    }
}
