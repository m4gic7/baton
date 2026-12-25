package cn.m4gic7.baton;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.EOFException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

/** 每条 stdio 连接只有一个 stdout 读取线程。当前由一个同步调用方依次消费响应和通知。 */
final class CodexRpcDispatcher implements AutoCloseable {
    static final int FRAME_CAPACITY = 256;
    private static final JsonNode END = MissingNode.getInstance();
    private final BlockingQueue<JsonNode> frames = new ArrayBlockingQueue<>(FRAME_CAPACITY);
    private final AtomicReference<IOException> failure = new AtomicReference<>();
    private final ReentrantLock writeLock = new ReentrantLock();
    private final Process process;
    private final ObjectMapper mapper;
    private final ObjectWriter writer;
    private final BufferedWriter stdin;
    private final Thread reader;

    CodexRpcDispatcher(Process process, ObjectMapper mapper) {
        this.process = process;
        this.mapper = mapper;
        this.writer = mapper.writer().without(SerializationFeature.INDENT_OUTPUT);
        this.stdin = process.outputWriter(StandardCharsets.UTF_8);
        this.reader = Thread.ofVirtual().name("codex-stdout-" + process.pid()).unstarted(this::readLoop);
        reader.start();
    }

    boolean isAlive() {
        return failure.get() == null && reader.isAlive() && process.isAlive();
    }

    private void readLoop() {
        try (BufferedReader stdout = process.inputReader(StandardCharsets.UTF_8)) {
            String line;
            while ((line = stdout.readLine()) != null) {
                if (line.isBlank() || failure.get() != null) {
                    continue;
                }
                JsonNode frame = mapper.readTree(line);
                if (frame == null || !frame.isObject()) {
                    throw new IOException("Invalid Codex app-server frame");
                }
                if (frame.has("method") && frame.hasNonNull("id")) {
                    // 即使业务线程空闲，也要及时拒绝尚不支持的反向请求。
                    ObjectNode reply = mapper.createObjectNode();
                    reply.set("id", frame.get("id"));
                    reply.putObject("error").put("code", -32601).put("message", "Unsupported client request");
                    write(reply);
                } else {
                    frames.put(frame);
                }
            }
            throw new EOFException("Codex app-server closed stdout before completing the request");
        } catch (IOException e) {
            fail(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            fail(new IOException("Codex stdout reader interrupted", e));
        } catch (RuntimeException e) {
            fail(new IOException("Codex stdout reader failed", e));
        }
    }

    /** 先交付 EOF 前已经读到的帧。队列满时放不进结束标记，排空后直接抛出原始异常。 */
    JsonNode read() throws IOException {
        IOException error = failure.get();
        if (error != null && frames.isEmpty()) {
            throw error;
        }
        try {
            JsonNode frame = frames.take();
            if (frame == END) {
                throw failure.get();
            }
            return frame;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrupted waiting for Codex app-server");
        }
    }

    /** 业务请求与读取线程的反向回复共用同一把写锁，换行和 flush 也在锁内。 */
    void write(ObjectNode frame) throws IOException {
        String line = writer.writeValueAsString(frame);
        writeLock.lock();
        try {
            IOException error = failure.get();
            if (error != null) {
                throw error;
            }
            stdin.write(line);
            stdin.write('\n');
            stdin.flush();
        } finally {
            writeLock.unlock();
        }
    }

    private boolean finish(IOException cause) {
        if (!failure.compareAndSet(null, cause)) {
            return false;
        }
        frames.offer(END);
        return true;
    }

    private void fail(IOException cause) {
        if (finish(cause)) {
            destroyProcessTree();
        }
    }

    private void destroyProcessTree() {
        try (var descendants = process.descendants()) {
            descendants.forEach(ProcessHandle::destroyForcibly);
        }
        process.destroyForcibly();
    }

    void abort() {
        // 先终止进程解除管道阻塞，不等写锁。interrupt 也能解除满队列上的 put。
        fail(new IOException("Codex app-server aborted"));
        stopReader();
    }

    @Override
    public void close() {
        if (!finish(new IOException("Codex app-server closed"))) {
            stopReader();
            return;
        }
        if (!writeLock.tryLock()) {
            destroyProcessTree();
            stopReader();
            return;
        }
        try {
            stdin.close();
            if (!process.waitFor(2, TimeUnit.SECONDS)) {
                destroyProcessTree();
            }
        } catch (IOException e) {
            destroyProcessTree();
        } catch (InterruptedException e) {
            destroyProcessTree();
            Thread.currentThread().interrupt();
        } finally {
            writeLock.unlock();
            stopReader();
        }
    }

    private void stopReader() {
        reader.interrupt();
        try {
            reader.join(Duration.ofSeconds(2));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
