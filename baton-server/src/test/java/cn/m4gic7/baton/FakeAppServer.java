package cn.m4gic7.baton;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/** 用真正的子进程和 stdio 验证常驻协议，不调用本机 Codex 或模型服务。 */
public class FakeAppServer {
    private static final ObjectMapper JSON = new ObjectMapper();

    public static void main(String[] args) throws Exception {
        if (!Arrays.asList(args).subList(1, args.length).equals(List.of("app-server", "--listen", "stdio://"))) {
            throw new IllegalArgumentException("unexpected launch arguments");
        }
        Path log = Path.of(args[0]);
        var reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String line;
        int threads = 0;
        while ((line = reader.readLine()) != null) {
            Files.writeString(log, line + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            JsonNode msg = JSON.readTree(line);
            JsonNode params = msg.path("params");
            String thread = params.path("threadId").asText();
            int id = msg.path("id").asInt();
            switch (msg.path("method").asText()) {
                case "initialize" -> respond(id, Map.of());
                case "initialized" -> { }
                case "thread/start" -> respond(id, Map.of("thread", Map.of("id", "thread-" + ++threads)));
                case "thread/unsubscribe" -> respond(id, Map.of("status", "unsubscribed"));
                case "thread/resume" -> respond(id, Map.of("thread", Map.of("id", thread)));
                case "model/list" -> {
                    if (params.has("cursor")) {
                        respond(id, Map.of("data", List.of(Map.of("id", "second"))));
                    } else {
                        respond(id, Map.of("nextCursor", "page-2", "data", List.of(
                                Map.of("model", "first", "displayName", "First", "supportedReasoningEfforts",
                                        List.of(Map.of("reasoningEffort", "high"))),
                                Map.of("model", "hidden", "hidden", true))));
                    }
                }
                case "turn/start" -> {
                    String text = params.at("/input/0/text").asText();
                    String turn = "turn-" + id;
                    if (text.equals("rpc-error")) {
                        send(Map.of("id", id, "error", Map.of("code", -32602, "message", "bad parameter")));
                        continue;
                    }
                    if (text.equals("exit")) return;
                    if (text.equals("wait")) {
                        Files.writeString(log.resolveSibling("waiting.pid"), Long.toString(ProcessHandle.current().pid()));
                        Thread.sleep(30_000);
                    }
                    if (text.equals("approval")) {
                        send(Map.of("id", "approval-1", "method", "item/commandExecution/requestApproval", "params", Map.of()));
                        JsonNode refusal = JSON.readTree(reader.readLine());
                        if (!refusal.path("id").asText().equals("approval-1") || refusal.at("/error/code").asInt() != -32601) {
                            throw new IllegalStateException("Expected explicit refusal");
                        }
                    }
                    if (text.equals("completed-items")) {
                        respond(id, Map.of("turn", Map.of("id", turn)));
                        event("turn/completed", Map.of("threadId", thread, "turn", Map.of("id", turn, "status", "completed",
                                "items", List.of(Map.of("type", "agentMessage", "text", "from completed items")))));
                        continue;
                    }
                    // 第一条回复可能早于 turn/start 响应。随后故意混入其他会话与旧轮次。
                    message(thread, turn, "answer: " + text, "final_answer");
                    respond(id, Map.of("turn", Map.of("id", turn, "status", "inProgress")));
                    message("other", turn, "wrong thread", "final_answer");
                    message(thread, "old", "wrong turn", "final_answer");
                    message(thread, turn, "progress", "commentary");
                    event("turn/completed", Map.of("threadId", thread, "turn", Map.of("id", "old", "status", "failed")));
                    String status = switch (text) {
                        case "failed", "interrupted" -> text;
                        default -> "completed";
                    };
                    event("turn/completed", Map.of("threadId", thread, "turn", Map.of("id", turn, "status", status)));
                }
                default -> throw new IllegalArgumentException("unexpected request: " + line);
            }
        }
    }

    private static void message(String thread, String turn, String text, String phase) throws Exception {
        event("item/completed", Map.of("threadId", thread, "turnId", turn,
                "item", Map.of("type", "agentMessage", "phase", phase, "text", text)));
    }

    private static void event(String method, Object params) throws Exception {
        send(Map.of("method", method, "params", params));
    }

    private static void respond(int id, Object result) throws Exception {
        send(Map.of("id", id, "result", result));
    }

    private static void send(Object frame) throws Exception {
        System.out.println(JSON.writeValueAsString(frame));
    }
}
