package cn.m4gic7.baton;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.EOFException;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
class CodexRpcDispatcherTest {
    @TempDir Path cwd;

    /** 记录实际解析 stdout 的线程，避免通过线程名推测是否复用。 */
    private static final class RecordingMapper extends ObjectMapper {
        final Set<Thread> readers = ConcurrentHashMap.newKeySet();
        final CountDownLatch refusalReceived = new CountDownLatch(1);
        final CountDownLatch overflowRead = new CountDownLatch(1);

        @Override
        public JsonNode readTree(String content) throws JsonProcessingException {
            readers.add(Thread.currentThread());
            JsonNode frame = super.readTree(content);
            if ("test/refusalReceived".equals(frame.path("method").asText())) {
                refusalReceived.countDown();
            }
            if (frame.path("id").asInt() == CodexRpcDispatcher.FRAME_CAPACITY + 1) {
                overflowRead.countDown();
            }
            return frame;
        }
    }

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

    @Test
    void concurrentWritersKeepLongMultilineFramesIntact() throws Exception {
        var mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
        String payload = "换行\n\"Baton\"".repeat(1500);
        try (var writers = Executors.newFixedThreadPool(4);
             var rpc = new CodexRpcDispatcher(startServer(), mapper)) {
            var writes = new ArrayList<Future<?>>();
            var expected = new HashSet<Integer>();
            for (int id = 1; id <= 24; id++) {
                expected.add(id);
                var frame = mapper.createObjectNode().put("id", id).put("method", "test/echo");
                frame.putObject("params").put("payload", payload + id);
                writes.add(writers.submit(() -> {
                    rpc.write(frame);
                    return null;
                }));
            }
            for (Future<?> write : writes) {
                write.get(5, TimeUnit.SECONDS);
            }
            while (!expected.isEmpty()) {
                JsonNode reply = rpc.read();
                int id = reply.path("id").asInt();
                assertTrue(expected.remove(id), "Unexpected response ID " + id);
                assertEquals(payload + id, reply.at("/result/payload").asText());
            }
        }
    }

    @Test
    void abortReleasesReaderWhenNoOneIsDrainingTheFullQueue() throws Exception {
        var mapper = new RecordingMapper();
        Process child = startServer();
        try (var rpc = new CodexRpcDispatcher(child, mapper)) {
            for (int id = 1; id <= CodexRpcDispatcher.FRAME_CAPACITY + 1; id++) {
                rpc.write(mapper.createObjectNode().put("id", id).put("method", "test/echo").put("params", id));
            }
            // 最后一帧已解析，但队列一直没有消费者。
            assertTrue(mapper.overflowRead.await(5, TimeUnit.SECONDS));
            rpc.abort();
            assertTrue(child.waitFor(3, TimeUnit.SECONDS));
            assertTrue(mapper.readers.stream().noneMatch(Thread::isAlive));
        }
    }

    @Test
    void eofPreservesBufferedFramesAndRejectsFurtherReadsAndWrites() throws Exception {
        var mapper = new RecordingMapper();
        Process child = startServer();
        try (var rpc = new CodexRpcDispatcher(child, mapper)) {
            rpc.write(mapper.createObjectNode().put("id", 1).put("method", "initialize"));
            var exit = mapper.createObjectNode().put("id", 2).put("method", "turn/start");
            exit.putObject("params").putArray("input").addObject().put("text", "exit");
            rpc.write(exit);
            assertTrue(child.waitFor(5, TimeUnit.SECONDS));
            assertEquals(1, rpc.read().path("id").asInt());
            assertThrows(EOFException.class, rpc::read);
            assertThrows(EOFException.class, rpc::read);
            assertThrows(IOException.class, () -> rpc.write(exit));
            assertFalse(rpc.isAlive());
        }
        assertTrue(mapper.readers.stream().noneMatch(Thread::isAlive));
    }

    private Process startServer() throws IOException {
        var args = new ArrayList<>(FakeAppServer.command(cwd));
        args.addAll(List.of("app-server", "--listen", "stdio://"));
        return new ProcessBuilder(args).redirectError(ProcessBuilder.Redirect.INHERIT).start();
    }
}
