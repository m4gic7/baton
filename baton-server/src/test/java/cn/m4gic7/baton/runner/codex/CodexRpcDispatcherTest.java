package cn.m4gic7.baton.runner.codex;

import cn.m4gic7.baton.runner.Runner;
import cn.m4gic7.baton.runner.model.RunRequest;
import cn.m4gic7.baton.runner.model.RunnerReply;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

/** 通过模拟子进程验证请求匹配、事件分发和连接关闭时的资源回收。 */
@Timeout(15)
class CodexRpcDispatcherTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    @TempDir Path cwd;

    /** 记录实际解析 stdout 的线程，避免通过线程名推测是否复用。 */
    private static final class RecordingMapper extends ObjectMapper {
        final Set<Thread> readers = ConcurrentHashMap.newKeySet();
        final CountDownLatch refusalReceived = new CountDownLatch(1);

        /** 记录实际参与解析的线程，收到模拟服务端的拒绝确认后唤醒等待中的测试。 */
        @Override
        public JsonNode readTree(String content) throws JsonProcessingException {
            readers.add(Thread.currentThread());
            JsonNode frame = super.readTree(content);
            if ("test/refusalReceived".equals(frame.path("method").asText())) {
                refusalReceived.countDown();
            }
            return frame;
        }
    }

    /** 验证两轮间的空闲期仍能拒绝审批请求，且始终复用同一读取线程，关闭后该线程退出。 */
    @Test
    void oneVirtualReaderHandlesServerRequestsBetweenTurnsAndStopsOnClose() throws Exception {
        var mapper = new RecordingMapper();
        Thread reader;
        try (var runner = new CodexRunner(FakeAppServer.command(cwd), Duration.ofSeconds(10), mapper)) {
            RunnerReply first = runner.run(new RunRequest(cwd, "idle-approval", null));
            // 服务端在 turn/completed 之后才发审批请求。没有下一轮调用也必须收到拒绝。
            assertTrue(mapper.refusalReceived.await(3, TimeUnit.SECONDS));
            assertEquals(1, mapper.readers.size());
            reader = mapper.readers.iterator().next();
            assertTrue(reader.isVirtual());
            assertTrue(reader.isAlive());
            assertEquals("answer: next", runner.run(new RunRequest(cwd, "next", first.getSessionId())).getText());
            assertEquals(Set.of(reader), mapper.readers);
        }
        assertFalse(reader.isAlive());
    }

    /** 多线程并发发送带换行和引号的长文本，逐个核对回显，检查消息是否交错或串到其他请求。 */
    @Test
    void concurrentWritersKeepLongMultilineFramesIntact() throws Exception {
        var mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
        String payload = "换行\n\"Baton\"".repeat(1500);
        try (var writers = Executors.newFixedThreadPool(4);
             var rpc = dispatcher(startServer(), mapper)) {
            var replies = new ArrayList<Future<JsonNode>>();
            for (int id = 1; id <= 24; id++) {
                var params = mapper.createObjectNode().put("payload", payload + id);
                replies.add(writers.submit(() -> rpc.requestAsync("test/echo", params, TIMEOUT).get()));
            }
            for (int i = 0; i < replies.size(); i++) {
                assertEquals(payload + (i + 1), replies.get(i).get(5, TimeUnit.SECONDS).path("payload").asText());
            }
        }
    }

    /** 先连续发送 300 个请求再取结果，验证读取线程可独立处理响应，并在强制关闭时退出。 */
    @Test
    void abortStopsReaderEvenWhenNobodyAwaitsMoreThan256Replies() throws Exception {
        var mapper = new RecordingMapper();
        Process child = startServer();
        try (var rpc = dispatcher(child, mapper)) {
            var replies = new ArrayList<CompletableFuture<JsonNode>>();
            for (int id = 1; id <= 300; id++) {
                replies.add(rpc.requestAsync("test/echo", mapper.createObjectNode().put("n", id), TIMEOUT));
            }
            assertEquals(300, replies.getLast().get(5, TimeUnit.SECONDS).path("n").asInt());
            assertTrue(replies.stream().allMatch(CompletableFuture::isDone));
            var pending = rpc.requestAsync("test/hold", mapper.createObjectNode(), TIMEOUT);
            rpc.abort();
            assertInstanceOf(IOException.class, failure(pending));
            assertEquals(0, rpc.pendingCount());
            assertTrue(child.waitFor(3, TimeUnit.SECONDS));
            assertTrue(mapper.readers.stream().noneMatch(Thread::isAlive));
        }
    }

    /** 验证断连前已经收到的结果仍然可用，尚未收到回执的请求和断连后的新请求都能及时失败。 */
    @Test
    void eofPreservesEarlierResultsAndFailsEveryOutstandingAndFutureCall() throws Exception {
        var mapper = new RecordingMapper();
        Process child = startServer();
        try (var rpc = dispatcher(child, mapper)) {
            var first = rpc.requestAsync("test/echo", mapper.createObjectNode().put("n", 1), TIMEOUT);
            var pending = rpc.requestAsync("test/hold", mapper.createObjectNode(), TIMEOUT);
            var exit = rpc.requestAsync("test/exit", mapper.createObjectNode(), TIMEOUT);
            assertTrue(child.waitFor(5, TimeUnit.SECONDS));
            assertEquals(1, first.get().path("n").asInt());
            assertInstanceOf(EOFException.class, failure(pending));
            assertInstanceOf(EOFException.class, failure(exit));
            assertInstanceOf(EOFException.class, failure(rpc.requestAsync("test/echo", mapper.createObjectNode(), TIMEOUT)));
            await().atMost(Duration.ofSeconds(2)).until(() -> rpc.pendingCount() == 0);
            assertFalse(rpc.isAlive());
        }
        assertTrue(mapper.readers.stream().noneMatch(Thread::isAlive));
    }

    /** 主动关闭写入管道，验证新请求与已有等待者都收到同一个连接错误，响应表随之清空。 */
    @Test
    void writeFailureClearsTheNewRequestAndExistingWaiters() throws Exception {
        var mapper = new ObjectMapper();
        Process child = startServer();
        try (var rpc = dispatcher(child, mapper)) {
            var params = mapper.createObjectNode();
            params.putArray("input").addObject().put("text", "wait");
            var waiting = rpc.requestAsync("turn/start", params, TIMEOUT);
            child.outputWriter(StandardCharsets.UTF_8).close();
            var failed = rpc.requestAsync("test/echo", mapper.createObjectNode(), TIMEOUT);
            Throwable cause = failure(failed);
            assertInstanceOf(IOException.class, cause);
            assertSame(cause, failure(waiting));
            assertEquals(0, rpc.pendingCount());
            assertFalse(rpc.isAlive());
        }
    }

    /** 让服务端倒序回复并发起同 ID 的反向请求，验证响应能准确匹配，审批请求也能独立处理。 */
    @Test
    void matchesOutOfOrderRepliesAndSeparatesReverseRequestsWithTheSameId() throws Exception {
        var mapper = new ObjectMapper();
        try (var rpc = dispatcher(startServer(), mapper)) {
            var first = rpc.requestAsync("test/hold", mapper.createObjectNode().put("n", 1), TIMEOUT);
            var second = rpc.requestAsync("test/hold", mapper.createObjectNode().put("n", 2), TIMEOUT);
            assertEquals(2, rpc.pendingCount());
            var approval = rpc.requestAsync("test/approval", mapper.createObjectNode().put("n", 3), TIMEOUT);
            assertEquals(3, approval.get(5, TimeUnit.SECONDS).path("n").asInt());
            assertFalse(first.isDone());
            assertFalse(second.isDone());
            rpc.requestAsync("test/release", mapper.createObjectNode(), TIMEOUT).get(5, TimeUnit.SECONDS);
            assertEquals(2, second.get().path("n").asInt());
            assertEquals(1, first.get().path("n").asInt());
        }
    }

    /** 在超时和取消后放行迟到的回执，确认新请求只收到自己的结果。 */
    @Test
    void lateRepliesAfterTimeoutAndCancellationDoNotSettleAnotherRequest() throws Exception {
        var mapper = new ObjectMapper();
        try (var rpc = dispatcher(startServer(), mapper)) {
            var expired = rpc.requestAsync("test/hold", mapper.createObjectNode().put("n", 1), Duration.ofMillis(50));
            var canceled = rpc.requestAsync("test/hold", mapper.createObjectNode().put("n", 2), TIMEOUT);
            assertTrue(canceled.cancel(false));
            assertInstanceOf(TimeoutException.class, failure(expired));
            await().atMost(Duration.ofSeconds(2)).until(() -> rpc.pendingCount() == 0);
            var live = rpc.requestAsync("test/release", mapper.createObjectNode().put("n", 3), TIMEOUT);
            assertEquals(3, live.get(5, TimeUnit.SECONDS).path("n").asInt());
            assertTrue(canceled.isCancelled());
            assertTrue(rpc.isAlive());
        }
    }

    /** 验证单次 RPC 的错误只传给对应的等待者，同一连接上其他请求仍可成功。 */
    @Test
    void rpcErrorOnlyFailsTheMatchingRequest() throws Exception {
        var mapper = new ObjectMapper();
        try (var rpc = dispatcher(startServer(), mapper)) {
            var held = rpc.requestAsync("test/hold", mapper.createObjectNode().put("n", 1), TIMEOUT);
            var params = mapper.createObjectNode();
            params.putArray("input").addObject().put("text", "rpc-error");
            var error = failure(rpc.requestAsync("turn/start", params, TIMEOUT));
            assertInstanceOf(IOException.class, error);
            assertTrue(error.getMessage().contains("bad parameter"));
            rpc.requestAsync("test/release", mapper.createObjectNode(), TIMEOUT).get(5, TimeUnit.SECONDS);
            assertEquals(1, held.get().path("n").asInt());
        }
    }

    /** 验证首段文本在轮次结束前送达，回调等待时仍能处理审批，后续增量按序到达且不混入其他轮次。 */
    @Test
    void streamsInOrderBeforeCompletionAndKeepsReadingWhileCallbackWaits() throws Exception {
        var mapper = new RecordingMapper();
        var parts = new ArrayList<String>();
        try (Runner runner = new CodexRunner(FakeAppServer.command(cwd), TIMEOUT, mapper)) {
            RunnerReply result = runner.run(new RunRequest(cwd, "stream", null), delta -> {
                assertFalse(mapper.readers.contains(Thread.currentThread()));
                parts.add(delta);
                if (parts.size() == 1) {
                    waitForApprovalDuringCallback(mapper);
                }
            });
            assertEquals(List.of("第一段", " ", "第二段\n"), parts);
            assertEquals("最终答复", result.getText());
            assertEquals("answer: next", runner.run(new RunRequest(cwd, "next", result.getSessionId())).getText());
        }
    }

    /** 让首个回调等待服务端确认，从而检验读取线程能否继续处理反向请求。 */
    private void waitForApprovalDuringCallback(RecordingMapper mapper) {
        try {
            Files.createFile(cwd.resolve("callback-ready"));
            assertTrue(mapper.refusalReceived.await(3, TimeUnit.SECONDS));
        } catch (IOException | InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    /** 等待异步请求失败并取出原始异常，限制等待时间以便发现未完成的请求。 */
    private static Throwable failure(CompletableFuture<?> future) {
        return assertThrows(ExecutionException.class, () -> future.get(5, TimeUnit.SECONDS)).getCause();
    }

    /** 单独测试 RPC 匹配逻辑时不需要绑定会话或轮次。 */
    private static CodexRpcDispatcher dispatcher(Process child, ObjectMapper mapper) {
        return new CodexRpcDispatcher(child, mapper, frame -> {}, cause -> {});
    }

    /** 使用生产代码的启动路径拉起模拟子进程。 */
    private Process startServer() throws IOException {
        return CodexStdio.launch(FakeAppServer.command(cwd));
    }
}
