package dev.stargenesis.paper;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Bounded etcd v3 JSON gateway transport. Call only from the arena IO worker. */
final class EtcdArenaClient implements AutoCloseable {
    static final int MAX_RESPONSE_BYTES = 800_000;
    static final ObjectMapper JSON = new ObjectMapper(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(24)
                    .maxStringLength(MAX_RESPONSE_BYTES).maxNumberLength(20).build()).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final ArenaClusterSettings settings;
    private final HttpClient http;
    private int endpointIndex;
    private boolean verifiedEndpoint;

    EtcdArenaClient(ArenaClusterSettings settings) {
        this.settings = settings;
        var builder = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(ArenaClusterSettings.REQUEST_TIMEOUT_MILLIS))
                .followRedirects(HttpClient.Redirect.NEVER).version(HttpClient.Version.HTTP_1_1);
        if (settings.tls() != null) builder.sslContext(settings.tls());
        http = builder.build();
    }

    JsonNode call(String method, ObjectNode body) throws IOException {
        try {
            // Check the actual Raft cluster identity before any first mutation on an endpoint.
            if (!verifiedEndpoint) {
                raw("kv/range", JSON.createObjectNode().put("key", b64(settings.prefix() + "manifest")), false);
                verifiedEndpoint = true;
            }
            return raw(method, body, method.equals("lease/keepalive"));
        } catch (IOException failure) {
            verifiedEndpoint = false;
            endpointIndex = (endpointIndex + 1) % settings.endpoints().size();
            throw failure; // Never transparently retry an ambiguous mutation.
        }
    }

    private JsonNode raw(String method, ObjectNode body, boolean firstLine) throws IOException {
        byte[] encoded = JSON.writeValueAsBytes(body);
        if (encoded.length > MAX_RESPONSE_BYTES) throw new IOException("etcd request exceeds byte budget");
        URI endpoint = settings.endpoints().get(endpointIndex).resolve("/v3/" + method);
        HttpRequest request = HttpRequest.newBuilder(endpoint)
                .timeout(Duration.ofMillis(ArenaClusterSettings.REQUEST_TIMEOUT_MILLIS))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(encoded)).build();
        CompletableFuture<HttpResponse<byte[]>> pending = http.sendAsync(request,
                ignored -> new BoundedBody(firstLine));
        try {
            HttpResponse<byte[]> response = pending.get(ArenaClusterSettings.REQUEST_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
            if (response.statusCode() != 200) throw new IOException("etcd returned HTTP " + response.statusCode());
            JsonNode decoded = JSON.readTree(response.body());
            if (decoded == null) throw new IOException("etcd returned an empty response");
            if (firstLine) decoded = decoded.path("result");
            if (!decoded.isObject() || decoded.has("error")
                    || !settings.clusterId().equals(decoded.path("header").path("cluster_id").asText()))
                throw new IOException("etcd response has an error or a different cluster identity");
            return decoded;
        } catch (TimeoutException | ExecutionException failure) {
            throw new IOException("etcd request did not complete within its bounded deadline", failure);
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IOException("etcd request interrupted", failure);
        } finally { if (!pending.isDone()) pending.cancel(true); }
    }

    static String b64(String text) { return b64(text.getBytes(StandardCharsets.UTF_8)); }
    static String b64(byte[] value) { return Base64.getEncoder().encodeToString(value); }
    static byte[] bytes(JsonNode node) throws IOException {
        if (!node.isTextual()) throw new IOException("Missing etcd byte value");
        try { return Base64.getDecoder().decode(node.textValue()); }
        catch (IllegalArgumentException failure) { throw new IOException("Invalid etcd base64 value", failure); }
    }
    static String number(JsonNode node) throws IOException {
        String value = node.asText();
        if (!node.isTextual() || !value.matches("[1-9][0-9]{0,18}")) throw new IOException("Invalid etcd revision/lease");
        try { Long.parseLong(value); }
        catch (NumberFormatException failure) { throw new IOException("Invalid etcd revision/lease", failure); }
        return value;
    }

    @Override public void close() { http.shutdownNow(); }

    private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final boolean firstLine;
        private Flow.Subscription subscription;
        BoundedBody(boolean firstLine) { this.firstLine = firstLine; }
        @Override public CompletionStage<byte[]> getBody() { return result; }
        @Override public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(1);
        }
        @Override public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) while (buffer.hasRemaining()) {
                int value = Byte.toUnsignedInt(buffer.get());
                if (bytes.size() >= MAX_RESPONSE_BYTES) {
                    subscription.cancel(); result.completeExceptionally(new IOException("etcd response exceeds byte budget")); return;
                }
                if (firstLine && value == '\n') {
                    result.complete(bytes.toByteArray()); subscription.cancel(); return;
                }
                bytes.write(value);
            }
            subscription.request(1);
        }
        @Override public void onError(Throwable failure) { result.completeExceptionally(failure); }
        @Override public void onComplete() { result.complete(bytes.toByteArray()); }
    }
}
