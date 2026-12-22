package com.shieldgate.gateway;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.PatternLayout;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.shieldgate.gateway.filter.RequestTracingGlobalFilter;
import io.netty.buffer.Unpooled;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.util.concurrent.GlobalEventExecutor;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.reactor.netty.NettyWebServer;
import org.springframework.boot.web.server.reactive.context.ReactiveWebServerApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ShieldGateGatewayApplicationTests {

    private static final List<String> STUB_CHUNKS = List.of(
            "chunk-1", "chunk-2", "chunk-3", "chunk-4", "chunk-5", "chunk-6"
    );

    private static final Pattern DURATION_PATTERN = Pattern.compile("durationMs=(\\d+)");

    private static final List<CapturedUpstreamRequest> UPSTREAM_REQUESTS = new CopyOnWriteArrayList<>();
    private static final AtomicReference<CountDownLatch> GATE_AFTER_FIRST_CHUNK = new AtomicReference<>();
    private static final Set<String> CANCELLED_UPSTREAM_REQUEST_IDS = ConcurrentHashMap.newKeySet();
    private static final AtomicBoolean ECHO_SPOOF_RESPONSE_ID = new AtomicBoolean(false);

    private static ChannelGroup upstreamChannels;
    private static DisposableServer upstreamServer;
    private static ReactiveWebServerApplicationContext gatewayContext;
    private static RenderedLogCaptureAppender rootLogAppender;

    record CapturedUpstreamRequest(String method, String path, List<String> requestIdHeaders) {
    }

    record StreamResult(String requestId, List<String> events) {
    }

    record RenderedLogEntry(Level level, String loggerName, String formattedMessage, String renderedText) {
    }

    static final class RenderedLogCaptureAppender extends AppenderBase<ILoggingEvent> {

        private final PatternLayout layout = new PatternLayout();
        private final CopyOnWriteArrayList<RenderedLogEntry> entries = new CopyOnWriteArrayList<>();

        RenderedLogCaptureAppender(Logger rootLogger) {
            setContext(rootLogger.getLoggerContext());
            layout.setContext(rootLogger.getLoggerContext());
            layout.setPattern("%level %logger - %msg%n%ex{full}");
            layout.start();
        }

        @Override
        protected void append(ILoggingEvent eventObject) {
            entries.add(new RenderedLogEntry(
                    eventObject.getLevel(),
                    eventObject.getLoggerName(),
                    eventObject.getFormattedMessage(),
                    layout.doLayout(eventObject)));
        }

        List<RenderedLogEntry> snapshot() {
            return List.copyOf(entries);
        }

        void clear() {
            entries.clear();
        }

        @Override
        public void stop() {
            layout.stop();
            super.stop();
        }
    }

    @BeforeAll
    static void startServers() {
        upstreamServer = startStubUpstream(0);
        gatewayContext = startGateway(upstreamServer.port());

        // Attach to ROOT after SpringApplication.run because Boot's LoggingApplicationListener resets Logback on startup.
        Logger rootLogger = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        rootLogAppender = new RenderedLogCaptureAppender(rootLogger);
        rootLogAppender.start();
        rootLogger.addAppender(rootLogAppender);
    }

    @AfterAll
    static void stopServers() {
        if (gatewayContext != null) {
            gatewayContext.close();
        }
        stopStubUpstream();
        if (rootLogAppender != null) {
            Logger rootLogger = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
            rootLogger.detachAppender(rootLogAppender);
            rootLogAppender.stop();
        }
    }

    @BeforeEach
    void resetTestState() {
        UPSTREAM_REQUESTS.clear();
        GATE_AFTER_FIRST_CHUNK.set(null);
        CANCELLED_UPSTREAM_REQUEST_IDS.clear();
        ECHO_SPOOF_RESPONSE_ID.set(false);
        rootLogAppender.clear();
    }

    private static DisposableServer startStubUpstream(int port) {
        upstreamChannels = new DefaultChannelGroup(GlobalEventExecutor.INSTANCE);
        return HttpServer.create()
                .host("127.0.0.1")
                .port(port)
                .channelGroup(upstreamChannels)
                .handle((request, response) -> {
                    String fullPath = request.fullPath();
                    String pathOnly = fullPath.contains("?") ? fullPath.substring(0, fullPath.indexOf('?')) : fullPath;
                    List<String> requestIds = List.copyOf(
                            request.requestHeaders().getAll(RequestTracingGlobalFilter.REQUEST_ID_HEADER));
                    String trackedRequestId = requestIds.isEmpty() ? "missing" : requestIds.getFirst();
                    UPSTREAM_REQUESTS.add(new CapturedUpstreamRequest(request.method().name(), pathOnly, requestIds));

                    if ("GET".equals(request.method().name()) && "/mock/chat".equals(pathOnly)) {
                        CountDownLatch gate = GATE_AFTER_FIRST_CHUNK.get();
                        if (ECHO_SPOOF_RESPONSE_ID.get()) {
                            response.header(RequestTracingGlobalFilter.REQUEST_ID_HEADER, "upstream-spoof");
                        }

                        Flux<String> chunkFlux;
                        if (gate != null) {
                            Mono<Void> waitForClientAck = Mono.<Void>fromRunnable(() -> {
                                try {
                                    gate.await(5, TimeUnit.SECONDS);
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                            }).subscribeOn(Schedulers.boundedElastic());
                            chunkFlux = Flux.concat(
                                    Mono.just(STUB_CHUNKS.getFirst()).delayElement(Duration.ofMillis(150)),
                                    waitForClientAck.thenMany(Flux.fromIterable(STUB_CHUNKS.subList(1, STUB_CHUNKS.size()))
                                            .delayElements(Duration.ofMillis(200)))
                            );
                        } else {
                            chunkFlux = Flux.fromIterable(STUB_CHUNKS)
                                    .delayElements(Duration.ofMillis(250));
                        }

                        chunkFlux = chunkFlux.doOnCancel(() -> CANCELLED_UPSTREAM_REQUEST_IDS.add(trackedRequestId));

                        return response
                                .status(200)
                                .header("Content-Type", MediaType.TEXT_EVENT_STREAM_VALUE + ";charset=UTF-8")
                                .sendGroups(chunkFlux.map(chunk -> Mono.just(Unpooled.copiedBuffer(
                                        "data:" + chunk + "\n\n", StandardCharsets.UTF_8))));
                    }
                    return response.status(404).send();
                })
                .bindNow();
    }

    private static void stopStubUpstream() {
        if (upstreamServer != null && !upstreamServer.isDisposed()) {
            upstreamServer.disposeNow();
        }
        if (upstreamChannels != null) {
            upstreamChannels.close().syncUninterruptibly();
        }
    }

    private static ReactiveWebServerApplicationContext startGateway(int upstreamPort) {
        return assertInstanceOf(ReactiveWebServerApplicationContext.class,
                SpringApplication.run(
                        ShieldGateGatewayApplication.class,
                        "--server.port=0",
                        "--server.address=127.0.0.1",
                        "--shieldgate.lab-enabled=true",
                        "--shieldgate.upstream.uri=http://127.0.0.1:" + upstreamPort));
    }

    private static int gatewayPort() {
        return gatewayContext.getWebServer().getPort();
    }

    private static List<String> logsForRequest(String requestId) {
        return rootLogAppender.snapshot().stream()
                .filter(entry -> RequestTracingGlobalFilter.class.getName().equals(entry.loggerName()))
                .map(RenderedLogEntry::formattedMessage)
                .filter(msg -> msg.contains("requestId=" + requestId))
                .toList();
    }

    private static List<String> allTracingLogs() {
        return rootLogAppender.snapshot().stream()
                .filter(entry -> RequestTracingGlobalFilter.class.getName().equals(entry.loggerName()))
                .map(RenderedLogEntry::formattedMessage)
                .toList();
    }

    private static List<RenderedLogEntry> allApplicationLogs() {
        return rootLogAppender.snapshot();
    }

    private static long parseDurationMs(String endLog) {
        Matcher matcher = DURATION_PATTERN.matcher(endLog);
        assertTrue(matcher.find(), "Expected durationMs in log: " + endLog);
        return Long.parseLong(matcher.group(1));
    }

    private static void awaitCondition(String description, java.util.function.BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(25);
        }
        assertTrue(condition.getAsBoolean(), "Timed out waiting for: " + description + ", tracingLogs=" + allTracingLogs());
    }

    @Test
    void startsReactiveServerWithNetty() {
        var server = assertInstanceOf(NettyWebServer.class, gatewayContext.getWebServer());
        assertTrue(server.getPort() > 0);
    }

    @Test
    void declaresDefaultLoopbackPortAndUpstreamRouteInApplicationYaml() throws Exception {
        var loader = new YamlPropertySourceLoader();
        var sources = loader.load("application", new ClassPathResource("application.yml"));
        assertFalse(sources.isEmpty());
        var props = sources.getFirst();
        assertEquals("127.0.0.1", props.getProperty("server.address"));
        assertEquals(18080, props.getProperty("server.port"));
        assertEquals("mock-chat-sse", props.getProperty("spring.cloud.gateway.server.webflux.routes[0].id"));
        assertEquals("${shieldgate.upstream.uri:http://127.0.0.1:18081}",
                props.getProperty("spring.cloud.gateway.server.webflux.routes[0].uri"));
    }

    @Test
    @Timeout(15)
    void forwardsSseStreamIncrementallyAndRewritesPath() throws Exception {
        CountDownLatch gate = new CountDownLatch(1);
        GATE_AFTER_FIRST_CHUNK.set(gate);

        var uri = URI.create("http://127.0.0.1:" + gatewayPort() + "/api/chat");
        var request = HttpRequest.newBuilder(uri).GET().build();

        try (var client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()) {
            var response = client.send(request, HttpResponse.BodyHandlers.ofLines());
            try (var body = response.body()) {
                assertEquals(200, response.statusCode());
                var contentType = response.headers().firstValue("Content-Type").orElseThrow();
                assertTrue(MediaType.TEXT_EVENT_STREAM.isCompatibleWith(MediaType.parseMediaType(contentType)));

                var lines = body.iterator();
                long previousArrival = 0;
                long firstArrival = 0;
                long lastArrival = 0;
                int index = 0;
                for (String expected : STUB_CHUNKS) {
                    assertEquals("data:" + expected, lines.next());
                    assertEquals("", lines.next());
                    long now = System.nanoTime();
                    if (index == 0) {
                        firstArrival = now;
                        gate.countDown();
                    } else {
                        long gapMs = TimeUnit.NANOSECONDS.toMillis(now - previousArrival);
                        assertTrue(gapMs >= 100 && gapMs <= 1500,
                                "Expected incremental interval for chunk " + (index + 1) + ", got " + gapMs + " ms");
                    }
                    previousArrival = now;
                    lastArrival = now;
                    index++;
                }
                assertFalse(lines.hasNext());

                long totalSpreadMs = TimeUnit.NANOSECONDS.toMillis(lastArrival - firstArrival);
                assertTrue(totalSpreadMs >= 750,
                        "Expected incremental streaming rather than buffered response, spread was " + totalSpreadMs + " ms");
            }
        }

        assertEquals(1, UPSTREAM_REQUESTS.size());
        assertEquals("GET", UPSTREAM_REQUESTS.getFirst().method());
        assertEquals("/mock/chat", UPSTREAM_REQUESTS.getFirst().path());
    }

    @Test
    @Timeout(15)
    void streamsTwoStaggeredClientsConcurrently() throws Exception {
        var uri = URI.create("http://127.0.0.1:" + gatewayPort() + "/api/chat");
        var clientAFirstEvent = new CountDownLatch(1);
        var clientAFinishedNanos = new AtomicLong();
        var clientBFirstEventNanos = new AtomicLong();

        try (var client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()) {
            var futureA = CompletableFuture.supplyAsync(() ->
                    readAllEvents(client, uri, clientAFirstEvent::countDown, clientAFinishedNanos));

            assertTrue(clientAFirstEvent.await(5, TimeUnit.SECONDS), "Client A did not receive first event in time");

            var futureB = CompletableFuture.supplyAsync(() ->
                    readAllEvents(client, uri, () -> clientBFirstEventNanos.compareAndSet(0, System.nanoTime()), new AtomicLong()));

            var resultA = futureA.get(10, TimeUnit.SECONDS);
            var resultB = futureB.get(10, TimeUnit.SECONDS);

            assertEquals(STUB_CHUNKS, resultA.events());
            assertEquals(STUB_CHUNKS, resultB.events());
            assertNotEquals(resultA.requestId(), resultB.requestId(), "Concurrent requests must have distinct X-Request-Id");
            assertTrue(clientBFirstEventNanos.get() > 0);
            assertTrue(clientBFirstEventNanos.get() < clientAFinishedNanos.get(),
                    "Expected client B to receive its first complete SSE event before client A completed");

            awaitCondition("start/end logs for both concurrent clients",
                    () -> logsForRequest(resultA.requestId()).size() == 2 && logsForRequest(resultB.requestId()).size() == 2);
        }
    }

    @Test
    @Timeout(10)
    void rejectsInternalPathAndUnsupportedMethod() throws Exception {
        try (var client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()) {
            var internalPathRequest = HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + gatewayPort() + "/mock/chat")).GET().build();
            var internalPathResponse = client.send(internalPathRequest, HttpResponse.BodyHandlers.ofString());
            assertEquals(404, internalPathResponse.statusCode());

            var wrongMethodRequest = HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + gatewayPort() + "/api/chat"))
                    .POST(HttpRequest.BodyPublishers.noBody()).build();
            var wrongMethodResponse = client.send(wrongMethodRequest, HttpResponse.BodyHandlers.ofString());
            assertEquals(404, wrongMethodResponse.statusCode());
        }
        assertTrue(UPSTREAM_REQUESTS.isEmpty(), "Non-matching requests must not reach upstream");
        assertTrue(allTracingLogs().isEmpty(), "Unmatched requests must not enter route-scoped GlobalFilter");
    }

    @Test
    @Timeout(15)
    void replacesClientRequestIdPropagatesToUpstreamAndLogsWithoutSensitiveData() throws Exception {
        ECHO_SPOOF_RESPONSE_ID.set(true);
        var uri = URI.create("http://127.0.0.1:" + gatewayPort() + "/api/chat?token=top-secret-query");
        var request = HttpRequest.newBuilder(uri)
                .GET()
                .header(RequestTracingGlobalFilter.REQUEST_ID_HEADER, "client-demo-1")
                .header(RequestTracingGlobalFilter.REQUEST_ID_HEADER, "client-demo-2")
                .header("Authorization", "Bearer super-secret-token")
                .build();

        String gatewayRequestId;
        try (var client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()) {
            var response = client.send(request, HttpResponse.BodyHandlers.ofLines());
            assertEquals(200, response.statusCode());

            List<String> responseIds = response.headers().allValues(RequestTracingGlobalFilter.REQUEST_ID_HEADER);
            assertEquals(1, responseIds.size(), "Client response must have a single X-Request-Id value");
            gatewayRequestId = responseIds.getFirst();
            assertFalse(gatewayRequestId.isBlank());
            assertNotEquals("client-demo-1", gatewayRequestId);
            assertNotEquals("client-demo-2", gatewayRequestId);
            assertNotEquals("upstream-spoof", gatewayRequestId);

            try (var body = response.body()) {
                var received = new ArrayList<String>();
                body.forEach(line -> {
                    if (line.startsWith("data:")) {
                        received.add(line.substring("data:".length()));
                    }
                });
                assertEquals(STUB_CHUNKS, received);
            }
        }

        assertEquals(1, UPSTREAM_REQUESTS.size());
        assertEquals(List.of(gatewayRequestId), UPSTREAM_REQUESTS.getFirst().requestIdHeaders());

        awaitCondition("start and end logs for traced request", () -> logsForRequest(gatewayRequestId).size() == 2);
        List<String> reqLogs = logsForRequest(gatewayRequestId);
        String startLog = reqLogs.get(0);
        String endLog = reqLogs.get(1);

        assertTrue(startLog.contains("gateway.request.start"));
        assertTrue(startLog.contains("routeId=mock-chat-sse"));
        assertTrue(startLog.contains("method=GET"));
        assertTrue(startLog.contains("path=/api/chat"));

        assertTrue(endLog.contains("gateway.request.end"));
        assertTrue(endLog.contains("routeId=mock-chat-sse"));
        assertTrue(endLog.contains("method=GET"));
        assertTrue(endLog.contains("path=/api/chat"));
        assertTrue(endLog.contains("status=200"));
        assertTrue(endLog.contains("signal=onComplete"));
        long durationMs = parseDurationMs(endLog);
        assertTrue(durationMs >= 1000,
                "Expected end log duration to cover full SSE stream rather than filter assembly, got " + durationMs + " ms");

        for (RenderedLogEntry entry : allApplicationLogs()) {
            String rendered = entry.renderedText();
            assertFalse(rendered.contains("top-secret-query"), "Query parameters must not appear in any log: " + rendered);
            assertFalse(rendered.contains("super-secret-token"), "Credentials must not appear in any log: " + rendered);
            assertFalse(rendered.contains("client-demo"), "Client-spoofed header value must not appear in any log: " + rendered);
            assertFalse(rendered.contains("chunk-1"), "Response payload must not appear in any log: " + rendered);
        }
    }

    @Test
    @Timeout(15)
    void doesNotLogMatrixParametersInApplicationLogs() throws Exception {
        var uri = URI.create("http://127.0.0.1:" + gatewayPort() + "/api/chat;tag=sg-four-matrix");
        try (var client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()) {
            var result = readAllEvents(client, uri, () -> {}, new AtomicLong());
            assertEquals(STUB_CHUNKS, result.events());

            awaitCondition("start/end logs for matrix-param request", () -> logsForRequest(result.requestId()).size() == 2);
            List<String> reqLogs = logsForRequest(result.requestId());
            assertTrue(reqLogs.get(0).contains("path=/api/chat"), "Expected matched route template in start log: " + reqLogs.get(0));
            assertTrue(reqLogs.get(1).contains("path=/api/chat"), "Expected matched route template in end log: " + reqLogs.get(1));

            for (RenderedLogEntry entry : allApplicationLogs()) {
                assertFalse(entry.renderedText().contains("sg-four-matrix"),
                        "Matrix parameter must not appear in any rendered application log: " + entry.renderedText());
            }
        }
    }

    @Test
    @Timeout(15)
    void doesNotLogQueryOrMatrixParametersInErrorLogsOrStackTraceWhenUpstreamIsDown() throws Exception {
        int port = upstreamServer.port();
        var uri = URI.create("http://127.0.0.1:" + gatewayPort() + "/api/chat;tag=sg-four-matrix?tag=sg-four-down");

        try (var client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()) {
            stopStubUpstream();
            var downResponse = client.send(HttpRequest.newBuilder(uri).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(500, downResponse.statusCode());
            List<String> ids = downResponse.headers().allValues(RequestTracingGlobalFilter.REQUEST_ID_HEADER);
            assertEquals(1, ids.size(), "Expected single X-Request-Id header on error response");
            String requestId = ids.getFirst();

            awaitCondition("tracing end log and error log for failed upstream request",
                    () -> logsForRequest(requestId).size() == 2
                            && allApplicationLogs().stream().anyMatch(e -> e.level() == Level.ERROR));

            String endLog = logsForRequest(requestId).get(1);
            assertTrue(endLog.contains("status=500") || endLog.contains("status=unknown"),
                    "Expected status=500 or unknown on error end log: " + endLog);
            assertTrue(endLog.contains("signal=onError"), "Expected signal=onError on upstream failure: " + endLog);

            for (RenderedLogEntry entry : allApplicationLogs()) {
                String rendered = entry.renderedText();
                assertFalse(rendered.contains("sg-four-down"),
                        "Query parameter must not appear in error message or stacktrace: " + rendered);
                assertFalse(rendered.contains("sg-four-matrix"),
                        "Matrix parameter must not appear in error message or stacktrace: " + rendered);
            }

            List<RenderedLogEntry> errorLogs = allApplicationLogs().stream()
                    .filter(e -> e.level() == Level.ERROR)
                    .toList();
            assertFalse(errorLogs.isEmpty(), "Error logging must remain active for troubleshooting");
            assertTrue(errorLogs.stream().anyMatch(e -> e.renderedText().contains(requestId)
                            && e.renderedText().contains("errorType=")
                            && e.renderedText().contains("status=500")),
                    "Error log should retain requestId, errorType, and status for troubleshooting: " + errorLogs);
        } finally {
            if (upstreamServer == null || upstreamServer.isDisposed()) {
                upstreamServer = startStubUpstream(port);
            }
        }
    }

    @Test
    @Timeout(15)
    void failsWhenUpstreamStopsAndRecoversWithoutRestartingGateway() throws Exception {
        int port = upstreamServer.port();
        var uri = URI.create("http://127.0.0.1:" + gatewayPort() + "/api/chat");

        try (var client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()) {
            stopStubUpstream();
            var downResponse = client.send(HttpRequest.newBuilder(uri).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertNotEquals(200, downResponse.statusCode());
            assertTrue(downResponse.statusCode() >= 500,
                    "Expected 5xx when upstream is unavailable, got " + downResponse.statusCode());

            awaitCondition("error end log when upstream is down",
                    () -> allTracingLogs().stream().anyMatch(m -> m.contains("gateway.request.end") && m.contains("signal=onError")));
            String errorEndLog = allTracingLogs().stream()
                    .filter(m -> m.contains("gateway.request.end") && m.contains("signal=onError"))
                    .findFirst()
                    .orElseThrow();
            assertTrue(errorEndLog.contains("status=unknown") || errorEndLog.contains("status=500"),
                    "Expected status=unknown or 500 on upstream connect failure, got: " + errorEndLog);

            upstreamServer = startStubUpstream(port);
            var recovered = readAllEvents(client, uri, () -> {}, new AtomicLong());
            assertEquals(STUB_CHUNKS, recovered.events());
            awaitCondition("complete end log after recovery",
                    () -> logsForRequest(recovered.requestId()).stream()
                            .anyMatch(m -> m.contains("gateway.request.end") && m.contains("status=200") && m.contains("signal=onComplete")));
        } finally {
            if (upstreamServer == null || upstreamServer.isDisposed()) {
                upstreamServer = startStubUpstream(port);
            }
        }
    }

    @Test
    @Timeout(15)
    void cancelsStreamMidFlightPropagatesToUpstreamAndDoesNotImpactConcurrentClient() throws Exception {
        var uri = URI.create("http://127.0.0.1:" + gatewayPort() + "/api/chat");
        var healthyFirstEvent = new CountDownLatch(1);

        try (var client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()) {
            var healthyFuture = CompletableFuture.supplyAsync(() ->
                    readAllEvents(client, uri, healthyFirstEvent::countDown, new AtomicLong()));

            assertTrue(healthyFirstEvent.await(5, TimeUnit.SECONDS),
                    "Healthy concurrent stream did not receive its first complete SSE event in time");

            String abortedRequestId = null;
            try (var socket = new Socket("127.0.0.1", gatewayPort())) {
                socket.setSoTimeout(5000);
                var writer = new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8);
                writer.write("GET /api/chat HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n");
                writer.flush();

                var reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                String statusLine = reader.readLine();
                assertNotNull(statusLine);
                assertTrue(statusLine.contains("200"), "Expected HTTP 200 status line, got: " + statusLine);

                String line;
                while ((line = reader.readLine()) != null && !line.isEmpty()) {
                    if (line.regionMatches(true, 0, RequestTracingGlobalFilter.REQUEST_ID_HEADER + ":", 0,
                            RequestTracingGlobalFilter.REQUEST_ID_HEADER.length() + 1)) {
                        abortedRequestId = line.substring(line.indexOf(':') + 1).trim();
                    }
                }
                assertNotNull(abortedRequestId, "Expected X-Request-Id response header on aborted stream");

                boolean sawFirstData = false;
                while ((line = reader.readLine()) != null) {
                    if ("data:chunk-1".equals(line)) {
                        sawFirstData = true;
                    } else if (sawFirstData && line.isEmpty()) {
                        break;
                    }
                }
                assertTrue(sawFirstData, "Expected aborted client to receive first SSE chunk before disconnecting");
            }

            String finalAbortedId = abortedRequestId;
            awaitCondition("end log for client-aborted stream",
                    () -> logsForRequest(finalAbortedId).stream().anyMatch(m -> m.contains("gateway.request.end")));

            List<String> abortedLogs = logsForRequest(finalAbortedId);
            assertEquals(2, abortedLogs.size());
            String abortedEndLog = abortedLogs.get(1);
            assertTrue(abortedEndLog.contains("signal=cancel") || abortedEndLog.contains("signal=onError"),
                    "Expected cancel or onError signal on client disconnect, got: " + abortedEndLog);

            awaitCondition("upstream cancellation for aborted request ID",
                    () -> CANCELLED_UPSTREAM_REQUEST_IDS.contains(finalAbortedId));

            var healthyResult = healthyFuture.get(10, TimeUnit.SECONDS);
            assertEquals(STUB_CHUNKS, healthyResult.events());
            assertNotEquals(finalAbortedId, healthyResult.requestId());
            assertFalse(CANCELLED_UPSTREAM_REQUEST_IDS.contains(healthyResult.requestId()),
                    "Healthy concurrent stream must not be marked cancelled at upstream");
            awaitCondition("complete end log for concurrent healthy stream",
                    () -> logsForRequest(healthyResult.requestId()).stream()
                            .anyMatch(m -> m.contains("gateway.request.end") && m.contains("status=200") && m.contains("signal=onComplete")));
        }
    }

    private static StreamResult readAllEvents(
            HttpClient client,
            URI uri,
            Runnable onFirstCompleteEvent,
            AtomicLong finishedNanos) {
        try {
            var response = client.send(HttpRequest.newBuilder(uri).GET().build(), HttpResponse.BodyHandlers.ofLines());
            assertEquals(200, response.statusCode());
            List<String> ids = response.headers().allValues(RequestTracingGlobalFilter.REQUEST_ID_HEADER);
            assertEquals(1, ids.size(), "Expected single X-Request-Id header on response");
            String requestId = ids.getFirst();

            var received = new ArrayList<String>();
            try (var body = response.body()) {
                var lines = body.iterator();
                boolean firstEventNotified = false;
                boolean sawDataInCurrentEvent = false;
                while (lines.hasNext()) {
                    String line = lines.next();
                    if (line.startsWith("data:")) {
                        received.add(line.substring("data:".length()));
                        sawDataInCurrentEvent = true;
                    } else if (line.isEmpty() && sawDataInCurrentEvent) {
                        sawDataInCurrentEvent = false;
                        if (!firstEventNotified) {
                            firstEventNotified = true;
                            onFirstCompleteEvent.run();
                        }
                    }
                }
            }
            finishedNanos.set(System.nanoTime());
            return new StreamResult(requestId, received);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
