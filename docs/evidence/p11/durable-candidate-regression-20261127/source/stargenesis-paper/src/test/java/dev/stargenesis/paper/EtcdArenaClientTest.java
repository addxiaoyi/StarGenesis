package dev.stargenesis.paper;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class EtcdArenaClientTest {
    private static final String HEADER = "\"header\":{\"cluster_id\":\"18446744073709551615\",\"revision\":\"1\"}";

    @Test
    void wrongClusterIsRejectedBeforeAnyMutation() throws Exception {
        List<String> paths = new ArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            paths.add(exchange.getRequestURI().getPath());
            byte[] response = "{\"header\":{\"cluster_id\":\"42\"}}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length); exchange.getResponseBody().write(response); exchange.close();
        });
        server.start();
        try (var client = client(server)) {
            assertThrows(java.io.IOException.class, () -> client.call("kv/txn", EtcdArenaClient.JSON.createObjectNode()));
            assertEquals(List.of("/v3/kv/range"), paths);
        } finally { server.stop(0); }
    }

    @Test
    void keepAliveReadsOneBoundedStreamResultWithoutWaitingForServerEof() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var streamFinished = new java.util.concurrent.CountDownLatch(1);
        server.createContext("/", exchange -> {
            boolean keepAlive = exchange.getRequestURI().getPath().endsWith("keepalive");
            byte[] response = (keepAlive ? "{\"result\":{" + HEADER + ",\"ID\":\"1\",\"TTL\":\"20\"}}\n"
                    : "{" + HEADER + "}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, keepAlive ? 0 : response.length);
            exchange.getResponseBody().write(response); exchange.getResponseBody().flush();
            if (keepAlive) try { streamFinished.await(5, java.util.concurrent.TimeUnit.SECONDS); }
            catch (InterruptedException failure) { Thread.currentThread().interrupt(); }
            exchange.close();
        });
        server.start();
        try (var client = client(server)) {
            assertTimeoutPreemptively(Duration.ofSeconds(3), () -> assertEquals(20,
                    client.call("lease/keepalive", EtcdArenaClient.JSON.createObjectNode().put("ID", "1")).path("TTL").asInt()));
        } finally { streamFinished.countDown(); server.stop(0); }
    }

    @Test
    void oversizedDuplicateAndNonSuccessResponsesAreRejected() throws Exception {
        for (String body : List.of("", "null", "{" + HEADER + ",\"x\":1,\"x\":2}", "{" + HEADER + ",\"error\":\"denied\"}",
                " ".repeat(EtcdArenaClient.MAX_RESPONSE_BYTES + 1))) {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                byte[] response = body.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, response.length);
                try { exchange.getResponseBody().write(response); } finally { exchange.close(); }
            });
            server.start();
            try (var client = client(server)) {
                assertThrows(java.io.IOException.class, () -> client.call("kv/range", EtcdArenaClient.JSON.createObjectNode()));
            } finally { server.stop(0); }
        }
    }

    @Test
    void headersWithoutABodyCannotBlockBeyondTheRequestDeadline() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var release = new java.util.concurrent.CountDownLatch(1);
        server.createContext("/", exchange -> {
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().flush();
            try { release.await(5, java.util.concurrent.TimeUnit.SECONDS); }
            catch (InterruptedException failure) { Thread.currentThread().interrupt(); }
            exchange.close();
        });
        server.start();
        try (var client = client(server)) {
            assertTimeoutPreemptively(Duration.ofSeconds(3), () -> assertThrows(java.io.IOException.class,
                    () -> client.call("kv/range", EtcdArenaClient.JSON.createObjectNode())));
        } finally { release.countDown(); server.stop(0); }
    }

    private static EtcdArenaClient client(HttpServer server) {
        return new EtcdArenaClient(ArenaClusterSettingsTest.settings("http://127.0.0.1:" + server.getAddress().getPort()));
    }
}
