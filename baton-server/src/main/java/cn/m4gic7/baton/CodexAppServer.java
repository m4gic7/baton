package cn.m4gic7.baton;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.concurrent.TimeUnit;

/**
 * Codex App Server 子进程的一条双向 stdio JSON-RPC 连接。
 * <p>stdin（{@code input}）用于向子进程发送请求，stdout（{@code output}）用于读取响应与通知；
 * 本类不自行加锁，调用方必须保证同一时刻只有一个读写协议的操作。</p>
 */
final class CodexAppServer implements AutoCloseable {
    /** 承载 App Server 的本地子进程。 */
    private final Process process;
    /** JSON-RPC 帧的编码与解码工具。 */
    private final ObjectMapper mapper;
    /** 写入子进程 stdin；变量名 input 以客户端视角表示发往服务端的输入。 */
    private final BufferedWriter input;
    /** 读取子进程 stdout，其中混合承载 RPC 响应和服务端通知。 */
    private final BufferedReader output;
    /** turn/start 响应返回前先到达的本轮通知，暂存后供 awaitReply 按序消费。 */
    private final Deque<JsonNode> earlyEvents = new ArrayDeque<>();
    /** JSON-RPC 请求 ID；单连接内递增，用于将响应与请求一一匹配。 */
    private long nextId;
    /** initialize/initialized 握手是否已在当前进程连接上完成。 */
    private boolean initialized;
    /** 当前连接订阅的会话 ID；进程重建后必须重新绑定。 */
    private String attachedThread;

    /** 使用 UTF-8 管道包装刚启动的 App Server 进程。 */
    CodexAppServer(Process process, ObjectMapper mapper) {
        this.process = process;
        this.mapper = mapper;
        this.input = process.outputWriter(StandardCharsets.UTF_8);
        this.output = process.inputReader(StandardCharsets.UTF_8);
    }

    /** 判断子进程是否仍存活，供 Runner 决定是否复用连接。 */
    boolean isAlive() {
        return process.isAlive();
    }

    /** 每个新连接只握手一次；服务端确认 initialize 后，客户端再发送 initialized 通知。 */
    void initializeOnce() throws IOException {
        if (initialized) {
            return;
        }
        ObjectNode params = mapper.createObjectNode();
        params.putObject("clientInfo").put("name", "baton").put("title", "Baton").put("version", "1.0");
        request("initialize", params);
        write(mapper.createObjectNode().put("method", "initialized"));
        initialized = true;
    }

    /** 会话绑定属于这一条连接，不能在进程重建后继续使用旧绑定。 */
    String attach(String requested, ObjectNode options) throws IOException {
        if (attachedThread != null) {
            if (attachedThread.equals(requested)) {
                return attachedThread;
            }
            // 切换会话仅解除订阅，不删除磁盘上的历史。
            request("thread/unsubscribe", mapper.createObjectNode().put("threadId", attachedThread));
        }
        boolean resume = requested != null && !requested.isBlank();
        String method = resume ? "thread/resume" : "thread/start";
        if (resume) {
            options.put("threadId", requested);
        }
        String id = requiredId(request(method, options).path("thread"), method);
        if (resume && !requested.equals(id)) {
            throw new IOException("Codex resumed a different thread than requested");
        }
        attachedThread = id;
        return id;
    }

    /** 从协议响应对象中提取必需的非空 id，缺失时按协议错误处理。 */
    static String requiredId(JsonNode node, String method) throws IOException {
        String id = node.path("id").textValue();
        if (id == null || id.isBlank()) {
            throw new IOException("Codex " + method + " returned no ID");
        }
        return id;
    }

    /**
     * 发送一个 JSON-RPC 请求并等待匹配的响应。读到通知时继续等响应；对于 turn/start，
     * 期间到达的相关事件先缓存，避免极快完成的轮次在收到 start 回执前就丢失事件。
     */
    JsonNode request(String method, ObjectNode params) throws IOException {
        long id = ++nextId;
        ObjectNode request = mapper.createObjectNode().put("id", id).put("method", method);
        request.set("params", params);
        write(request);
        while (true) {
            JsonNode frame = read();
            // 通知与响应共用 stdout；turn/start 回执前也可能已有本轮输出。
            if (frame.has("method")) {
                if (method.equals("turn/start") && isTurnEvent(frame)) {
                    earlyEvents.addLast(frame);
                }
                continue;
            }
            if (frame.path("id").asLong(-1) != id) {
                throw new IOException("Codex returned an unexpected response ID for " + method);
            }
            if (frame.hasNonNull("error")) {
                JsonNode error = frame.get("error");
                throw new IOException(method + " failed (" + error.path("code").asText() + "): "
                        + error.path("message").asText("unknown RPC error"));
            }
            if (!frame.has("result")) {
                throw new IOException("Codex response missing result for " + method);
            }
            return frame.get("result");
        }
    }

    /** 优先返回握手等待期间缓存的事件，否则持续读取直到遇到轮次相关通知。 */
    JsonNode nextTurnEvent() throws IOException {
        if (!earlyEvents.isEmpty()) {
            return earlyEvents.removeFirst();
        }
        while (true) {
            JsonNode frame = read();
            if (isTurnEvent(frame)) {
                return frame;
            }
        }
    }

    /** 识别执行层需要处理的消息：助手消息、轮次完成及错误通知。 */
    private static boolean isTurnEvent(JsonNode frame) {
        String method = frame.path("method").asText();
        if ("turn/completed".equals(method) || "error".equals(method)) {
            return true;
        }
        if ("item/completed".equals(method)) {
            return "agentMessage".equals(frame.at("/params/item/type").asText());
        }
        return false;
    }

    /**
     * 读取并解析下一帧。App Server 也可能反向请求客户端能力；当前没有审批交互界面，
     * 因而明确返回“不支持的方法”，避免请求悬挂或被意外放行。
     */
    private JsonNode read() throws IOException {
        while (true) {
            String line = output.readLine();
            if (line == null) {
                throw new EOFException("Codex app-server closed stdout before completing the request");
            }
            if (line.isBlank()) {
                continue;
            }
            JsonNode frame = mapper.readTree(line);
            if (frame == null || !frame.isObject()) {
                throw new IOException("Invalid Codex app-server frame");
            }
            if (frame.has("method") && frame.hasNonNull("id")) {
                // 服务端也能发请求。当前没有交互审批 UI，明确拒绝而不是放行或等到超时。
                ObjectNode reply = mapper.createObjectNode();
                reply.set("id", frame.get("id"));
                reply.putObject("error").put("code", -32601).put("message", "Unsupported client request");
                write(reply);
                continue;
            }
            return frame;
        }
    }

    /** 将单个紧凑 JSON 对象写成一行并立即 flush，符合 stdio JSON-RPC 的帧边界。 */
    private void write(ObjectNode frame) throws IOException {
        input.write(mapper.writer().without(SerializationFeature.INDENT_OUTPUT).writeValueAsString(frame));
        input.write('\n');
        input.flush();
    }

    /** 不等待正在读写管道的线程释放锁；先终止进程，让阻塞 I/O 退出。 */
    void abort() {
        try (var descendants = process.descendants()) {
            Iterator<ProcessHandle> iterator = descendants.iterator();
            while (iterator.hasNext()) {
                iterator.next().destroyForcibly();
            }
        }
        process.destroyForcibly();
    }

    /**
     * 尝试通过关闭 stdin 向子进程发送 EOF 并等待正常退出；超过宽限时间则强制回收进程树。
     * 本方法可在 Runner 取消正在等待的轮次时被调用，此时也会尽快释放管道阻塞。
     */
    @Override
    public void close() {
        try {
            input.close(); // 正常退出用 EOF，不再发送新的 turn。
            if (!process.waitFor(2, TimeUnit.SECONDS)) {
                abort();
            }
        } catch (IOException e) {
            abort();
        } catch (InterruptedException e) {
            abort();
            Thread.currentThread().interrupt();
        } finally {
            try {
                output.close();
            } catch (IOException ignored) {
                // 退出时对端可能已经关闭管道。
            }
        }
    }
}
