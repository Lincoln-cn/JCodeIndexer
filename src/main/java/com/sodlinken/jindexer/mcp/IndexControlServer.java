package com.sodlinken.jindexer.mcp;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.sodlinken.jindexer.indexer.ProjectBusyException;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 本地索引控制面：只监听回环地址（127.0.0.1 随机端口）的轻量 HTTP 服务。
 * <p>
 * 供本地 IDE 插件 / 控制台面板查询状态、触发重建索引。所有请求都只转发给
 * {@link IndexControlApi}（由 {@link McpServer} 实现），因此与 MCP 工具共享同一套
 * 项目解析、任务表和索引器，不产生第二个后台索引进程。
 * </p>
 * <h3>发现与鉴权</h3>
 * <ul>
 *   <li>启动后在 {@code <dataDir>/control.json} 原子写入：{@code service}、
 *       {@code protocol_version}、{@code version}、{@code host}、{@code port}、
 *       {@code pid}、{@code token}、{@code started_at}、{@code started_at_ms}。</li>
 *   <li>每次随机生成 32 字节令牌（64 位十六进制），请求必须携带
 *       {@code Authorization: Bearer <token>}；不接受查询参数或 Cookie 里的令牌。</li>
 *   <li>正常关闭时仅当文件中的 token 仍属于本实例才删除控制文件。</li>
 * </ul>
 * <h3>HTTP 契约（全部为 JSON，UTF-8）</h3>
 * <ul>
 *   <li>{@code GET /v1/health} → 存活、版本、pid、协议版本</li>
 *   <li>{@code GET /v1/overview} → 进程级总览（与 MCP 项目状态同源）</li>
 *   <li>{@code GET /v1/status?project=&job_id=} → 项目状态/最新任务（参数可省略）</li>
 *   <li>{@code POST /v1/reindex}，body 可空或 {@code {"project":"..."}} →
 *       异步任务，立即返回 {@code {"status":"accepted","job":{...}}}</li>
 *   <li>{@code POST /v1/refresh}，body 可空或 {@code {"project":"..."}} →
 *       核心策略感知刷新（fresh 跳过 / stale 增量优先 / 需要时全量 / 复用进行中任务），
 *       返回 {@code status}（accepted|fresh|already_running|cooldown|manual_attention_required）、
 *       {@code decision}、{@code mode} 与可选 {@code job}</li>
 *   <li>{@code POST /v1/maintenance}，body {@code {"project":"...","action":"checkpoint_truncate"}}
 *       → 同步执行维护并返回回执（status=done|partial|failed）；项目忙时返回
 *       {@code 409 {"error":"project_busy","status":"busy","message":"..."}}</li>
 *   <li>错误统一为 {@code {"error":"code","message":"..."}}：401 unauthorized、
 *       400 bad_request、404 not_found、405 method_not_allowed、409 project_busy、
 *       413 payload_too_large、500 internal_error。</li>
 * </ul>
 */
public class IndexControlServer implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(IndexControlServer.class);

    /** 控制面协议版本，仅在契约不兼容变更时递增。 */
    public static final int PROTOCOL_VERSION = 1;
    /** 服务标识，写入控制文件与 /v1/health。 */
    public static final String SERVICE = "jcodeindex-control";
    /** 控制面请求体上限（字节）。 */
    public static final int MAX_BODY_BYTES = 256 * 1024;
    /** 只读查询（/v1/overview、/v1/status）的默认处理上限（毫秒）。#43：必须小于插件的 4000 ms 客户端超时。 */
    public static final long DEFAULT_READ_TIMEOUT_MS = 3_000L;

    private final IndexControlApi api;
    private final Path dataDir;
    private final Path controlFile;
    private final String token;
    private final long readTimeoutMs = Long.getLong("jcodeindex.control.readTimeoutMs", DEFAULT_READ_TIMEOUT_MS);
    private final long startedAtMs = System.currentTimeMillis();
    private final Gson gson = new GsonBuilder().serializeNulls().create();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private volatile HttpServer httpServer;
    private volatile ExecutorService executor;
    private volatile boolean started = false;

    public IndexControlServer(IndexControlApi api, Path dataDir) {
        this.api = Objects.requireNonNull(api, "api");
        this.dataDir = Objects.requireNonNull(dataDir, "dataDir");
        this.controlFile = dataDir.resolve("control.json");
        this.token = generateToken();
    }

    /**
     * 启动服务并写出控制文件。重复调用无效果；关闭后不允许再次启动。
     */
    public synchronized void start() throws IOException {
        if (started) {
            return;
        }
        if (closed.get()) {
            throw new IllegalStateException("控制面已关闭");
        }
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor();
        server.createContext("/", this::handle);
        server.setExecutor(exec);
        server.start();
        this.httpServer = server;
        this.executor = exec;
        this.started = true;
        try {
            writeControlFile();
        } catch (IOException | RuntimeException e) {
            close();
            throw e;
        }
        log.info("本地索引控制面已启动: http://127.0.0.1:{}，控制文件: {}", port(), controlFile);
    }

    /** 实际监听的端口；未启动时返回 -1。 */
    public int port() {
        HttpServer server = httpServer;
        return server == null ? -1 : server.getAddress().getPort();
    }

    /** 控制发现文件路径（{@code <dataDir>/control.json}）。 */
    public Path controlFile() {
        return controlFile;
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        HttpServer server = httpServer;
        if (server != null) {
            server.stop(0);
        }
        ExecutorService exec = executor;
        if (exec != null) {
            exec.shutdownNow();
        }
        removeOwnControlFile();
    }

    private void writeControlFile() throws IOException {
        Files.createDirectories(dataDir);
        JsonObject info = new JsonObject();
        info.addProperty("service", SERVICE);
        info.addProperty("protocol_version", PROTOCOL_VERSION);
        info.addProperty("version", api.version());
        info.addProperty("host", "127.0.0.1");
        info.addProperty("port", port());
        info.addProperty("pid", ProcessHandle.current().pid());
        info.addProperty("token", token);
        info.addProperty("started_at", Instant.ofEpochMilli(startedAtMs).toString());
        info.addProperty("started_at_ms", startedAtMs);

        Path tmp = dataDir.resolve("control.json.tmp-" + ProcessHandle.current().pid() + "-" + System.nanoTime());
        Files.writeString(tmp, gson.toJson(info), StandardCharsets.UTF_8,
            StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        try {
            try {
                Files.move(tmp, controlFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, controlFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private void removeOwnControlFile() {
        try {
            if (!Files.isRegularFile(controlFile)) {
                return;
            }
            JsonElement root = JsonParser.parseString(Files.readString(controlFile, StandardCharsets.UTF_8));
            if (!root.isJsonObject()) {
                return;
            }
            JsonElement fileToken = root.getAsJsonObject().get("token");
            if (fileToken != null && fileToken.isJsonPrimitive() && token.equals(fileToken.getAsString())) {
                Files.deleteIfExists(controlFile);
            }
        } catch (Exception e) {
            log.debug("清理控制文件时出现异常（忽略）: {}", e.toString());
        }
    }

    private void handle(HttpExchange exchange) {
        try {
            dispatch(exchange);
        } catch (PayloadTooLargeException e) {
            safeRespond(exchange, 413, error("payload_too_large", "请求体超过 " + MAX_BODY_BYTES + " 字节上限"));
        } catch (ProjectBusyException e) {
            safeRespond(exchange, 409, projectBusy(e.getMessage()));
        } catch (BadRequestException e) {
            safeRespond(exchange, 400, error("bad_request", e.getMessage()));
        } catch (IllegalArgumentException e) {
            safeRespond(exchange, 400, error("bad_request", e.getMessage()));
        } catch (Exception e) {
            log.warn("控制面请求处理异常: {}", e.toString());
            safeRespond(exchange, 500, error("internal_error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        } finally {
            exchange.close();
        }
    }

    private void dispatch(HttpExchange exchange) throws Exception {
        if (!authorized(exchange)) {
            respondJson(exchange, 401, error("unauthorized", "缺少或无效的 Bearer 令牌"));
            return;
        }
        String path = exchange.getRequestURI().getPath();
        switch (path) {
            case "/v1/health" -> {
                if (!requireMethod(exchange, "GET")) return;
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("ok", true);
                out.put("service", SERVICE);
                out.put("version", api.version());
                out.put("protocol_version", PROTOCOL_VERSION);
                out.put("pid", ProcessHandle.current().pid());
                out.put("started_at_ms", startedAtMs);
                respondJson(exchange, 200, out);
            }
            case "/v1/overview" -> {
                if (!requireMethod(exchange, "GET")) return;
                handleApiBounded(exchange, api::overview);
            }
            case "/v1/status" -> {
                if (!requireMethod(exchange, "GET")) return;
                Map<String, String> query = parseQuery(exchange.getRequestURI().getRawQuery());
                String project = nullIfBlank(query.get("project"));
                String jobId = nullIfBlank(query.get("job_id"));
                handleApiBounded(exchange, () -> api.status(project, jobId));
            }
            case "/v1/reindex" -> {
                if (!requireMethod(exchange, "POST")) return;
                String project = readProjectFromBody(exchange);
                handleApi(exchange, () -> api.reindex(project));
            }
            case "/v1/refresh" -> {
                if (!requireMethod(exchange, "POST")) return;
                String project = readProjectFromBody(exchange);
                handleApi(exchange, () -> api.refresh(project));
            }
            case "/v1/maintenance" -> {
                if (!requireMethod(exchange, "POST")) return;
                MaintenanceRequest request = readMaintenanceRequest(exchange);
                String project = request == null ? null : request.project();
                String action = request == null ? null : request.action();
                handleApi(exchange, () -> api.maintenance(project, action));
            }
            default -> respondJson(exchange, 404, error("not_found", "未知路径: " + path));
        }
    }

    /** {@code POST /v1/maintenance} 的请求体：action 必填，project 可省略（默认项目）。 */
    private record MaintenanceRequest(String project, String action) {
    }

    private MaintenanceRequest readMaintenanceRequest(HttpExchange exchange) throws IOException, BadRequestException, PayloadTooLargeException {
        JsonObject obj = readJsonObjectBody(exchange);
        if (obj == null) {
            throw new BadRequestException("请求体不能为空，需要 JSON 对象 {\"action\":\"checkpoint_truncate\"}");
        }
        JsonElement action = obj.get("action");
        if (action == null || action.isJsonNull() || !action.isJsonPrimitive() || !action.getAsJsonPrimitive().isString()) {
            throw new BadRequestException("action 必须是非空字符串（当前仅支持 checkpoint_truncate）");
        }
        String actionName = nullIfBlank(action.getAsString());
        if (actionName == null) {
            throw new BadRequestException("action 必须是非空字符串（当前仅支持 checkpoint_truncate）");
        }
        String project = null;
        JsonElement projectElement = obj.get("project");
        if (projectElement != null && !projectElement.isJsonNull()) {
            if (!projectElement.isJsonPrimitive() || !projectElement.getAsJsonPrimitive().isString()) {
                throw new BadRequestException("project 必须是字符串");
            }
            project = nullIfBlank(projectElement.getAsString());
        }
        return new MaintenanceRequest(project, actionName);
    }

    private boolean requireMethod(HttpExchange exchange, String expected) throws IOException {
        if (expected.equals(exchange.getRequestMethod())) {
            return true;
        }
        exchange.getResponseHeaders().set("Allow", expected);
        respondJson(exchange, 405, error("method_not_allowed", "该路径只支持 " + expected));
        return false;
    }

    private void handleApi(HttpExchange exchange, ApiCall call) throws IOException {
        try {
            Map<String, Object> result = call.run();
            respondJson(exchange, 200, result == null ? Map.of() : result);
        } catch (ProjectBusyException e) {
            respondJson(exchange, 409, projectBusy(e.getMessage()));
        } catch (IllegalArgumentException e) {
            respondJson(exchange, 400, error("bad_request", e.getMessage()));
        } catch (Exception e) {
            log.warn("控制面任务调用失败: {} {} - {}", exchange.getRequestMethod(), exchange.getRequestURI().getPath(), e.toString());
            respondJson(exchange, 500, error("internal_error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    /**
     * #43：只读查询有界执行。即使 API 实现被 SQLite 写锁拖住，也在 readTimeoutMs 内返回
     * {@code 503 {"error":"control_timeout",...}}，不再让插件的 HTTP 客户端无限等待到 4000 ms 超时。
     * 超时后 cancel(true) 中断等待中的虚拟线程。
     */
    private void handleApiBounded(HttpExchange exchange, ApiCall call) throws IOException {
        ExecutorService exec = executor;
        if (readTimeoutMs <= 0 || exec == null) {
            handleApi(exchange, call);
            return;
        }
        Future<Map<String, Object>> future;
        try {
            future = exec.submit(call::run);
        } catch (RejectedExecutionException e) {
            handleApi(exchange, call);
            return;
        }
        try {
            Map<String, Object> result = future.get(readTimeoutMs, TimeUnit.MILLISECONDS);
            respondJson(exchange, 200, result == null ? Map.of() : result);
        } catch (TimeoutException e) {
            future.cancel(true);
            log.warn("控制面只读查询超过 {} ms 未完成，快速失败: {} {}", readTimeoutMs,
                exchange.getRequestMethod(), exchange.getRequestURI().getPath());
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("error", "control_timeout");
            body.put("timeout_ms", readTimeoutMs);
            // 插件据此区分“核心活着但暂时繁忙/过载”与真正的控制面不可用；重试间隔建议 500 ms。
            body.put("retryable", true);
            body.put("retry_after_ms", 500);
            body.put("message", "控制面只读查询超过 " + readTimeoutMs
                + " ms 未完成（索引写入期间 SQLite 读锁可能被占用）；请稍后重试。");
            respondJson(exchange, 503, body);
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            respondJson(exchange, 503, error("control_timeout", "控制面请求被中断"));
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            if (cause instanceof ProjectBusyException pbe) {
                respondJson(exchange, 409, projectBusy(pbe.getMessage()));
            } else if (cause instanceof IllegalArgumentException iae) {
                respondJson(exchange, 400, error("bad_request", iae.getMessage()));
            } else {
                log.warn("控制面任务调用失败: {} {} - {}", exchange.getRequestMethod(), exchange.getRequestURI().getPath(), cause.toString());
                respondJson(exchange, 500, error("internal_error", cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage()));
            }
        }
    }

    /**
     * 读取请求体并解析为 JSON 对象；空请求体返回 {@code null}。
     * 超过 {@link #MAX_BODY_BYTES} 抛出 413，不是合法 JSON 或不是对象抛出 400。
     */
    private JsonObject readJsonObjectBody(HttpExchange exchange) throws IOException, BadRequestException, PayloadTooLargeException {
        byte[] body = exchange.getRequestBody().readNBytes(MAX_BODY_BYTES + 1);
        if (body.length > MAX_BODY_BYTES) {
            throw new PayloadTooLargeException();
        }
        String raw = new String(body, StandardCharsets.UTF_8);
        if (raw.isBlank()) {
            return null;
        }
        JsonElement parsed;
        try {
            parsed = JsonParser.parseString(raw);
        } catch (JsonParseException e) {
            throw new BadRequestException("请求体不是合法 JSON");
        }
        if (!parsed.isJsonObject()) {
            throw new BadRequestException("请求体必须是 JSON 对象");
        }
        return parsed.getAsJsonObject();
    }

    private String readProjectFromBody(HttpExchange exchange) throws IOException, BadRequestException, PayloadTooLargeException {
        JsonObject obj = readJsonObjectBody(exchange);
        if (obj == null) {
            return null;
        }
        JsonElement project = obj.get("project");
        if (project == null || project.isJsonNull()) {
            return null;
        }
        if (!project.isJsonPrimitive() || !project.getAsJsonPrimitive().isString()) {
            throw new BadRequestException("project 必须是字符串");
        }
        return nullIfBlank(project.getAsString());
    }

    private Map<String, String> parseQuery(String rawQuery) throws BadRequestException {
        Map<String, String> result = new HashMap<>();
        if (rawQuery == null || rawQuery.isEmpty()) {
            return result;
        }
        for (String pair : rawQuery.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String key = eq >= 0 ? pair.substring(0, eq) : pair;
            String value = eq >= 0 ? pair.substring(eq + 1) : "";
            try {
                result.put(URLDecoder.decode(key, StandardCharsets.UTF_8), URLDecoder.decode(value, StandardCharsets.UTF_8));
            } catch (IllegalArgumentException e) {
                throw new BadRequestException("查询参数不是合法的 URL 编码");
            }
        }
        return result;
    }

    private boolean authorized(HttpExchange exchange) {
        String header = exchange.getRequestHeaders().getFirst("Authorization");
        if (header == null || !header.startsWith("Bearer ")) {
            return false;
        }
        String supplied = header.substring("Bearer ".length()).trim();
        return MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8), supplied.getBytes(StandardCharsets.UTF_8));
    }

    private void respondJson(HttpExchange exchange, int status, Object payload) throws IOException {
        byte[] bytes = gson.toJson(payload).getBytes(StandardCharsets.UTF_8);
        Headers headers = exchange.getResponseHeaders();
        headers.set("Content-Type", "application/json; charset=utf-8");
        headers.set("Cache-Control", "no-store");
        headers.set("X-Content-Type-Options", "nosniff");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private void safeRespond(HttpExchange exchange, int status, Object payload) {
        try {
            respondJson(exchange, status, payload);
        } catch (Exception e) {
            log.debug("控制面响应写出失败（可能已开始发送）: {}", e.toString());
        }
    }

    private static Map<String, Object> projectBusy(String message) {
        Map<String, Object> out = error("project_busy", message);
        out.put("status", "busy");
        return out;
    }

    private static Map<String, Object> error(String code, String message) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("error", code);
        if (message != null) {
            out.put("message", message);
        }
        return out;
    }

    private static String nullIfBlank(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String generateToken() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    @FunctionalInterface
    private interface ApiCall {
        Map<String, Object> run() throws Exception;
    }

    private static final class BadRequestException extends Exception {
        BadRequestException(String message) {
            super(message);
        }
    }

    private static final class PayloadTooLargeException extends Exception {
    }
}
