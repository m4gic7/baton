package cn.m4gic7.baton.runner.codex;

import cn.m4gic7.baton.runner.model.RunRequest;
import cn.m4gic7.baton.runner.model.RunnerModel;
import cn.m4gic7.baton.runner.model.RunnerReply;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 使用 FakeAppServer 验证 App Server 协议边界，不需要登录 Codex 或调用真实模型。
 * 覆盖会话复用、提前事件、事件归属过滤、分页、超时恢复与进程回收。
 */
class CodexRunnerTest {
    @TempDir Path cwd;
    private final ObjectMapper json = new ObjectMapper();

    /** 创建使用模拟子进程的 Runner，按秒设置单次调用的超时时间。 */
    private CodexRunner runner(int seconds) {
        return new CodexRunner(FakeAppServer.command(cwd), Duration.ofSeconds(seconds), json);
    }

    /** 按接收顺序读取模拟服务端记录的请求，供测试核对参数与调用次数。 */
    private List<JsonNode> requests() throws IOException {
        List<JsonNode> requests = new ArrayList<>();
        for (String line : Files.readAllLines(cwd.resolve("requests.jsonl"))) {
            requests.add(json.readTree(line));
        }
        return requests;
    }

    /** 提取服务端收到的方法名序列，用于判断是否发生重复握手、重发或会话切换。 */
    private List<String> methods() throws IOException {
        return requests().stream().map(r -> r.path("method").asText()).toList();
    }

    /** 连续对话十轮后切换并恢复会话，核对进程复用、订阅切换和只读执行参数。 */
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
        assertReadOnlyRequest(requests());
    }

    /** 同时检查会话和单轮的只读参数，避免只在握手阶段设置权限。 */
    private void assertReadOnlyRequest(List<JsonNode> frames) throws IOException {
        JsonNode start = frames.get(2).path("params");
        assertEquals("read-only", start.path("sandbox").asText());
        assertEquals("never", start.path("approvalPolicy").asText());
        assertEquals(cwd.toRealPath().toString(), start.path("cwd").asText());
        JsonNode turn = frames.get(3).path("params");
        assertEquals("readOnly", turn.at("/sandboxPolicy/type").asText());
        assertFalse(turn.at("/sandboxPolicy/networkAccess").asBoolean(true));
        assertEquals("never", turn.path("approvalPolicy").asText());
        assertEquals("example", turn.path("model").asText());
        assertEquals("high", turn.path("effort").asText());
    }

    /** 让第一轮答复和完成通知在第二轮启动回执前再次到达，验证新一轮仍使用自己的结果。 */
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
            "exit-after-start,closed stdout",
            "turn-error,terminal error",
            "failed,failed",
            "interrupted,interrupted",
            "wait,timed out"
    })
    void failedTurnNeverReplaysAndNextCallCanRecover(String input, String expected) throws Exception {
        IOException error = assertFailureAndRecovery(input);
        assertTrue(error.getMessage().contains(expected), error::getMessage);
    }

    /** 验证损坏的 JSON 会使当前连接失效，调用方收到解析异常，下一次调用可重新建立连接。 */
    @Test
    void malformedJsonDiscardsConnectionWithoutReplayingTurn() throws Exception {
        assertInstanceOf(JsonProcessingException.class, assertFailureAndRecovery("malformed-json"));
    }

    /** 让增量、完整答复和完成通知都早于启动回执，验证确定轮次 ID 后仍能按序处理。 */
    @Test
    void replaysEvenACompletedTurnThatArrivedBeforeStartResponse() throws Exception {
        var deltas = new ArrayList<String>();
        try (CodexRunner runner = runner(10)) {
            RunnerReply reply = runner.run(new RunRequest(cwd, "early-finish", null), deltas::add);
            assertEquals(List.of("early"), deltas);
            assertEquals("complete answer", reply.getText());
        }
    }

    /** 仅收到增量和过程说明时，回调可以展示进度，但缺少最终答复的轮次应报告错误。 */
    @Test
    void deltasAndCommentaryCannotReplaceTheFinalAnswer() throws Exception {
        var deltas = new ArrayList<String>();
        try (CodexRunner runner = runner(10)) {
            var request = new RunRequest(cwd, "delta-only", null);
            IOException error = assertThrows(IOException.class, () -> runner.run(request, deltas::add));
            assertTrue(error.getMessage().contains("without an assistant reply"));
            assertEquals(List.of("progress"), deltas);
        }
    }

    /** 在收到启动回执前填满缓冲区，确认不会向用户交付归属未定的文本，后续调用也能恢复。 */
    @Test
    void boundedEarlyBufferFailsRatherThanPublishingUnconfirmedDeltas() throws Exception {
        var deltas = new ArrayList<String>();
        try (CodexRunner runner = runner(10)) {
            var request = new RunRequest(cwd, "early-overflow", null);
            IOException error = assertThrows(IOException.class, () -> runner.run(request, deltas::add));
            assertTrue(error.getMessage().contains("before turn/start"), error::getMessage);
            assertTrue(deltas.isEmpty());
            assertEquals("answer: next", runner.run(new RunRequest(cwd, "next", null)).getText());
        }
    }

    /** 让文本回调主动抛错，验证调用方能拿到原始异常，失败轮次不会被自动重发。 */
    @Test
    void callbackFailureIsReportedAndDoesNotReplayTheTurn() throws Exception {
        try (CodexRunner runner = runner(10)) {
            var request = new RunRequest(cwd, "early-finish", null);
            var failure = new IllegalStateException("consumer stopped");
            IOException error = assertThrows(IOException.class, () -> runner.run(request, delta -> { throw failure; }));
            assertSame(failure, error.getCause());
            assertEquals("answer: next", runner.run(new RunRequest(cwd, "next", null)).getText());
        }
        assertEquals(2, methods().stream().filter("turn/start"::equals).count());
    }

    /** 模拟服务端已完成而回调仍阻塞的情况，验证关闭 Runner 能中断回调并结束调用。 */
    @Test
    void closeInterruptsBlockedCallbackEvenAfterTheServerFinished() throws Exception {
        var entered = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        try (CodexRunner runner = runner(60)) {
            var call = new FutureTask<>(() -> runner.run(new RunRequest(cwd, "early-finish", null), delta -> {
                entered.countDown();
                try {
                    Thread.sleep(Duration.ofSeconds(30));
                } catch (InterruptedException e) {
                    interrupted.countDown();
                    Thread.currentThread().interrupt();
                }
            }));
            Thread.startVirtualThread(call);
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            runner.close();
            assertTrue(interrupted.await(3, TimeUnit.SECONDS));
            var error = assertThrows(ExecutionException.class, () -> call.get(3, TimeUnit.SECONDS));
            assertInstanceOf(IOException.class, error.getCause());
        }
    }

    /** 触发指定故障后显式发起新一轮，核对两次调用的请求序列，排除隐式重试。 */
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
            await().atMost(Duration.ofSeconds(10)).until(() -> Files.exists(marker) && Files.size(marker) > 0);
            ProcessHandle child = ProcessHandle.of(Long.parseLong(Files.readString(marker))).orElseThrow();
            runner.close();
            child.onExit().get(3, TimeUnit.SECONDS);
            ExecutionException error = assertThrows(ExecutionException.class, () -> pending.get(3, TimeUnit.SECONDS));
            assertInstanceOf(IOException.class, error.getCause());
            assertThrows(IOException.class, runner::getModelCatalog);
        }
    }

    /** 验证无效输入在启动进程前被拦截，重复关闭安全，关闭后无法重新启动。 */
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
