package cn.m4gic7.baton;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Codex App Server 子进程的一条双向 stdio JSON-RPC 连接。
 * <p>每个连接由独立线程持续读取。调用方仍需串行操作会话状态并消费协议帧。</p>
 */
final class CodexAppServer implements AutoCloseable {
    private final CodexRpcDispatcher dispatcher;
    private final ObjectMapper mapper;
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
        this.mapper = mapper;
        this.dispatcher = new CodexRpcDispatcher(process, mapper);
    }

    /** 判断进程和读取线程是否仍可用，供 Runner 决定是否复用连接。 */
    boolean isAlive() {
        return dispatcher.isAlive();
    }

    /** 每个新连接只握手一次；服务端确认 initialize 后，客户端再发送 initialized 通知。 */
    void initializeOnce() throws IOException {
        if (initialized) {
            return;
        }
        ObjectNode params = mapper.createObjectNode();
        params.putObject("clientInfo").put("name", "baton").put("title", "Baton").put("version", "1.0");
        request("initialize", params);
        dispatcher.write(mapper.createObjectNode().put("method", "initialized"));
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
        dispatcher.write(request);
        while (true) {
            JsonNode frame = dispatcher.read();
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

    /** 优先返回 turn/start 回执前缓存的事件，否则持续读取直到遇到轮次相关通知。 */
    JsonNode nextTurnEvent() throws IOException {
        if (!earlyEvents.isEmpty()) {
            return earlyEvents.removeFirst();
        }
        while (true) {
            JsonNode frame = dispatcher.read();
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

    void abort() {
        dispatcher.abort();
    }

    @Override
    public void close() {
        dispatcher.close();
    }
}
