package cn.m4gic7.baton.runner.codex;

import cn.m4gic7.baton.runner.Runner;
import cn.m4gic7.baton.runner.TurnInterruptedException;
import cn.m4gic7.baton.runner.model.RunRequest;
import cn.m4gic7.baton.runner.model.RunnerReply;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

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
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

/** 使用真实管道和模拟子进程验证中断时序，不需要登录 Codex，也不发起模型推理。 */
@Timeout(15)
class CodexInterruptTest {
    @TempDir Path cwd;
    private final ObjectMapper json = new ObjectMapper();

    /** 每个用例独享一个懒启动的执行器和一份请求日志。 */
    private Runner runner() {
        return new CodexRunner(FakeAppServer.command(cwd), Duration.ofSeconds(10), json);
    }

    /** 在独立线程执行同步调用，测试线程可在等待答复期间主动停止该轮。 */
    private FutureTask<RunnerReply> start(Runner runner, String scenario, Consumer<String> callback) {
        var task = new FutureTask<>(() -> runner.run(new RunRequest(cwd, scenario, null), callback));
        Thread.startVirtualThread(task);
        return task;
    }

    /** 按顺序核对模拟进程实际收到的请求，能发现额外的中断、握手及轮次重发。 */
    private List<String> methods() throws IOException {
        var names = new ArrayList<String>();
        for (String line : Files.readAllLines(cwd.resolve("requests.jsonl"))) {
            names.add(json.readTree(line).path("method").asText());
        }
        return names;
    }

    /** 只有服务端明确确认 interrupted 时，调用方才能拿到原会话 ID 继续对话。 */
    private String stoppedSession(FutureTask<RunnerReply> turn) {
        var failure = assertThrows(ExecutionException.class, () -> turn.get(3, TimeUnit.SECONDS));
        return assertInstanceOf(TurnInterruptedException.class, failure.getCause()).getSessionId();
    }

    /** 空闲和已关闭状态下调用停止，不会启动进程或把请求留给下一轮。 */
    @Test
    void idleOrClosedRunnerDoesNotStartAProcess() {
        Runner runner = runner();
        try (runner) {
            assertFalse(runner.interrupt());
        }
        assertFalse(runner.interrupt());
        assertFalse(Files.exists(cwd.resolve("requests.jsonl")));
    }

    /** 回调阻塞时另一个线程仍能中断。回执和无关完成通知都不能提前结束本轮。 */
    @Test
    void ackAndUnrelatedNotificationsCannotFinishTheTurn() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var parts = new ArrayList<String>();
        try (Runner runner = runner()) {
            var turn = start(runner, "interrupt-ack-first", delta -> {
                parts.add(delta);
                entered.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertTrue(runner.interrupt());
            assertFalse(runner.interrupt());
            await().atMost(Duration.ofSeconds(3)).until(() -> Files.exists(cwd.resolve("ack-read")));
            release.countDown();
            assertThrows(TimeoutException.class, () -> turn.get(150, TimeUnit.MILLISECONDS));
            Files.createFile(cwd.resolve("allow-completion"));
            assertEquals("thread-1", stoppedSession(turn));
            assertEquals(List.of("正在生成"), parts);
            assertFalse(runner.interrupt());
        } finally {
            release.countDown();
        }
    }

    /** 还没有轮次 ID 时登记中断。未订阅流式文本也能停止，且只发送一次。 */
    @Test
    void interruptBeforeStartResponseUsesTheConfirmedIds() throws Exception {
        try (Runner runner = runner()) {
            var turn = start(runner, "interrupt-before-start", null);
            await().atMost(Duration.ofSeconds(5)).until(() ->
                    Files.exists(cwd.resolve("requests.jsonl")) && methods().contains("turn/start"));
            assertTrue(runner.interrupt());
            assertFalse(runner.interrupt());
            Files.createFile(cwd.resolve("allow-start"));
            assertEquals("thread-1", stoppedSession(turn));
        }
        assertEquals(List.of("initialize", "initialized", "thread/start", "turn/start", "turn/interrupt"), methods());
    }

    /** 从增量回调发起停止。中断回执延迟到下一轮才返回，原进程仍可继续同一会话。 */
    @Test
    void completionBeforeAckAllowsImmediateFollowUpOnTheSameConnection() throws Exception {
        try (Runner runner = runner()) {
            var turn = start(runner, "interrupt-notice-first", delta -> assertTrue(runner.interrupt()));
            String session = stoppedSession(turn);
            assertEquals("thread-1", session);
            RunnerReply reply = runner.run(new RunRequest(cwd, "继续", session));
            assertEquals(session, reply.getSessionId());
            assertEquals("answer: 继续", reply.getText());
        }
        assertEquals(List.of("initialize", "initialized", "thread/start", "turn/start", "turn/interrupt",
                "turn/start"), methods());
    }

    /** 停止与正常完成同时发生时，保留服务端最终确认的完整回答。 */
    @Test
    void completedStatusWinsOverInterruptAck() throws Exception {
        try (Runner runner = runner()) {
            var reply = runner.run(new RunRequest(cwd, "interrupt-completed", null),
                    delta -> assertTrue(runner.interrupt()));
            assertEquals("完整答复", reply.getText());
        }
    }

    /** 真实失败、进程退出或只有中断回执却没有终态时，不能报告中断成功，也不能自动重发。 */
    @ParameterizedTest
    @ValueSource(strings = {"interrupt-failed", "interrupt-exit", "interrupt-no-notice"})
    void unconfirmedInterruptNeverReportsSuccessOrReplays(String scenario) throws Exception {
        try (Runner runner = new CodexRunner(FakeAppServer.command(cwd), Duration.ofSeconds(3), json)) {
            IOException error = assertThrows(IOException.class, () ->
                    runner.run(new RunRequest(cwd, scenario, null), delta -> assertTrue(runner.interrupt())));
            assertFalse(error instanceof TurnInterruptedException);
            String expected = switch (scenario) {
                case "interrupt-exit" -> "closed stdout";
                case "interrupt-failed" -> "turn failed";
                default -> "timed out";
            };
            assertTrue(error.getMessage().contains(expected), error::getMessage);
            assertFalse(runner.interrupt());
        }
        assertEquals(List.of("initialize", "initialized", "thread/start", "turn/start", "turn/interrupt"), methods());
    }
}
