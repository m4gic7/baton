package cn.m4gic7.baton;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 使用 FakeAppServer 验证 App Server 协议边界，不需要登录 Codex 或调用真实模型。
 * 覆盖会话复用、提前事件、事件归属过滤、分页、超时恢复与进程回收。
 */
class CodexRunnerTest {
    @TempDir Path cwd;
    private final ObjectMapper json = new ObjectMapper();

    private CodexRunner runner(int seconds) {
        return new CodexRunner(FakeAppServer.command(cwd), Duration.ofSeconds(seconds), json);
    }

    private List<JsonNode> requests() throws IOException {
        List<JsonNode> requests = new ArrayList<>();
        for (String line : Files.readAllLines(cwd.resolve("requests.jsonl"))) {
            requests.add(json.readTree(line));
        }
        return requests;
    }

    private List<String> methods() throws IOException {
        return requests().stream().map(r -> r.path("method").asText()).toList();
    }

    @Test
    void reusesOneConnectionAndThreadUntilExplicitSwitch() throws Exception {
        try (CodexRunner runner = runner(10)) {
            RunnerReply first = runner.run(new RunRequest(cwd, "你好\n\"Baton\"", null, "example", "high"));
            assertEquals("answer: 你好\n\"Baton\"", first.getText());
            String id = first.getSessionId();
            assertEquals("thread-1", id);
            for (int i = 2; i <= 10; i++) {
                RunnerReply next = runner.run(new RunRequest(cwd, "问题 " + i, id));
                assertEquals(id, next.getSessionId());
                assertEquals("answer: 问题 " + i, next.getText());
            }
            assertNotEquals(id, runner.run(new RunRequest(cwd, "new", null)).getSessionId());
            assertEquals(id, runner.run(new RunRequest(cwd, "continue", id)).getSessionId());
        }
        List<String> expected = new ArrayList<>(List.of("initialize", "initialized", "thread/start"));
        expected.addAll(java.util.Collections.nCopies(10, "turn/start"));
        expected.addAll(List.of("thread/unsubscribe", "thread/start", "turn/start",
                "thread/unsubscribe", "thread/resume", "turn/start"));
        assertEquals(expected, methods());
        JsonNode start = requests().get(2).path("params");
        assertEquals("read-only", start.path("sandbox").asText());
        assertEquals("never", start.path("approvalPolicy").asText());
        assertEquals(cwd.toRealPath().toString(), start.path("cwd").asText());
        JsonNode turn = requests().get(3).path("params");
        assertEquals("readOnly", turn.at("/sandboxPolicy/type").asText());
        assertFalse(turn.at("/sandboxPolicy/networkAccess").asBoolean(true));
        assertEquals("never", turn.path("approvalPolicy").asText());
        assertEquals("example", turn.path("model").asText());
        assertEquals("high", turn.path("effort").asText());
    }

    @Test
    void ignoresPreviousTurnReplyAndCompletionBeforeNextStartResponse() throws Exception {
        try (CodexRunner runner = runner(10)) {
            RunnerReply first = runner.run(new RunRequest(cwd, "first", null));
            assertEquals("answer: first", first.getText());

            RunnerReply second = runner.run(new RunRequest(cwd, "late-previous-turn", first.getSessionId()));
            assertEquals(first.getSessionId(), second.getSessionId());
            assertEquals("from completed items", second.getText());
        }
        assertEquals(List.of("initialize", "initialized", "thread/start", "turn/start", "turn/start"), methods());
    }

    /** 验证模型目录分页仍使用同一连接，且游标能正确带入下一页。 */
    @Test
    void queriesPaginatedCatalogAndResumesWithoutRestartingServer() throws Exception {
        try (CodexRunner runner = runner(10)) {
            var catalog = runner.getModelCatalog();
            assertEquals(List.of(new RunnerModel("first", "First", List.of("high")),
                    new RunnerModel("second", "second", List.of())), catalog.getModels());
            assertEquals("saved-id", runner.run(new RunRequest(cwd, "hi", "saved-id")).getSessionId());
        }
        assertEquals(List.of("initialize", "initialized", "model/list", "model/list", "thread/resume", "turn/start"), methods());
        assertEquals("page-2", requests().get(3).at("/params/cursor").asText());
    }

    /** 错误或超时后不重放可能已被执行的轮次，下一次显式调用可建立新连接恢复。 */
    @ParameterizedTest
    @CsvSource({
            "rpc-error,bad parameter",
            "wrong-response-id,unexpected response ID",
            "missing-result,missing result",
            "missing-turn-id,returned no ID",
            "exit,closed stdout",
            "failed,failed",
            "interrupted,interrupted",
            "wait,timed out"
    })
    void failedTurnNeverReplaysAndNextCallCanRecover(String input, String expected) throws Exception {
        IOException error = assertFailureAndRecovery(input);
        assertTrue(error.getMessage().contains(expected), error::getMessage);
    }

    @Test
    void malformedJsonDiscardsConnectionWithoutReplayingTurn() throws Exception {
        assertInstanceOf(JsonProcessingException.class, assertFailureAndRecovery("malformed-json"));
    }

    private IOException assertFailureAndRecovery(String input) throws Exception {
        IOException error;
        try (CodexRunner runner = runner(input.equals("wait") ? 3 : 10)) {
            error = assertThrows(IOException.class, () -> runner.run(new RunRequest(cwd, input, "saved")));
            assertEquals("answer: again", runner.run(new RunRequest(cwd, "again", "saved")).getText());
        }
        var attempt = List.of("initialize", "initialized", "thread/resume", "turn/start");
        List<String> expectedCalls = new ArrayList<>(attempt);
        expectedCalls.addAll(attempt);
        assertEquals(expectedCalls, methods());
        return error;
    }

    /** 服务端反向审批请求必须被明确拒绝；完成通知也可作为最终文本的兜底来源。 */
    @Test
    void refusesUnsupportedRequestsAndHandlesCompletedItems() throws Exception {
        try (CodexRunner runner = runner(10)) {
            RunnerReply reply = runner.run(new RunRequest(cwd, "approval", null));
            assertEquals("answer: approval", reply.getText());
            assertEquals("from completed items", runner.run(new RunRequest(cwd, "completed-items", reply.getSessionId())).getText());
        }
    }

    /** Runner 关闭时应立刻终止阻塞中的子进程，而不是等待整轮超时。 */
    @Test
    void closeStopsAnActiveProcessWithoutWaitingForTurnTimeout() throws Exception {
        try (CodexRunner runner = runner(60)) {
            FutureTask<RunnerReply> pending = new FutureTask<>(() -> runner.run(new RunRequest(cwd, "wait", null)));
            Thread.startVirtualThread(pending);
            Path marker = cwd.resolve("waiting.pid");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while ((!Files.exists(marker) || Files.size(marker) == 0) && !pending.isDone() && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            ProcessHandle child = ProcessHandle.of(Long.parseLong(Files.readString(marker))).orElseThrow();
            runner.close();
            child.onExit().get(3, TimeUnit.SECONDS);
            ExecutionException error = assertThrows(ExecutionException.class, () -> pending.get(3, TimeUnit.SECONDS));
            assertInstanceOf(IOException.class, error.getCause());
            assertThrows(IOException.class, runner::getModelCatalog);
        }
    }

    @Test
    void validatesBeforeStartingAndCloseIsFinal() throws Exception {
        CodexRunner runner = runner(10);
        assertThrows(IllegalArgumentException.class, () -> runner.run(new RunRequest(cwd, " ", null)));
        runner.close();
        runner.close();
        assertThrows(IOException.class, runner::getModelCatalog);
        assertFalse(Files.exists(cwd.resolve("requests.jsonl")));
    }
}
