package cn.m4gic7.baton;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Codex App Server 的同步执行适配器。
 * <p>进程按需启动并在多轮调用间复用；每次 {@link #run(RunRequest)} 仍会等待本轮结束后才返回。
 * 每条连接有独立的 stdout 读取线程，{@code slot} 保证同一时刻只有一个调用消费响应和事件。
 * </p>
 */
public final class CodexRunner implements Runner {
    /** Codex 可执行文件及其前置参数；启动时会追加 app-server 参数。 */
    private final List<String> command;
    /** 一次完整协议操作的总超时时间，包含握手、RPC 响应和轮次事件等待。 */
    private final Duration timeout;
    /** JSON-RPC 帧的序列化与解析器。 */
    private final ObjectMapper mapper;
    /** 只串行业务操作，读取线程无需获取该锁。 */
    private final ReentrantLock slot = new ReentrantLock();
    /** 当前复用的子进程连接；连接异常或超时后会丢弃，下一次调用再创建。 */
    private CodexAppServer server;
    /** close() 后不可逆地置为 true，阻止后续调用重新启动子进程。 */
    private boolean closed;

    /**
     * 创建 Codex Runner。
     * @param binary Codex CLI 可执行文件名或绝对路径
     * @param timeout 单次操作的超时时间，必须大于零
     * @param mapper 用于处理 App Server JSON-RPC 消息的 Jackson 映射器
     */
    public CodexRunner(String binary, Duration timeout, ObjectMapper mapper) {
        this(List.of(binary), timeout, mapper);
    }

    CodexRunner(List<String> command, Duration timeout, ObjectMapper mapper) {
        this.command = List.copyOf(command);
        if (timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("Expected a positive Codex timeout");
        }
        this.timeout = timeout;
        this.mapper = Objects.requireNonNull(mapper);
    }

    /**
     * 同步提交一轮提示词，并等待该轮完成。
     * 空 sessionId 会创建新会话；传入已有 ID 则恢复该会话。发生超时或协议错误时不会自动重发，
     * 因为此时无法判断服务端是否已经执行了本轮。
     */
    @Override
    public RunnerReply run(RunRequest request) throws IOException, InterruptedException {
        if (request == null || !present(request.getPrompt()) || request.getCwd() == null
                || !Files.isDirectory(request.getCwd())) {
            throw new IllegalArgumentException("Expected an existing directory and a nonempty prompt");
        }
        String cwd = request.getCwd().toRealPath().toString();
        return execute(rpc -> runTurn(rpc, request, cwd));
    }

    /** 负责一次具体对话轮次；execute 只负责锁、超时和失败后的连接回收。 */
    private RunnerReply runTurn(CodexAppServer rpc, RunRequest request, String cwd) throws IOException {
        ObjectNode options = mapper.createObjectNode().put("cwd", cwd)
                .put("sandbox", "read-only").put("approvalPolicy", "never");
        if (present(request.getModel())) {
            options.put("model", request.getModel());
        }
        String threadId = rpc.attach(request.getSessionId(), options);

        ObjectNode params = mapper.createObjectNode().put("threadId", threadId).put("cwd", cwd)
                .put("approvalPolicy", "never");
        params.putObject("sandboxPolicy").put("type", "readOnly").put("networkAccess", false);
        params.putArray("input").addObject().put("type", "text").put("text", request.getPrompt())
                .putArray("text_elements");
        if (present(request.getModel())) {
            params.put("model", request.getModel());
        }
        if (present(request.getEffort())) {
            params.put("effort", request.getEffort());
        }

        JsonNode started = rpc.request("turn/start", params);
        String turnId = CodexAppServer.requiredId(started.path("turn"), "turn/start");
        return awaitReply(rpc, threadId, turnId);
    }

    /**
     * 读取通知直到目标轮次结束，只接纳当前 threadId 与 turnId 的消息。
     * 进度 commentary 不作为最终答复；若服务端只在完成事件中附带消息，则从 turn.items 兜底读取。
     */
    private RunnerReply awaitReply(CodexAppServer rpc, String threadId, String turnId) throws IOException {
        String text = "";
        while (true) {
            JsonNode event = rpc.nextTurnEvent();
            JsonNode params = event.path("params");
            if (!threadId.equals(params.path("threadId").asText())) {
                continue;
            }
            String method = event.path("method").asText();
            if ("turn/completed".equals(method)) {
                JsonNode turn = params.path("turn");
                if (!turnId.equals(turn.path("id").asText())) {
                    continue;
                }
                String status = turn.path("status").asText();
                if (!"completed".equals(status)) {
                    throw new IOException("Codex turn " + status + ": " + turn.at("/error/message").asText("no details"));
                }
                // 完成通知不一定携带 items；优先使用实时收到的 item/completed。
                if (text.isBlank()) {
                    for (JsonNode item : turn.path("items")) {
                        if (isReply(item)) {
                            text = item.path("text").asText();
                        }
                    }
                }
                if (text.isBlank()) {
                    throw new IOException("Codex completed the turn without an assistant reply");
                }
                return new RunnerReply(threadId, text);
            }
            if (!turnId.equals(params.path("turnId").asText())) {
                continue;
            }
            if ("error".equals(method) && !params.path("willRetry").asBoolean()) {
                throw new IOException("Codex turn failed: " + params.at("/error/message").asText("no details"));
            }
            if (isReply(params.path("item"))) {
                text = params.at("/item/text").asText();
            }
        }
    }

    /** agentMessage 中排除 commentary，避免把过程说明当作最终答复。 */
    private static boolean isReply(JsonNode item) {
        return "agentMessage".equals(item.path("type").asText())
                && !"commentary".equals(item.path("phase").asText());
    }

    /** 判断可选字符串是否包含实际内容。 */
    private static boolean present(String value) {
        return value != null && !value.isBlank();
    }

    /**
     * 分页读取 Codex 当前可用模型，隐藏模型不暴露给调用方。
     * 重复游标视为协议异常，避免服务端异常时无限循环。
     */
    @Override
    public RunnerModelCatalog getModelCatalog() throws IOException, InterruptedException {
        return execute(rpc -> loadModelCatalog(rpc));
    }

    /** 通过当前连接完整读取模型目录的所有分页。 */
    private RunnerModelCatalog loadModelCatalog(CodexAppServer rpc) throws IOException {
        List<RunnerModel> models = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        ObjectNode params = mapper.createObjectNode().put("includeHidden", false);
        while (true) {
            JsonNode page = rpc.request("model/list", params);
            if (!page.path("data").isArray()) {
                throw new IOException("Codex model/list returned no data array");
            }
            for (JsonNode row : page.path("data")) {
                String id = row.path("model").asText(row.path("id").asText());
                if (row.path("hidden").asBoolean() || !present(id)) {
                    continue;
                }
                List<String> efforts = new ArrayList<>();
                for (JsonNode level : row.path("supportedReasoningEfforts")) {
                    String effort = level.path("reasoningEffort").asText();
                    if (present(effort)) {
                        efforts.add(effort);
                    }
                }
                models.add(new RunnerModel(id, row.path("displayName").asText(id), efforts));
            }
            String cursor = page.path("nextCursor").textValue();
            if (!present(cursor)) {
                return new RunnerModelCatalog(models, null);
            }
            if (!seen.add(cursor)) {
                throw new IOException("Codex model/list returned a repeated cursor");
            }
            params.put("cursor", cursor);
        }
    }

    /**
     * 返回当前存活连接；若尚未启动或进程已退出，则创建新的 stdio App Server。
     * synchronized 仅保护 Runner 的连接引用与关闭状态，不负责整个轮次的串行化。
     */
    private synchronized CodexAppServer connection() throws IOException {
        if (closed) {
            throw new IOException("CodexRunner is closed");
        }
        if (server != null && !server.isAlive()) {
            // 进程退出时读取线程仍可能在等待队列腾出空间。
            server.abort();
            server = null;
        }
        if (server == null) {
            List<String> args = new ArrayList<>(command);
            args.addAll(List.of("app-server", "--listen", "stdio://"));
            Process process = new ProcessBuilder(args).redirectError(ProcessBuilder.Redirect.INHERIT).start();
            server = new CodexAppServer(process, mapper);
        }
        return server;
    }

    /** 一段需要在当前 App Server 连接上执行的协议操作。 */
    @FunctionalInterface
    private interface RpcOperation<T> {
        T run(CodexAppServer rpc) throws IOException;
    }

    /** 超时覆盖握手、写入、响应和全部通知。异常后丢弃连接，绝不自动重发可能已执行的轮次。 */
    private <T> T execute(RpcOperation<T> operation) throws IOException, InterruptedException {
        slot.lockInterruptibly();
        try {
            CodexAppServer codexAppServer = connection();
            FutureTask<T> task = new FutureTask<>(() -> {
                // 先完成握手，再把当前连接交给具体操作执行。
                codexAppServer.initializeOnce();
                return operation.run(codexAppServer);
            });
            Thread.startVirtualThread(task);
            boolean success = false;
            try {
                T result = task.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
                success = true;
                return result;
            } catch (TimeoutException e) {
                throw new IOException("Codex app-server timed out after " + timeout, e);
            } catch (ExecutionException e) {
                if (e.getCause() instanceof IOException io) {
                    throw io;
                }
                throw new IOException("Codex app-server request failed", e.getCause());
            } finally {
                if (!success) {
                    task.cancel(true);
                    synchronized (this) {
                        server = null;
                    }
                    codexAppServer.abort();
                }
            }
        } finally {
            slot.unlock();
        }
    }

    /**
     * 永久关闭 Runner 并回收当前子进程。若轮次正在执行，先终止进程以解除阻塞 I/O，
     * 再由执行线程完成异常清理；关闭后不会自动重启。
     */
    @Override
    public void close() {
        CodexAppServer rpc;
        synchronized (this) {
            closed = true;
            rpc = server;
            server = null;
        }
        if (rpc != null) {
            if (slot.isLocked()) {
                rpc.abort();
            } else {
                rpc.close();
            }
        }
    }
}
