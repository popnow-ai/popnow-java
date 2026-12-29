package ai.popnow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

class HttpSafetyTest {
    private static final String KEY = "fixture-http-key";

    private static String stackTrace(Throwable error) {
        StringWriter trace = new StringWriter();
        error.printStackTrace(new PrintWriter(trace));
        return trace.toString();
    }

    @Test
    void proxyPrefixAndBearerHeaderAreNormalizedOnTheWire() throws Exception {
        try (StubServer server = new StubServer().onData("/api/v1/proxy/models", "{\"total\":0,\"items\":[]}")) {
            PopNowClient client = server.clientBuilder().apiKey("  " + KEY + "  ")
                    .baseUrl("  " + server.baseUrl() + "/proxy///  ").build();
            client.listModels();
            StubServer.Recorded sent = server.first("models");
            assertEquals("/api/v1/proxy/models", sent.path());
            assertEquals("Bearer " + KEY, sent.header("Authorization"));
            assertFalse(sent.body().contains(KEY));
            assertFalse(client.toString().contains(KEY));
        }
    }

    @Test
    void invalidConfigurationNeverPrintsCredentialsInAnExceptionChain() {
        for (String base : List.of("http://127.example.test", "https://user:" + KEY + "@bad host")) {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                    () -> PopNowClient.builder().baseUrl(base));
            assertFalse(stackTrace(error).contains(KEY));
        }
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> PopNowClient.builder().apiKey(KEY + "\tinvalid"));
        assertFalse(stackTrace(error).contains(KEY));
    }

    @Test
    void rejectedEnvelopeRedactsMessageTraceAndReasonBeforeLogging() throws Exception {
        for (int status : new int[] {200, 401}) {
            try (StubServer server = new StubServer().on("/api/v1/chat/credit", (request, exchange) -> {
                String auth = request.header("Authorization");
                StubServer.respond(exchange, status, """
                        {"code":401,"msg":"%s rejected\\n%s","request_id":"req-%s","data":{"reason":"bad-%s"}}
                        """.formatted(auth, KEY, KEY, KEY));
            })) {
                PopNowClient client = server.clientBuilder().apiKey(KEY).build();
                PopNowApiException error = assertThrows(PopNowApiException.class, client::getBalance);
                assertEquals(status, error.httpStatus());
                assertEquals(401, error.businessCode());
                assertTrue(error.getMessage().contains("rejected"));
                assertTrue(error.requestId().startsWith("req-"));
                assertTrue(error.reason().orElseThrow().startsWith("bad-"));
                assertFalse(error.describe().contains(KEY));
                assertFalse(error.describe().contains("\n"));
                assertFalse(stackTrace(error).contains(KEY));
                assertEquals(1, server.recorded().size());
            }
        }
    }

    @Test
    void malformedGatewayResponseCannotLeakThroughParserCauseOrOverflowBackoff() throws Exception {
        try (StubServer server = new StubServer().on("/api/v1/chat/credit", (request, exchange) -> {
            exchange.getResponseHeaders().set("Retry-After", Long.toString(Long.MAX_VALUE));
            StubServer.respond(exchange, 503, "invalid gateway response: " + request.header("Authorization"));
        })) {
            PopNowClient client = server.clientBuilder().apiKey(KEY).maxRetries(2).build();
            PopNowProtocolException error = assertThrows(PopNowProtocolException.class, client::getBalance);
            assertEquals(503, error.httpStatus());
            assertFalse(stackTrace(error).contains(KEY));
            assertEquals(1, server.recorded().size());
        }
    }

    @Test
    void retryAfterBeyondTimeoutReturnsTheOriginalRateLimit() throws Exception {
        try (StubServer server = new StubServer().on("/api/v1/chat/credit", (request, exchange) -> {
            exchange.getResponseHeaders().set("Retry-After", "3600");
            StubServer.respond(exchange, 429, "{\"code\":429,\"msg\":\"slow down\",\"request_id\":\"req-ok\"}");
        })) {
            PopNowClient client = server.clientBuilder().requestTimeout(Duration.ofSeconds(5)).build();
            PopNowApiException error = assertThrows(PopNowApiException.class, client::getBalance);
            assertEquals(Duration.ofHours(1), error.retryAfter().orElseThrow());
            assertEquals("req-ok", error.requestId());
            assertEquals(1, server.recorded().size());
        }
    }

    @Test
    void debugRetryLogHasNoQueryHeadersOrResponseBody() throws Exception {
        Logger logger = Logger.getLogger(PopNowClient.class.getName());
        Level previous = logger.getLevel();
        List<String> records = new ArrayList<>();
        Handler capture = new Handler() {
            @Override public void publish(LogRecord record) { records.add(record.getMessage()); }
            @Override public void flush() { }
            @Override public void close() { }
        };
        logger.addHandler(capture);
        logger.setLevel(Level.FINE);
        try (StubServer server = new StubServer().on("/api/v1/jobs/recordInfo", (request, exchange) ->
                StubServer.respond(exchange, 503, "{\"code\":503,\"msg\":\"" + KEY + "\"}"))) {
            PopNowClient client = server.clientBuilder().apiKey(KEY).maxRetries(1).build();
            assertThrows(PopNowApiException.class, () -> client.getTask("private-query"));
            assertEquals(2, server.recorded().size());
            assertTrue(records.stream().anyMatch(line -> line.contains("retrying GET /jobs/recordInfo")));
            assertFalse(records.toString().contains(KEY));
            assertFalse(records.toString().contains("private-query"));
        } finally {
            logger.removeHandler(capture);
            logger.setLevel(previous);
        }
    }
}
