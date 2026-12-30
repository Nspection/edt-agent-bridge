package com.codepilot1c.core.mcp.host.transport;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

import com.codepilot1c.core.evaluation.trace.AgentTraceSession;
import com.codepilot1c.core.evaluation.trace.TraceEventType;
import com.google.gson.Gson;
import com.google.gson.JsonSyntaxException;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import com.codepilot1c.core.logging.LogSanitizer;
import com.codepilot1c.core.logging.VibeLogger;
import com.codepilot1c.core.mcp.host.IMcpHostTransport;
import com.codepilot1c.core.mcp.host.McpHostRequestRouter;
import com.codepilot1c.core.mcp.host.McpReadiness;
import com.codepilot1c.core.mcp.host.session.McpHostSession;
import com.codepilot1c.core.mcp.model.McpError;
import com.codepilot1c.core.mcp.model.McpMessage;

/**
 * Embedded HTTP endpoint for inbound MCP requests.
 */
public class McpHostHttpTransport implements IMcpHostTransport {

    private static final VibeLogger.CategoryLogger LOG = VibeLogger.forClass(McpHostHttpTransport.class);

    private final String bindAddress;
    private final int port;
    private final McpBearerAuthorization authorization;
    private final McpHostRequestRouter router;
    private final com.codepilot1c.core.mcp.host.McpHostConfig.AuthMode authMode;
    private final Duration sessionIdleTimeout;
    private final Clock clock;
    private final Gson gson = new com.google.gson.GsonBuilder().setObjectToNumberStrategy(com.google.gson.ToNumberPolicy.BIG_DECIMAL).create();
    private final Map<String, McpHostSession> sessions = new ConcurrentHashMap<>();
    private final McpHostOriginPolicy originPolicy;

    static final int MAX_REQUEST_BYTES = 16 * 1024 * 1024;
    private java.util.concurrent.ExecutorService requestExecutor;
    static final int WORK_LIMIT = 4;
    private static final Duration DEFAULT_IO_TIMEOUT = Duration.ofSeconds(10);
    private final Duration ioTimeout;
    private java.util.concurrent.ScheduledThreadPoolExecutor ioDeadlines;
    private final ThreadLocal<McpHttpIoDeadline> requestDeadline = new ThreadLocal<>();
    private final java.util.concurrent.atomic.LongAdder requestTimeouts = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder responseTimeouts = new java.util.concurrent.atomic.LongAdder();
    private volatile java.util.concurrent.ExecutorService toolExecutor;
    private final java.util.concurrent.atomic.LongAdder admitted = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder rejected = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder routed = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder written = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder disconnected = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder writeErrors = new java.util.concurrent.atomic.LongAdder();
    private HttpServer server;
    private ScheduledExecutorService sessionCleanupExecutor;
    private volatile boolean running;

    public McpHostHttpTransport(String bindAddress, int port, McpBearerAuthorization authorization,
            McpHostRequestRouter router, com.codepilot1c.core.mcp.host.McpHostConfig.AuthMode authMode) {
        this(bindAddress, port, authorization, router, authMode,
                Duration.ofSeconds(com.codepilot1c.core.mcp.host.McpHostConfig.DEFAULT_SESSION_IDLE_TIMEOUT_SECONDS));
    }

    /**
     * Creates a transport with a bounded lifetime for inactive HTTP sessions.
     */
    public McpHostHttpTransport(String bindAddress, int port, McpBearerAuthorization authorization,
            McpHostRequestRouter router, com.codepilot1c.core.mcp.host.McpHostConfig.AuthMode authMode,
            Duration sessionIdleTimeout) {
        this(bindAddress, port, authorization, router, authMode, sessionIdleTimeout, Clock.systemUTC());
    }

    // Clock injection keeps session expiry deterministic in tests.


    McpHostHttpTransport(String bindAddress, int port, McpBearerAuthorization authorization,
            McpHostRequestRouter router, com.codepilot1c.core.mcp.host.McpHostConfig.AuthMode authMode,
            Duration sessionIdleTimeout, Clock clock) {
        this(bindAddress, port, authorization, router, authMode, sessionIdleTimeout, clock, DEFAULT_IO_TIMEOUT);
    }

    McpHostHttpTransport(String bindAddress, int port, McpBearerAuthorization authorization,
            McpHostRequestRouter router, com.codepilot1c.core.mcp.host.McpHostConfig.AuthMode authMode,
            Duration sessionIdleTimeout, Clock clock, Duration ioTimeout) {
        if (ioTimeout == null || ioTimeout.isNegative() || ioTimeout.isZero()) throw new IllegalArgumentException("Positive IO timeout required");
        this.ioTimeout = ioTimeout;
        this.bindAddress = bindAddress;
        this.originPolicy = new McpHostOriginPolicy(bindAddress);
        this.port = port;
        this.authorization = authorization;
        this.router = router;
        this.authMode = com.codepilot1c.core.mcp.host.McpHostConfig.AuthMode.BEARER_ONLY;
        this.sessionIdleTimeout = sessionIdleTimeout != null && !sessionIdleTimeout.isZero()
                && !sessionIdleTimeout.isNegative()
            ? sessionIdleTimeout
            : Duration.ofSeconds(com.codepilot1c.core.mcp.host.McpHostConfig.DEFAULT_SESSION_IDLE_TIMEOUT_SECONDS);
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    @Override
    public synchronized void start() {
        if (running) {
            return;
        }
        try {
            ioDeadlines = new java.util.concurrent.ScheduledThreadPoolExecutor(1, task -> {
                Thread thread = new Thread(task,"edt-mcp-http-deadline");thread.setDaemon(true);return thread;
            });
            ioDeadlines.setRemoveOnCancelPolicy(true);
            server = HttpServer.create(new InetSocketAddress(bindAddress, port), 0);
            toolExecutor = new java.util.concurrent.ThreadPoolExecutor(WORK_LIMIT, WORK_LIMIT, 0,
                    TimeUnit.SECONDS, new java.util.concurrent.SynchronousQueue<>(), task -> {
                        Thread thread = new Thread(task, "edt-mcp-tool-http");
                        thread.setDaemon(true);
                        return thread;
                    });
            server.createContext("/mcp", createMcpHandler()); //$NON-NLS-1$
            server.createContext("/health", exchange -> writeText(exchange, 200, "ok")); //$NON-NLS-1$ //$NON-NLS-2$
            server.createContext("/health/ready", new ReadinessHandler()); //$NON-NLS-1$
            server.createContext("/.well-known/", new NotFoundHandler()); //$NON-NLS-1$
            // Catch-all context to force JSON 404 for unknown endpoints (no HTML fallback).
            server.createContext("/", new NotFoundHandler()); //$NON-NLS-1$
            var requestIoScheduler = ioDeadlines;
            requestExecutor = new java.util.concurrent.ThreadPoolExecutor(16, 16, 60,
                    TimeUnit.SECONDS, new java.util.concurrent.ArrayBlockingQueue<>(16), task -> {
                        Thread thread = new Thread(task, "edt-mcp-http");
                        thread.setDaemon(true);
                        return thread;
                    }, (task, pool) -> {
                        // HttpServer submits an opaque task before an exchange is available.
                        // Backpressure the acceptor here rather than discard an admitted socket.
                        try {
                            while (running && !pool.isShutdown()) {
                                if (pool.getQueue().offer(task, 50, TimeUnit.MILLISECONDS)) return;
                            }
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        }
                        throw new java.util.concurrent.RejectedExecutionException("HTTP transport stopping");
                    }) {
                @Override protected void beforeExecute(Thread thread, Runnable task) {
                    super.beforeExecute(thread,task);
                    try {requestDeadline.set(new McpHttpIoDeadline(requestIoScheduler,ioTimeout,requestTimeouts::increment));}
                    catch (java.util.concurrent.RejectedExecutionException stopping) {requestDeadline.remove();}
                }
                @Override protected void afterExecute(Runnable task, Throwable failure) {
                    try {var deadline=requestDeadline.get();if(deadline!=null)deadline.close();}
                    finally {requestDeadline.remove();super.afterExecute(task,failure);}
                }
            };
            server.setExecutor(requestExecutor);
            running = true;
            com.codepilot1c.core.evaluation.trace.TraceStorage.warmUp();
            server.start();
            startSessionCleanup();
            LOG.info("MCP host HTTP transport started on %s:%d", bindAddress, Integer.valueOf(port)); //$NON-NLS-1$
        } catch (IOException | RuntimeException e) {
            stop();
            throw new IllegalStateException("Failed to start MCP host HTTP transport", e); //$NON-NLS-1$
        }
    }

    @Override
    public synchronized void stop() {
        running = false;
        stopSessionCleanup();
        if (server != null) {
            server.stop(0);
            server = null;
        }
        if (toolExecutor != null) {
            toolExecutor.shutdownNow();
            toolExecutor = null;
        }
        if (requestExecutor != null) {
            requestExecutor.shutdownNow();
            requestExecutor = null;
        }
        if (ioDeadlines != null) {ioDeadlines.shutdownNow();ioDeadlines=null;}
        sessions.values().forEach(session->{synchronized(session){session.retire();closeTraceSession(session);}});
        sessions.clear();
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public void close() {
        stop();
    }

    public List<McpHostSession> getSessionsSnapshot() {
        cleanupInactiveSessions();
        return new ArrayList<>(sessions.values());
    }

    /**
     * Returns the actual bound port, including when the transport was started
     * with port zero by an embedding test or launcher.
     */
    public synchronized int getBoundPort() {
        return server != null ? server.getAddress().getPort() : -1;
    }

    HttpHandler createMcpHandler() {
        return new McpHandler();
    }

    private final class ReadinessHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) { //$NON-NLS-1$
                writeJson(exchange, 405, Map.of("error", "method_not_allowed")); //$NON-NLS-1$ //$NON-NLS-2$
                return;
            }
            McpReadiness readiness = router.readiness();
            Map<String, Object> response = new LinkedHashMap<>(readiness.asHealthResponse());
            if (isAuthorized(exchange)) response.put("http_transport", transportMetrics());
            writeJson(exchange, readiness.ready() ? 200 : 503, response);
        }
    }



    private final class McpHandler implements HttpHandler {
        // A handler accepted by an older listener never dispatches on its replacement.
        private final java.util.concurrent.ExecutorService workers = toolExecutor;
        private final ScheduledExecutorService ioScheduler = ioDeadlines;
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String opId = LogSanitizer.newId("mcp-http"); //$NON-NLS-1$
            String requestMethod = null;
            String rpcMethod = null;
            String requestId = null;
            String sessionId = null;
            String remoteAddress = null;
            boolean handedOff = false;
            McpHostSession leasedSession = null;
            try {
                if (!originPolicy.allows(exchange.getRequestHeaders())) {
                    writeJson(exchange, 403, Map.of("error", "invalid_origin")); //$NON-NLS-1$ //$NON-NLS-2$
                    return;
                }
                requestMethod = exchange.getRequestMethod();
                remoteAddress = exchange.getRemoteAddress() != null
                        ? String.valueOf(exchange.getRemoteAddress())
                        : null;
                if (!isAuthorized(exchange)) {
                    writeUnauthorized(exchange);
                    return;
                }
                if (!"POST".equalsIgnoreCase(requestMethod) && !"DELETE".equalsIgnoreCase(requestMethod)) { //$NON-NLS-1$ //$NON-NLS-2$
                    exchange.getResponseHeaders().set("Allow", "POST, DELETE");
                    writeJson(exchange, 405, Map.of("error", "method_not_allowed")); //$NON-NLS-1$ //$NON-NLS-2$
                    return;
                }
                if (!hasSupportedProtocolVersion(exchange)) {
                    writeUnsupportedProtocolVersion(exchange);
                    return;
                }

                cleanupInactiveSessions();
                if ("DELETE".equalsIgnoreCase(requestMethod)) { //$NON-NLS-1$
                    deleteSession(exchange);
                    return;
                }

                String declaredLength = exchange.getRequestHeaders().getFirst("Content-Length");
                if (declaredLength != null && Long.parseLong(declaredLength) > MAX_REQUEST_BYTES) {
                    writeJson(exchange, 413, Map.of("error", "request_too_large", "max_bytes", MAX_REQUEST_BYTES));
                    return;
                }
                byte[] requestBytes = exchange.getRequestBody().readNBytes(MAX_REQUEST_BYTES + 1);
                if (requestBytes.length > MAX_REQUEST_BYTES) {
                    writeJson(exchange, 413, Map.of("error", "request_too_large", "max_bytes", MAX_REQUEST_BYTES));
                    return;
                }
                String body = new String(requestBytes, StandardCharsets.UTF_8);
                McpMessage request = gson.fromJson(body, McpMessage.class);
                rpcMethod = request != null ? request.getMethod() : null;
                requestId = request != null ? request.getId() : null;
                var readingDeadline = requestDeadline.get();
                if (readingDeadline != null && readingDeadline.expired()) return;
                String requestedSessionId = exchange.getRequestHeaders().getFirst("Mcp-Session-Id"); //$NON-NLS-1$
                sessionId = requestedSessionId;
                McpHostSession session;
                String responseSessionId;
                if (requestedSessionId != null && !requestedSessionId.isBlank()) {
                    session = sessions.get(requestedSessionId);
                    if (session == null) {
                        writeJson(exchange, 404, Map.of("error", "session_not_found")); //$NON-NLS-1$ //$NON-NLS-2$
                        return;
                    }
                    responseSessionId = requestedSessionId;
                } else {
                    if (request == null || !"initialize".equals(request.getMethod())) { //$NON-NLS-1$
                        writeJson(exchange, 400, Map.of("error", "session_required")); //$NON-NLS-1$ //$NON-NLS-2$
                        return;
                    }
                    session = createAndRegisterSession(exchange);
                    responseSessionId = session.getSessionId();
                }
                sessionId = responseSessionId;
                synchronized (session) {
                    // A DELETE or TTL cleanup may have removed the session after get().
                    if (sessions.get(responseSessionId) == session && session.acquireRequest()) {
                        leasedSession = session;
                        updateSessionRequestMetadata(session, exchange);
                    }
                }
                if (leasedSession == null) {
                    writeJson(exchange, 404, Map.of("error", "session_not_found"));
                    return;
                }
                exchange.getResponseHeaders().add("Mcp-Session-Id", responseSessionId);
                if (needsWorker(request)) {
                    if (readingDeadline != null && !readingDeadline.finish()) return;
                    try {
                        if (workers == null) throw new java.util.concurrent.RejectedExecutionException();
                        workers.execute(() -> {
                            try {
                                routeAndDeliver(exchange, request, session, opId, ioScheduler);
                            } catch (Exception failure) {
                                LOG.error("MCP HTTP worker failed before response delivery", failure);
                                try { writeJson(exchange, 500, Map.of("error", "internal_error")); }
                                catch (IOException ignored) { writeErrors.increment(); }
                            } finally {
                                finishExchange(exchange, session);
                            }
                        });
                        handedOff = true;
                    } catch (java.util.concurrent.RejectedExecutionException busy) {
                        rejected.increment();
                        if (request.isNotification()) {
                            writeJson(exchange, 503, Map.of("error", "server_busy"));
                        } else {
                            McpMessage response = new McpMessage();
                            response.setRawId(request.getRawId());
                            response.setError(new McpError(-32001, "Server busy; request not started",
                                    Map.of("reason", "server_busy", "execution_state", "not_started",
                                           "action_dispatched", false, "automatic_replay", false)));
                            sendRpcResponse(exchange, request, response, session, opId, ioScheduler);
                        }
                    }
                } else {
                    routeAndDeliver(exchange, request, session, opId, ioScheduler);
                }
            } catch (JsonSyntaxException e) {
                McpMessage error = new McpMessage();
                error.setError(new McpError(-32700, "Parse error", null)); //$NON-NLS-1$
                writeJson(exchange, 400, error);
            } catch (Exception e) {
                var deadline=requestDeadline.get();
                if(deadline!=null&&deadline.expired()) {LOG.info("[%s] MCP HTTP request/control IO deadline exceeded",opId);return;}
                LOG.error(String.format("[%s] Unhandled MCP HTTP handler error: " //$NON-NLS-1$
                        + "httpMethod=%s rpcMethod=%s requestId=%s sessionId=%s remote=%s", //$NON-NLS-1$
                        opId, logContext(requestMethod), logContext(rpcMethod), logContext(requestId),
                        logContext(sessionId), logContext(remoteAddress)), e);
                writeJson(exchange, 500, Map.of("error", "internal_error")); //$NON-NLS-1$ //$NON-NLS-2$
            } finally {
                if (!handedOff) finishExchange(exchange, leasedSession);
            }
        }
    }

    Map<String, Long> transportMetrics() {
        return Map.of("rpc_admitted", admitted.sum(), "overload_before_dispatch", rejected.sum(),
                "route_completed", routed.sum(), "response_written", written.sum(),
                "response_disconnected", disconnected.sum(), "response_write_error", writeErrors.sum(),
                "request_io_timeout", requestTimeouts.sum(), "response_io_timeout", responseTimeouts.sum());
    }

    private void finishExchange(HttpExchange exchange, McpHostSession session) {
        try {
            if (session != null) synchronized (session) {
                session.releaseRequest();
                if (session.retired()) closeTraceSession(session);
            }
        } finally { exchange.close(); }
    }

    private boolean needsWorker(McpMessage request) {
        if (request == null || request.getMethod() == null) return false;
        return switch (request.getMethod()) {
            case "tools/call" -> !(request.getParams() instanceof Map<?, ?> params
                    && "edt.status".equals(params.get("name"))
                    && (params.get("arguments") == null
                        || params.get("arguments") instanceof Map<?, ?> args && args.isEmpty()));
            case "tools/list", "resources/list", "resources/templates/list", "resources/read",
                    "prompts/list", "prompts/get" -> true;
            default -> false;
        };
    }

    private void routeAndDeliver(HttpExchange exchange, McpMessage request, McpHostSession session,
            String opId, ScheduledExecutorService ioScheduler) throws IOException {
        admitted.increment();
        McpMessage response = router.route(request, session);
        routed.increment();
        if (request != null && request.isNotification()) {
            exchange.sendResponseHeaders(202, -1);
            written.increment();
            return;
        }
        sendRpcResponse(exchange, request, response, session, opId, ioScheduler);
    }

    private void sendRpcResponse(HttpExchange exchange, McpMessage request, McpMessage response,
            McpHostSession session, String opId, ScheduledExecutorService ioScheduler) {
        String json = gson.toJson(response);
        String accept = exchange.getRequestHeaders().getFirst("Accept"); //$NON-NLS-1$
        boolean wantsSse = accept != null && accept.contains("text/event-stream"); //$NON-NLS-1$
        boolean initializeRequest = request != null && "initialize".equals(request.getMethod()); //$NON-NLS-1$

        byte[] bytes;
        if (wantsSse && !initializeRequest) {
            // Keep SSE framing for streamable-http clients.
            // Initialize remains plain JSON because some clients (Codex MCP)
            // reject SSE-framed initialize responses.
            String sse = "event: message\n" //$NON-NLS-1$
                    + "data: " + json + "\n\n"; //$NON-NLS-1$ //$NON-NLS-2$
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream"); //$NON-NLS-1$ //$NON-NLS-2$
            bytes = sse.getBytes(StandardCharsets.UTF_8);
        } else {
            exchange.getResponseHeaders().add("Content-Type", "application/json"); //$NON-NLS-1$ //$NON-NLS-2$
            bytes = json.getBytes(StandardCharsets.UTF_8);
        }
        deliverMcpResponse(exchange, bytes, opId, exchange.getRequestMethod(),
                request != null ? request.getMethod() : null, request != null ? request.getId() : null,
                session.getSessionId(), String.valueOf(exchange.getRemoteAddress()), ioScheduler);
    }

    /** The only phase where an expected client disconnect may be downgraded. */
    private void deliverMcpResponse(HttpExchange exchange, byte[] bytes, String opId,
            String requestMethod, String rpcMethod, String requestId, String sessionId,
            String remoteAddress, ScheduledExecutorService ioScheduler) {
        var deadline = responseDeadline(ioScheduler);
        try (deadline) {
            exchange.sendResponseHeaders(200, bytes.length);
            writeResponseBody(exchange, bytes);
            written.increment();
        } catch (Exception e) {
            if(deadline!=null&&deadline.expired()) {
                LOG.info("[%s] MCP HTTP response IO deadline exceeded: rpcMethod=%s",opId,logContext(rpcMethod));return;
            }
            IOException disconnect = McpHttpClientDisconnects.findExpected(e);
            if (disconnect != null) {
                disconnected.increment();
                LOG.info("[%s] MCP HTTP client disconnected before response completed: " //$NON-NLS-1$
                        + "httpMethod=%s rpcMethod=%s requestId=%s sessionId=%s remote=%s cause=%s", //$NON-NLS-1$
                        opId, logContext(requestMethod), logContext(rpcMethod), logContext(requestId),
                        logContext(sessionId), logContext(remoteAddress), disconnectSummary(disconnect));
                return;
            }
            writeErrors.increment();
            LOG.error(String.format("[%s] MCP HTTP response delivery error: " //$NON-NLS-1$
                    + "httpMethod=%s rpcMethod=%s requestId=%s sessionId=%s remote=%s", //$NON-NLS-1$
                    opId, logContext(requestMethod), logContext(rpcMethod), logContext(requestId),
                    logContext(sessionId), logContext(remoteAddress)), e);
        }
    }

    private McpHttpIoDeadline responseDeadline(ScheduledExecutorService scheduler) {
        if (scheduler == null || scheduler.isShutdown()) return null;
        try {return new McpHttpIoDeadline(scheduler,ioTimeout,responseTimeouts::increment);}
        catch (java.util.concurrent.RejectedExecutionException stopping) {return null;}
    }

    void writeResponseBody(HttpExchange exchange, byte[] bytes) throws IOException {
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static String logContext(Object value) {
        String singleLine = (value != null ? String.valueOf(value) : "[null]") //$NON-NLS-1$
                .replace('\r', ' ').replace('\n', ' ');
        return LogSanitizer.redactSecrets(LogSanitizer.truncate(singleLine, LogSanitizer.PATH_MAX_LENGTH));
    }

    private static String disconnectSummary(IOException disconnect) {
        String message = disconnect.getMessage();
        return logContext(disconnect.getClass().getSimpleName()
                + (message == null || message.isBlank() ? "" : ": " + message)); //$NON-NLS-1$ //$NON-NLS-2$
    }











    private final class NotFoundHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            writeJson(exchange, 404, Map.of("error", "not_found")); //$NON-NLS-1$ //$NON-NLS-2$
        }
    }

    private boolean hasSupportedProtocolVersion(HttpExchange exchange) {
        String protocolVersion = exchange.getRequestHeaders().getFirst("MCP-Protocol-Version"); //$NON-NLS-1$
        return protocolVersion == null || protocolVersion.isBlank()
            || McpHostRequestRouter.isSupportedProtocolVersion(protocolVersion);
    }

    private void writeUnsupportedProtocolVersion(HttpExchange exchange) throws IOException {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("error", "unsupported_protocol_version"); //$NON-NLS-1$ //$NON-NLS-2$
        error.put("message", "Unsupported MCP-Protocol-Version"); //$NON-NLS-1$ //$NON-NLS-2$
        error.put("supported", McpHostRequestRouter.supportedProtocolVersions()); //$NON-NLS-1$
        writeJson(exchange, 400, error);
    }

    private void deleteSession(HttpExchange exchange) throws IOException {
        String sessionId = exchange.getRequestHeaders().getFirst("Mcp-Session-Id"); //$NON-NLS-1$
        if (sessionId == null || sessionId.isBlank()) {
            writeJson(exchange, 400, Map.of("error", "missing_session_id")); //$NON-NLS-1$ //$NON-NLS-2$
            return;
        }
        McpHostSession session = sessions.get(sessionId);
        if (session == null) {
            writeJson(exchange, 404, Map.of("error", "session_not_found")); //$NON-NLS-1$ //$NON-NLS-2$
            return;
        }
        synchronized (session) {
            if (!sessions.remove(sessionId, session)) {
                writeJson(exchange, 404, Map.of("error", "session_not_found")); //$NON-NLS-1$ //$NON-NLS-2$
                return;
            }
            session.retire();closeTraceSession(session);
        }
        exchange.sendResponseHeaders(204, -1);
        exchange.close();
    }

    private synchronized void startSessionCleanup() {
        if (sessionCleanupExecutor != null) {
            return;
        }
        ThreadFactory threadFactory = runnable -> {
            Thread thread = new Thread(runnable, "mcp-session-cleanup"); //$NON-NLS-1$
            thread.setDaemon(true);
            return thread;
        };
        sessionCleanupExecutor = Executors.newSingleThreadScheduledExecutor(threadFactory);
        long intervalMillis = Math.max(10L, sessionIdleTimeout.toMillis() / 2L);
        sessionCleanupExecutor.scheduleWithFixedDelay(this::cleanupInactiveSessions,
                intervalMillis, intervalMillis, TimeUnit.MILLISECONDS);
    }

    private synchronized void stopSessionCleanup() {
        if (sessionCleanupExecutor != null) {
            sessionCleanupExecutor.shutdownNow();
            sessionCleanupExecutor = null;
        }
    }

    void cleanupInactiveSessions() {
        Instant cutoff = clock.instant().minus(sessionIdleTimeout);
        for (Map.Entry<String, McpHostSession> entry : sessions.entrySet()) {
            McpHostSession session = entry.getValue();
            Instant observedActivity = session.getLastActivityAt();
            long observedActivityVersion = session.getActivityVersion();
            if (observedActivity.isAfter(cutoff)) {
                continue;
            }
            synchronized (session) {
                // A touch after this pass observed the session wins over expiry.
                if (session.activeRequests()==0 && observedActivityVersion == session.getActivityVersion()
                        && observedActivity.equals(session.getLastActivityAt())
                        && sessions.remove(entry.getKey(), session)) {
                    session.retire();closeTraceSession(session);
                }
            }
        }
    }

    private McpHostSession createSession(String sessionId, HttpExchange exchange) {
        McpHostSession session = new McpHostSession(sessionId, clock);
        session.setTransport("http"); //$NON-NLS-1$
        session.setRemoteAddress(exchange != null && exchange.getRemoteAddress() != null
                ? String.valueOf(exchange.getRemoteAddress())
                : null);
        session.setLastRequestPath(exchange != null && exchange.getRequestURI() != null
                ? exchange.getRequestURI().getPath()
                : null);
        AgentTraceSession traceSession = AgentTraceSession.startMcpSession(
                session.getSessionId(),
                session.getTransport(),
                session.getRemoteAddress(),
                session.getLastRequestPath());
        session.setTraceSession(traceSession);
        if (traceSession != null) {
            Map<String, Object> payload = new HashMap<>();
            payload.put("transport", session.getTransport()); //$NON-NLS-1$
            payload.put("remote_address", session.getRemoteAddress()); //$NON-NLS-1$
            payload.put("request_path", session.getLastRequestPath()); //$NON-NLS-1$
            traceSession.writeMcpEvent(TraceEventType.MCP_SESSION_CREATED, null, payload);
        }
        return session;
    }

    /**
     * Registers a newly generated session before accepting work for it. UUID
     * collisions are vanishingly unlikely, but an instance that loses a
     * putIfAbsent race is closed before a new id is tried.
     */
    private McpHostSession createAndRegisterSession(HttpExchange exchange) {
        while (true) {
            McpHostSession session = createSession(null, exchange);
            if (sessions.putIfAbsent(session.getSessionId(), session) == null) {
                return session;
            }
            closeTraceSession(session);
        }
    }

    private void updateSessionRequestMetadata(McpHostSession session, HttpExchange exchange) {
        if (session == null || exchange == null) {
            return;
        }
        session.setLastRequestPath(exchange.getRequestURI() != null ? exchange.getRequestURI().getPath() : null);
        session.setRemoteAddress(exchange.getRemoteAddress() != null ? String.valueOf(exchange.getRemoteAddress()) : null);
        session.touch();
        session.incrementRequestCount();
    }

    private void closeTraceSession(McpHostSession session) {
        if (session == null || session.activeRequests()!=0 || session.getTraceSession() == null) {
            return;
        }
        Map<String, Object> payload = new HashMap<>();
        payload.put("request_count", Long.valueOf(session.getRequestCount())); //$NON-NLS-1$
        payload.put("client_name", session.getClientName()); //$NON-NLS-1$
        payload.put("client_version", session.getClientVersion()); //$NON-NLS-1$
        session.getTraceSession().writeMcpEvent(TraceEventType.MCP_SESSION_CLOSED, null, payload);
        session.getTraceSession().markCompleted("STOPPED", null);
        session.setTraceSession(null); //$NON-NLS-1$
    }

    private boolean isAuthorized(HttpExchange exchange) { return authorization.isAuthorized(exchange.getRequestHeaders()); }

    private void writeUnauthorized(HttpExchange exchange) throws IOException {
        exchange.getResponseHeaders().add("WWW-Authenticate", authorization.buildWwwAuthenticateHeader()); //$NON-NLS-1$
        writeJson(exchange, 401, Map.of( //$NON-NLS-1$
            "error", "unauthorized", //$NON-NLS-1$ //$NON-NLS-2$
            "error_description", "Bearer token is missing, invalid or expired")); //$NON-NLS-1$ //$NON-NLS-2$
    }

    private boolean isLoopback(HttpExchange exchange) {
        try {
            var address = exchange.getRemoteAddress();
            if (address == null || address.getAddress() == null) {
                return false;
            }
            return address.getAddress().isLoopbackAddress();
        } catch (Exception e) {
            return false;
        }
    }

    private Map<String, String> parseUrlEncoded(String raw) {
        Map<String, String> out = new HashMap<>();
        if (raw == null || raw.isBlank()) {
            return out;
        }
        String[] pairs = raw.split("&"); //$NON-NLS-1$
        for (String pair : pairs) {
            if (pair.isBlank()) {
                continue;
            }
            int separator = pair.indexOf('=');
            String rawKey = separator >= 0 ? pair.substring(0, separator) : pair;
            String rawValue = separator >= 0 ? pair.substring(separator + 1) : ""; //$NON-NLS-1$
            String key = URLDecoder.decode(rawKey, StandardCharsets.UTF_8);
            String value = URLDecoder.decode(rawValue, StandardCharsets.UTF_8);
            out.put(key, value);
        }
        return out;
    }



    private void writeJson(HttpExchange exchange, int status, Object payload) throws IOException {
        byte[] bytes = gson.toJson(payload).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8"); //$NON-NLS-1$ //$NON-NLS-2$
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private void writeText(HttpExchange exchange, int status, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "text/plain; charset=utf-8"); //$NON-NLS-1$ //$NON-NLS-2$
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }
}
