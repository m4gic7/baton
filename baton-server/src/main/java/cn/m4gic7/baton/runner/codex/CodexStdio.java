package cn.m4gic7.baton.runner.codex;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 管理一个 Codex App Server 子进程。流的名称以子进程为准。
 * Java 通过 {@link #writeLine(String)} 写入子进程的 stdin，
 * 读取线程从子进程的 stdout 取出每一行，交给 {@link Listener#onLine(String)}。
 * 子进程的 stderr 直接输出到父进程的错误流，供排查启动和运行问题。
 */
final class CodexStdio implements AutoCloseable {
    /** 等待子进程退出和等待读取线程结束时各自的最长等待时间。 */
    private static final Duration CLOSE_TIMEOUT = Duration.ofSeconds(2);

    /** 由上层协议处理器实现，接收逐行消息和连接关闭通知。 */
    interface Listener {
        /**
         * 在读取线程上按顺序处理一条消息。处理完成后才会读取下一行。
         *
         * @param line 从子进程 stdout 读到的非空白文本，已去掉行尾换行符
         * @throws IOException 消息无法解析或处理时抛出，读取线程将关闭连接
         */
        void onLine(String line) throws IOException;

        /**
         * 由首次关闭连接的线程调用一次，让上层结束尚未完成的请求和轮次。
         *
         * @param cause 首次关闭的原因。主动关闭时也会提供异常，供等待中的调用方判断连接已结束
         */
        void onClosed(IOException cause);
    }

    /** 当前连接对应的 App Server 子进程，用于检查存活状态和回收进程。 */
    private final Process process;
    /** Java 端的 UTF-8 写入器，写入的数据由子进程从标准输入读取。 */
    private final BufferedWriter stdin;
    /** 接收消息和关闭通知的监听器，当前由 {@link CodexRpcDispatcher} 实现。 */
    private final Listener listener;
    /** 当前连接唯一的读取线程，构造时创建，调用 {@link #start()} 后开始读取 stdout。 */
    private final Thread reader;
    /** 串行写入业务请求和反向请求的回复，防止两条消息交错。 */
    private final ReentrantLock writeLock = new ReentrantLock();
    /** 保存首次关闭原因。值为 {@code null} 时连接尚未关闭，后续写入失败时可复用原始异常。 */
    private final AtomicReference<IOException> closed = new AtomicReference<>();

    /**
     * 启动子进程，自动在命令末尾追加 {@code app-server --listen stdio://}。
     * 例如传入 {@code List.of("codex")} 时，实际执行 {@code codex app-server --listen stdio://}。
     *
     * @param command 首项为可执行文件名或路径，其余各项为独立的前置参数，原列表不会被修改
     * @return 已启动的子进程，供构造器接管其标准输入和标准输出
     * @throws IOException 可执行文件不存在、没有执行权限或系统无法创建进程
     */
    static Process launch(List<String> command) throws IOException {
        var args = new ArrayList<>(command);
        args.addAll(List.of("app-server", "--listen", "stdio://"));
        return new ProcessBuilder(args).redirectError(ProcessBuilder.Redirect.INHERIT).start();
    }

    /**
     * 接管子进程的管道并创建读取线程。调用方完成自身初始化后再调用 {@link #start()}，
     * 避免在监听器尚未准备好时收到消息。
     *
     * @param process 已启动的 App Server 子进程，其 stdin 和 stdout 均通过管道连接至 Java
     * @param listener 接收完整消息和首次关闭原因的协议处理器
     */
    CodexStdio(Process process, Listener listener) {
        this.process = process;
        this.listener = listener;
        this.stdin = process.outputWriter(StandardCharsets.UTF_8);
        this.reader = Thread.ofVirtual().name("codex-stdout-" + process.pid()).unstarted(this::readLoop);
    }

    /**
     * 启动此连接唯一的 stdout 读取线程，每个实例只能启动一次。
     *
     * @throws IllegalThreadStateException 读取线程已经启动过，包括已运行结束的情况
     */
    void start() {
        reader.start();
    }

    /**
     * 检查当前连接是否可以继续复用。
     *
     * @return 连接尚未关闭、读取线程和子进程均存活时返回 {@code true}
     */
    boolean isAlive() {
        return closed.get() == null && reader.isAlive() && process.isAlive();
    }

    /**
     * 从 stdout 逐行读取 UTF-8 文本，等待新数据时只阻塞当前读取线程。
     * 子进程退出后先读完管道中剩余的消息，再报告流结束，避免丢失最后一条回执。
     */
    private void readLoop() {
        try (BufferedReader stdout = process.inputReader(StandardCharsets.UTF_8)) {
            String line;
            while ((line = stdout.readLine()) != null) {
                if (!line.isBlank() && closed.get() == null) {
                    listener.onLine(line);
                }
            }
            fail(new EOFException("Codex app-server closed stdout before completing the request"));
        } catch (IOException e) {
            fail(e);
        } catch (RuntimeException e) {
            fail(new IOException("Codex stdout reader failed", e));
        }
    }

    /**
     * 向子进程的 stdin 写入一条消息，自动追加换行符并刷新缓冲区。
     * 写锁覆盖这三个步骤，确保并发发送时每条消息都独占一行。
     *
     * @param line 上层已序列化的单行 JSON 文本，无需附加换行符。正文中的换行应已转义
     * @throws IOException 连接已关闭，或写入、刷新管道失败
     */
    void writeLine(String line) throws IOException {
        writeLock.lock();
        try {
            IOException cause = closed.get();
            if (cause != null) {
                throw cause;
            }
            stdin.write(line);
            stdin.write('\n');
            stdin.flush();
        } catch (IOException e) {
            fail(e);
            throw e;
        } finally {
            writeLock.unlock();
        }
    }

    /**
     * 原子地记录关闭原因并通知监听器，避免读写线程同时报错时重复清理。
     *
     * @param cause 本次关闭的原因，可能来自读写故障、主动关闭或强制中止
     * @return 首次登记成功时返回 {@code true}，由当前调用方清理进程。已有关闭原因时返回 {@code false}
     */
    private boolean finish(IOException cause) {
        if (!closed.compareAndSet(null, cause)) {
            return false;
        }
        listener.onClosed(cause);
        return true;
    }

    /**
     * 连接故障时直接终止进程，解除阻塞的管道操作，无需先获取写锁。
     *
     * @param cause 触发断开的异常，首次报告的原因将传给监听器和后续写入者
     */
    private void fail(IOException cause) {
        if (finish(cause)) {
            destroyProcessTree();
        }
    }

    /** 先清理派生进程，再终止 App Server 本身。 */
    private void destroyProcessTree() {
        try (var descendants = process.descendants()) {
            descendants.forEach(ProcessHandle::destroyForcibly);
        }
        process.destroyForcibly();
    }

    /** 超时或取消时强制断开管道，并等待读取线程退出。 */
    void abort() {
        fail(new IOException("Codex app-server aborted"));
        stopReader();
    }

    /** 空闲关闭时先让子进程自行退出，管道正忙或子进程未按时退出时再强制终止。 */
    @Override
    public void close() {
        if (finish(new IOException("Codex app-server closed"))) {
            closeInput();
        }
        stopReader();
    }

    /** 关闭标准输入，并限制等待子进程退出的时间。 */
    private void closeInput() {
        if (!writeLock.tryLock()) {
            destroyProcessTree();
            return;
        }
        try {
            stdin.close();
            if (!process.waitFor(CLOSE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                destroyProcessTree();
            }
        } catch (IOException e) {
            destroyProcessTree();
        } catch (InterruptedException e) {
            destroyProcessTree();
            Thread.currentThread().interrupt();
        } finally {
            writeLock.unlock();
        }
    }

    /** 限时等待读取线程结束，避免由读取线程发起关闭时等待自身。 */
    private void stopReader() {
        if (Thread.currentThread() == reader) {
            return;
        }
        reader.interrupt();
        try {
            reader.join(CLOSE_TIMEOUT);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
