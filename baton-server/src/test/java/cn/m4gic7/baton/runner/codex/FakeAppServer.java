package cn.m4gic7.baton.runner.codex;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/** 用真正的子进程和 stdio 验证常驻协议，不调用本机 Codex 或模型服务。 */
public class FakeAppServer {
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Path log;
    private final BufferedReader reader;
    private final List<JsonNode> held = new ArrayList<>();
    private int threadCount;
    private CompletedTurn previous;
    /** 测试长轮次时保持 stdin 可读，直到收到针对同一会话和轮次的中断请求。 */
    private InterruptTarget target;
    /** 模拟完成通知先到、中断回执在下一轮才返回。 */
    private Integer lateInterruptId;
    private boolean stopped;

    /** 只保留上一轮的标识和答复，用于模拟迟到通知。 */
    private record CompletedTurn(String threadId, String turnId, String answer) {}

    /** 保存长轮次的标识及需要模拟的回执顺序。 */
    private record InterruptTarget(String threadId, String turnId, String scenario) {}

    /** 每个测试子进程独立维护输入、会话编号和历史答复。 */
    private FakeAppServer(Path log, BufferedReader reader) {
        this.log = log;
        this.reader = reader;
    }

    /** 复用测试进程的 Java 环境启动模拟服务端，将接收记录写入本用例的临时目录。 */
    static List<String> command(Path cwd) {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        return List.of(java, "-cp", System.getProperty("java.class.path"),
                FakeAppServer.class.getName(), cwd.resolve("requests.jsonl").toString());
    }

    /** 校验与真实 App Server 相同的启动参数，运行到客户端关闭管道或指定退出为止。 */
    public static void main(String[] args) throws Exception {
        if (!Arrays.asList(args).subList(1, args.length).equals(List.of("app-server", "--listen", "stdio://"))) {
            throw new IllegalArgumentException("unexpected launch arguments");
        }
        try (var reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            new FakeAppServer(Path.of(args[0]), reader).serve();
        }
    }

    /** 记录客户端的原始请求顺序，便于区分正常续聊、重新握手和意外重发。 */
    private void serve() throws Exception {
        String line;
        while (!stopped && (line = reader.readLine()) != null) {
            Files.writeString(log, line + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            dispatch(JSON.readTree(line));
        }
    }

    /** 协议方法按职责分派，测试专用请求统一使用 test 前缀。 */
    private void dispatch(JsonNode request) throws Exception {
        int id = request.path("id").asInt();
        JsonNode params = request.path("params");
        String method = request.path("method").asText();
        switch (method) {
            case "initialize" -> respond(id, Map.of());
            case "thread/unsubscribe" -> respond(id, Map.of("status", "unsubscribed"));
            case "initialized" -> { }
            case "thread/start" -> respond(id, Map.of("thread", Map.of("id", "thread-" + ++threadCount)));
            case "thread/resume" -> respond(id, Map.of("thread", Map.of("id", params.path("threadId").asText())));
            case "model/list" -> modelPage(id, params);
            case "turn/start" -> startTurn(id, params.path("threadId").asText(), params.at("/input/0/text").asText());
            case "turn/interrupt" -> interruptTurn(id, params);
            case "test/echo" -> respond(id, params);
            case "test/hold" -> held.add(request);
            case "test/release" -> release(id, params);
            case "test/approval" -> {
                expectApprovalRefusal(id);
                respond(id, params);
            }
            case "test/exit" -> stopped = true;
            default -> throw new IllegalArgumentException("unexpected request: " + method);
        }
    }

    /** 倒序发送之前暂存的响应，最后回复放行请求。 */
    private void release(int id, JsonNode params) throws Exception {
        for (JsonNode request : held.reversed()) {
            respond(request.path("id").asInt(), request.path("params"));
        }
        held.clear();
        respond(id, params);
    }

    /** 首屏同时包含可见和隐藏模型，第二页使用兼容的 id 字段。 */
    private static void modelPage(int id, JsonNode params) throws Exception {
        if (params.has("cursor")) {
            respond(id, Map.of("data", List.of(Map.of("id", "second"))));
            return;
        }
        respond(id, Map.of("nextCursor", "page-2", "data", List.of(
                Map.of("model", "first", "displayName", "First", "supportedReasoningEfforts",
                        List.of(Map.of("reasoningEffort", "high"))),
                Map.of("model", "hidden", "hidden", true))));
    }

    /** 用提示词选定本轮的测试场景，每个场景自行决定回执和通知的顺序。 */
    private void startTurn(int id, String thread, String text) throws Exception {
        String turn = "turn-" + id;
        if (lateInterruptId != null) {
            respond(lateInterruptId, Map.of());
            lateInterruptId = null;
        }
        if (sendProtocolError(text, id, turn)) {
            return;
        }
        switch (text) {
            case "exit" -> stopped = true;
            case "exit-after-start" -> {
                started(id, turn);
                stopped = true;
            }
            case "stream" -> stream(thread, turn, id);
            case "interrupt-before-start", "interrupt-ack-first", "interrupt-notice-first",
                    "interrupt-completed", "interrupt-failed", "interrupt-exit", "interrupt-no-notice" -> {
                target = new InterruptTarget(thread, turn, text);
                if ("interrupt-before-start".equals(text)) {
                    waitForMarker("allow-start");
                }
                started(id, turn);
                delta(thread, turn, "正在生成");
            }
            case "early-finish" -> {
                delta(thread, turn, "early");
                message(thread, turn, "complete answer", "final_answer");
                completed(thread, turn);
                started(id, turn);
            }
            case "early-overflow" -> {
                for (int i = 0; i <= CodexTurn.MAX_EARLY_EVENTS; i++) {
                    delta(thread, turn, "too early");
                }
            }
            case "delta-only" -> {
                started(id, turn);
                delta(thread, turn, "progress");
                message(thread, turn, "progress", "commentary");
                completed(thread, turn);
            }
            case "turn-error" -> {
                started(id, turn);
                event("error", Map.of("threadId", thread, "turnId", turn, "willRetry", false,
                        "error", Map.of("message", "terminal error")));
            }
            case "completed-items" -> completeWithItems(id, thread, turn);
            case "late-previous-turn" -> {
                replayPrevious(thread);
                completeWithItems(id, thread, turn);
            }
            default -> normalTurn(id, thread, turn, text);
        }
    }

    /** 核对中断目标，故意混入无关通知，并根据场景调整回执和终态的到达顺序。 */
    private void interruptTurn(int id, JsonNode params) throws Exception {
        InterruptTarget current = target;
        target = null;
        if (current == null || !current.threadId().equals(params.path("threadId").textValue())
                || !current.turnId().equals(params.path("turnId").textValue())) {
            throw new IllegalStateException("Unexpected interrupt target or duplicate interrupt");
        }
        String thread = current.threadId();
        String turn = current.turnId();
        String scenario = current.scenario();
        if ("interrupt-exit".equals(scenario)) {
            stopped = true;
            return;
        }
        if ("interrupt-notice-first".equals(scenario)) {
            lateInterruptId = id;
        } else {
            respond(id, Map.of());
        }
        if ("interrupt-no-notice".equals(scenario)) {
            return;
        }
        if ("interrupt-ack-first".equals(scenario)) {
            completed("other", turn);
            completed(thread, "older");
            // 回调阻塞时仍要能处理反向请求，收到拒绝后才让测试放行本轮的完成通知。
            expectApprovalRefusal("interrupt-approval");
            Files.createFile(log.resolveSibling("ack-read"));
            waitForMarker("allow-completion");
        }
        String status = switch (scenario) {
            case "interrupt-completed" -> "completed";
            case "interrupt-failed" -> "failed";
            default -> "interrupted";
        };
        if ("completed".equals(status)) {
            message(thread, turn, "完整答复", "final_answer");
        }
        event("turn/completed", Map.of("threadId", thread, "turn", Map.of("id", turn, "status", status)));
        delta(thread, turn, "迟到的文本");
    }

    /** 由测试显式放行指定消息，避免依赖线程调度或固定延迟来控制先后顺序。 */
    private void waitForMarker(String name) throws InterruptedException {
        while (!Files.exists(log.resolveSibling(name))) {
            Thread.sleep(10);
        }
    }

    /** 模拟握手后阻塞、审批、成功和失败，主动混入其他会话及旧轮次的通知。 */
    private void normalTurn(int id, String thread, String turn, String text) throws Exception {
        if (text.equals("wait")) {
            Files.writeString(log.resolveSibling("waiting.pid"), Long.toString(ProcessHandle.current().pid()));
            Thread.sleep(30_000);
        } else if (text.equals("approval")) {
            expectApprovalRefusal("approval-1");
        }

        String answer = "answer: " + text;
        message(thread, turn, answer, "final_answer");
        respond(id, Map.of("turn", Map.of("id", turn, "status", "inProgress")));
        message("other", turn, "wrong thread", "final_answer");
        message(thread, "old", "wrong turn", "final_answer");
        message(thread, turn, "progress", "commentary");
        event("turn/completed", Map.of("threadId", thread, "turn", Map.of("id", "old", "status", "failed")));
        if (text.equals("failed") || text.equals("interrupted")) {
            event("turn/completed", Map.of("threadId", thread, "turn", Map.of("id", turn, "status", text)));
            return;
        }
        completed(thread, turn);
        previous = new CompletedTurn(thread, turn, answer);
        if (text.equals("idle-approval")) {
            expectApprovalRefusal("approval-1");
            event("test/refusalReceived", Map.of());
        }
    }

    /** 在新一轮启动回执前重发上一轮的真实答复和完成通知。 */
    private void replayPrevious(String thread) throws Exception {
        if (previous == null || !previous.threadId().equals(thread)) {
            throw new IllegalStateException("Expected a completed turn on this thread");
        }
        message(thread, previous.turnId(), previous.answer(), "final_answer");
        completed(thread, previous.turnId());
    }

    /** 仅在完成通知中返回答案，防止新消息覆盖误收的旧答复而掩盖问题。 */
    private void completeWithItems(int id, String thread, String turn) throws Exception {
        String answer = "from completed items";
        started(id, turn);
        event("turn/completed", Map.of("threadId", thread, "turn", Map.of("id", turn, "status", "completed",
                "items", List.of(Map.of("type", "agentMessage", "text", answer)))));
        previous = new CompletedTurn(thread, turn, answer);
    }

    /** 发送只含轮次 ID 的启动回执。 */
    private static void started(int requestId, String turn) throws Exception {
        respond(requestId, Map.of("turn", Map.of("id", turn)));
    }

    /** 在启动回执前发送首段文本，等回调开始后发起反向审批，再混入迟到通知以验证轮次过滤。 */
    private void stream(String thread, String turn, int id) throws Exception {
        delta("other", turn, "wrong thread");
        delta(thread, "previous", "wrong turn");
        delta(thread, turn, "第一段");
        started(id, turn);
        // 回调开始后才请求审批。若回调阻塞 stdout 读取，双方都无法继续。
        waitForMarker("callback-ready");
        expectApprovalRefusal("stream-approval");
        event("test/refusalReceived", Map.of());
        delta(thread, "previous", "late");
        event("error", Map.of("threadId", thread, "turnId", turn, "willRetry", true));
        delta(thread, turn, " ");
        delta(thread, turn, "第二段\n");
        message(thread, turn, "最终答复", "final_answer");
        message(thread, turn, "commentary", "commentary");
        completed(thread, turn);
        delta(thread, turn, "after completion");
    }

    /** 发送带有会话、轮次和消息 ID 的助手文本增量，保留原始空白字符。 */
    private static void delta(String thread, String turn, String text) throws Exception {
        event("item/agentMessage/delta", Map.of("threadId", thread, "turnId", turn, "itemId", "assistant", "delta", text));
    }

    /** 发送成功的轮次完成通知，按协议将轮次 ID 放在 {@code turn.id} 中。 */
    private static void completed(String thread, String turn) throws Exception {
        event("turn/completed", Map.of("threadId", thread, "turn", Map.of("id", turn, "status", "completed")));
    }

    /** 发起审批并读取客户端回复，核对原始请求 ID 和拒绝未支持方法的错误码。 */
    private void expectApprovalRefusal(Object id) throws Exception {
        send(Map.of("id", id, "method", "item/commandExecution/requestApproval", "params", Map.of()));
        JsonNode refusal = JSON.readTree(reader.readLine());
        if (!refusal.path("id").equals(JSON.valueToTree(id)) || refusal.at("/error/code").asInt() != -32601) {
            throw new IllegalStateException("Expected explicit refusal");
        }
    }

    /** 按测试提示词发送异常帧。返回 {@code true} 表示已模拟故障，调用方应跳过正常回复。 */
    private static boolean sendProtocolError(String text, int id, String turn) throws Exception {
        switch (text) {
            case "rpc-error" -> send(Map.of("id", id, "error", Map.of("code", -32602, "message", "bad parameter")));
            case "malformed-json" -> System.out.println("{");
            case "wrong-response-id" -> respond(id + 1, Map.of("turn", Map.of("id", turn)));
            case "missing-result" -> send(Map.of("id", id));
            case "missing-turn-id" -> respond(id, Map.of("turn", Map.of("status", "inProgress")));
            default -> { return false; }
        }
        return true;
    }

    /** 发送完整助手消息，通过 {@code phase} 区分过程说明和最终答复。 */
    private static void message(String thread, String turn, String text, String phase) throws Exception {
        event("item/completed", Map.of("threadId", thread, "turnId", turn,
                "item", Map.of("type", "agentMessage", "phase", phase, "text", text)));
    }

    /** 发送不带请求 ID 的服务端通知，供客户端按事件类型分发。 */
    private static void event(String method, Object params) throws Exception {
        send(Map.of("method", method, "params", params));
    }

    /** 使用原请求 ID 返回成功结果，供客户端匹配等待中的 RPC。 */
    private static void respond(int id, Object result) throws Exception {
        send(Map.of("id", id, "result", result));
    }

    /** 将消息序列化为单行 JSON 写入标准输出，保持与真实子进程相同的分帧方式。 */
    private static void send(Object frame) throws Exception {
        System.out.println(JSON.writeValueAsString(frame));
    }
}
