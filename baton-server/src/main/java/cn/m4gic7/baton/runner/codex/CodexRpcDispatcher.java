package cn.m4gic7.baton.runner.codex;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * 在 {@link CodexAppServer} 和 {@link CodexStdio} 之间收发和分发 JSON-RPC 消息。
 * 发送请求时，为每个请求分配 ID，记录调用方等待的结果，再将消息写入管道。
 * 收到消息时，读取线程调用 {@link #onLine(String)}，按 ID 找到对应请求，或将通知交给上层。
 * 同一连接可以有多个请求同时等待响应，响应顺序可以与发送顺序不同。
 */
final class CodexRpcDispatcher implements CodexStdio.Listener, AutoCloseable {
    /**
     * 由上层传入的协议处理函数。读取线程要等它执行完才会读取下一行，
     * 因此这里不能阻塞等待后续消息，也不应直接执行用户的流式回调。
     */
    @FunctionalInterface
    interface Handler {
        /**
         * 处理一条通知或一次请求的成功结果。
         *
         * @param value 处理通知时传入完整的 JSON 对象，处理成功响应时只传入其中的 {@code result} 字段
         * @throws IOException 上层发现协议数据无效时抛出，异常会传回读取线程并触发连接关闭
         */
        void accept(JsonNode value) throws IOException;
    }

    /**
     * 一个已分配 ID、正在等待响应的请求。对应的 ID 保存在 {@link #pending} 的键中。
     *
     * @param method 发出请求时的方法名，收到错误响应时用它说明哪个操作失败了
     * @param response 返回给调用方的 Future，收到响应时用它传递结果或异常
     * @param onResult 成功响应的处理函数，在完成 Future 前执行，无需额外处理时为 {@code null}
     */
    private record Pending(String method, CompletableFuture<JsonNode> response, Handler onResult) {}

    /** 当前连接最后分配的请求 ID，初始为 0。原子递增保证并发发送时每个请求拿到不同的 ID。 */
    private final AtomicLong lastId = new AtomicLong();
    /** 按请求 ID 保存等待中的请求。发送线程登记，读取线程查找，完成、超时或取消时移除。 */
    private final ConcurrentHashMap<Long, Pending> pending = new ConcurrentHashMap<>();
    /** 用于构造待发送的 JSON 对象，以及解析从 stdout 读取的单行文本。 */
    private final ObjectMapper mapper;
    /** 关闭缩进和自动换行的 JSON 写入器，保证每条消息只占一行，不改变共享 mapper 的配置。 */
    private final ObjectWriter writer;
    /** 将服务端主动发来的通知交给上层，例如输出文本片段和轮次结束事件。 */
    private final Handler onNotification;
    /** 连接关闭时将原因交给上层，让仍在等待轮次结束的调用方也能退出等待。 */
    private final Consumer<IOException> onDisconnect;
    /** 管理子进程和管道，负责写入整行消息、持续读取 stdout 并回调当前对象。 */
    private final CodexStdio stdio;

    /**
     * 接管已启动的子进程。先设置好上层处理函数，再启动读取线程，确保第一条消息也能被处理。
     *
     * @param process 已启动的 Codex App Server 子进程，通过 stdin 和 stdout 与 Java 通信
     * @param mapper 上层提供的 JSON 解析器，用于创建、读取和序列化消息
     * @param onNotification 接收完整通知的处理函数，由 stdout 读取线程调用
     * @param onDisconnect 接收首次关闭原因的处理函数，由首次关闭连接的线程调用
     */
    CodexRpcDispatcher(Process process, ObjectMapper mapper, Handler onNotification,
                       Consumer<IOException> onDisconnect) {
        this.mapper = mapper;
        this.writer = mapper.writer().without(SerializationFeature.INDENT_OUTPUT);
        this.onNotification = onNotification;
        this.onDisconnect = onDisconnect;
        // this 实现了 CodexStdio.Listener，因此管道层调用 listener.onLine(line) 时会进入本类的 onLine。
        this.stdio = new CodexStdio(process, this);
        stdio.start();
    }

    /**
     * 检查底层连接是否可以继续使用。
     *
     * @return 连接尚未关闭、子进程和读取线程均存活时返回 {@code true}
     */
    boolean isAlive() {
        return stdio.isAlive();
    }

    /**
     * 查看请求登记表，便于测试超时、取消和断线后的清理行为。
     *
     * @return 调用时仍在登记表中的请求数量
     */
    int pendingCount() {
        return pending.size();
    }

    /**
     * 发送只包含方法名的通知。服务端无需回复，因此不分配 ID，也不登记等待项。
     *
     * @param method 通知方法名，例如初始化握手完成后发送的 {@code initialized}
     * @throws IOException 消息序列化失败、连接已关闭或写入管道失败
     */
    void sendNotification(String method) throws IOException {
        write(mapper.createObjectNode().put("method", method));
    }

    /**
     * 发送请求，写入后即可返回，无需等服务端响应。需要同步等待时可将返回值交给 {@link #await}。
     *
     * @param method RPC 方法名，例如 {@code thread/start}
     * @param params 放入请求的 {@code params} 字段的 JSON 对象
     * @param timeout 写入完成后等待响应的最长时间
     * @return 代表本次请求的 Future，成功时提供响应中的 {@code result}，失败或超时时以异常结束
     */
    CompletableFuture<JsonNode> requestAsync(String method, ObjectNode params, Duration timeout) {
        return requestAsync(method, params, timeout, null);
    }

    /**
     * 发送请求，并允许上层在读取下一条消息前处理成功结果。
     * 例如 {@code turn/start} 成功后需要先记下轮次 ID，才能识别紧接着到达的流式通知。
     *
     * @param method RPC 方法名，例如 {@code turn/start}
     * @param params 放入请求的 {@code params} 字段的 JSON 对象
     * @param timeout 写入完成后等待响应的最长时间，超时只结束本地等待
     * @param onResult 读取线程在完成 Future 前执行的处理函数，无需额外处理时传 {@code null}
     * @return 与此次请求 ID 对应的 Future，写入失败、响应报错或超时时以异常结束
     */
    CompletableFuture<JsonNode> requestAsync(String method, ObjectNode params, Duration timeout, Handler onResult) {
        long id = lastId.incrementAndGet();
        var response = new CompletableFuture<JsonNode>();
        var request = new Pending(method, response, onResult);
        ObjectNode frame = mapper.createObjectNode().put("id", id).put("method", method);
        frame.set("params", params);

        // 先登记再写入，避免服务端立即回复时，读取线程还查不到这个 ID。
        pending.put(id, request);
        // 成功、异常、超时和取消都会触发清理，迟到的响应就找不到已结束的请求了。
        response.whenComplete((value, error) -> pending.remove(id, request));
        try {
            write(frame);
            // 从写入完成后开始计时。这里不会向服务端发送取消指令。
            response.orTimeout(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (IOException | RuntimeException e) {
            // 序列化失败或连接在登记前已关闭时，断线通知无法清理本次请求。
            response.completeExceptionally(e);
        }
        return response;
    }

    /**
     * 将一条完整消息序列化为单行 JSON，由管道层追加换行符并刷新缓冲区。
     *
     * @param frame 待发送的请求、通知或对服务端请求的回复
     * @throws IOException 序列化失败、连接已关闭或写入管道失败
     */
    private void write(ObjectNode frame) throws IOException {
        stdio.writeLine(writer.writeValueAsString(frame));
    }

    /**
     * 由 {@link CodexStdio} 的读取线程逐行调用，解析并分发一条消息。
     * 先看 {@code method}，因为服务端发起的请求也带有 ID，且可能与本地请求的 ID 相同。
     *
     * @param line 从子进程 stdout 读到的非空白文本，不含行尾换行符
     * @throws IOException 消息无法解析为 JSON 对象、响应 ID 非法、上层处理失败或回复写入失败。
     *                     异常传回管道层后会触发连接关闭
     */
    @Override
    public void onLine(String line) throws IOException {
        JsonNode frame = mapper.readTree(line);
        if (frame == null || !frame.isObject()) {
            throw new IOException("Invalid Codex app-server frame");
        }
        if (!frame.has("method")) {
            // 响应没有 method，按 id 找到之前发出的请求。
            handleResponse(frame);
        } else if (frame.hasNonNull("id")) {
            // 同时带有 method 和非空 id，表示服务端要求我们处理请求并回复。
            rejectRequest(frame.get("id"));
        } else {
            // 只有 method 而没有有效的请求 ID，作为通知转交上层，例如文本增量。
            onNotification.accept(frame);
        }
    }

    /**
     * 当前客户端尚未实现服务端请求的处理方法，回复 JSON-RPC 错误码 {@code -32601}。
     *
     * @param id 服务端分配的请求 ID，原样写回以保留字符串或数字类型
     * @throws IOException 错误回复序列化失败、连接已关闭或写入管道失败
     */
    private void rejectRequest(JsonNode id) throws IOException {
        ObjectNode reply = mapper.createObjectNode();
        reply.set("id", id);
        reply.putObject("error").put("code", -32601).put("message", "Unsupported client request");
        write(reply);
    }

    /**
     * 找到响应所属的请求，将结果或错误交给正在等待它的调用方。
     * 服务端返回 {@code error} 或遗漏 {@code result} 时，只让对应的请求失败，读取线程继续工作。
     *
     * @param frame 不含 {@code method} 的响应对象，通常包含 {@code id} 和 {@code result} 或 {@code error}
     * @throws IOException 响应 ID 非法，或上层处理成功结果时发现协议数据无效
     */
    private void handleResponse(JsonNode frame) throws IOException {
        Pending request = pending.get(responseId(frame));
        if (request == null || request.response().isDone()) {
            // 合法 ID 对应的请求已经移除或刚刚结束，忽略迟到或重复的响应。
            return;
        }
        if (frame.hasNonNull("error")) {
            JsonNode error = frame.get("error");
            request.response().completeExceptionally(new IOException(request.method() + " failed ("
                    + error.path("code").asText() + "): " + error.path("message").asText("unknown RPC error")));
            return;
        }
        if (!frame.has("result")) {
            request.response().completeExceptionally(new IOException("Codex response missing result for " + request.method()));
            return;
        }
        JsonNode result = frame.get("result");
        if (request.onResult() != null) {
            // 先让上层记录轮次 ID 等状态，再唤醒等待结果的线程，随后才能读取下一条通知。
            request.onResult().accept(result);
        }
        request.response().complete(result);
    }

    /**
     * 校验并提取响应 ID。本连接从 1 开始分配 ID，已结束的请求也曾分配过合法 ID。
     * 是否仍有人等待该响应，由 {@link #handleResponse(JsonNode)} 查询登记表判断。
     *
     * @param frame 待校验的响应对象
     * @return 本连接已分配过的正整数 ID
     * @throws IOException ID 缺失、不是整数、超出 long 范围或不在本连接已分配的范围内
     */
    private long responseId(JsonNode frame) throws IOException {
        JsonNode id = frame.path("id");
        if (!id.isIntegralNumber() || !id.canConvertToLong() || id.longValue() <= 0 || id.longValue() > lastId.get()) {
            throw new IOException("Codex returned an unexpected response ID");
        }
        return id.longValue();
    }

    /**
     * 管道层首次关闭连接时调用。先让所有仍在等待 RPC 响应的请求以同一异常结束，
     * 再通知上层处理已收到 {@code turn/start} 响应、仍在等待 {@code turn/completed} 通知的轮次。
     *
     * @param cause 首次关闭的原因，包括管道读写失败、子进程关闭 stdout、主动关闭或强制中止
     */
    @Override
    public void onClosed(IOException cause) {
        pending.forEach((id, request) -> request.response().completeExceptionally(cause));
        onDisconnect.accept(cause);
    }

    /**
     * 在调用线程上同步等待异步结果。等待期间，独立的 stdout 读取线程仍可接收并分发消息。
     *
     * @param <T> 等待的结果类型，例如 RPC 返回的 JSON 数据或一轮对话的最终回复
     * @param future 要等待的异步结果
     * @return Future 成功完成时提供的值
     * @throws InterruptedIOException 等待线程被中断，方法会尝试取消本地等待并恢复线程的中断标记
     * @throws IOException 异步操作超时或失败，原始异常是 IOException 时直接抛出该异常
     * @throws java.util.concurrent.CancellationException Future 已被取消
     */
    static <T> T await(CompletableFuture<T> future) throws IOException {
        try {
            return future.get();
        } catch (InterruptedException e) {
            future.cancel(false);
            // get() 抛出 InterruptedException 时会清除中断标记，恢复后上层仍能判断线程被中断过。
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrupted waiting for Codex app-server");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof IOException io) {
                throw io;
            }
            if (e.getCause() instanceof TimeoutException) {
                throw new IOException("Codex app-server request timed out", e.getCause());
            }
            throw new IOException("Codex app-server request failed", e.getCause());
        }
    }

    /** 强制中止连接，由管道层终止子进程并通过 {@link #onClosed(IOException)} 结束等待。 */
    void abort() {
        stdio.abort();
    }

    /** 关闭连接，由管道层尝试让子进程自行退出，必要时强制终止并限时等待读取线程结束。 */
    @Override
    public void close() {
        stdio.close();
    }
}
