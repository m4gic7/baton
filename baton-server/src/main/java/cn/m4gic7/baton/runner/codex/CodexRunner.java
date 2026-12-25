package cn.m4gic7.baton.runner.codex;

import cn.m4gic7.baton.runner.Runner;
import cn.m4gic7.baton.runner.model.RunRequest;
import cn.m4gic7.baton.runner.model.RunnerModelCatalog;
import cn.m4gic7.baton.runner.model.RunnerReply;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/** Codex 执行入口，负责输入校验、串行调度、整次调用的超时和连接复用。 */
public final class CodexRunner implements Runner {
    private final List<String> command;
    private final Duration timeout;
    private final ObjectMapper mapper;
    /** 普通任务依次执行。关闭操作不获取此锁，以便随时终止阻塞的任务。 */
    private final ReentrantLock slot = new ReentrantLock();
    /** 创建和摘除连接时同步更新状态，等待任务期间不持有对象监视器。 */
    private CodexAppServer server;
    private volatile FutureTask<?> running;
    private boolean closed;

    /** Spring、控制台和本机集成测试共用相同的可执行文件和超时配置。 */
    public static CodexRunner fromEnvironment(ObjectMapper mapper) {
        return new CodexRunner(System.getenv().getOrDefault("BATON_CODEX_BIN", "codex"),
                Duration.ofMinutes(2), mapper);
    }

    /**
     * 创建按需启动进程的执行器。
     * @param binary Codex 可执行文件名或绝对路径
     * @param timeout 单次操作的总时限，必须大于零
     * @param mapper 读写 App Server 消息所用的 JSON 映射器
     */
    public CodexRunner(String binary, Duration timeout, ObjectMapper mapper) {
        this(List.of(binary), timeout, mapper);
    }

    /** 支持带前置参数的启动命令，便于在离线测试中替换服务端。 */
    CodexRunner(List<String> command, Duration timeout, ObjectMapper mapper) {
        if (timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("Expected a positive Codex timeout");
        }
        this.command = List.copyOf(command);
        this.timeout = timeout;
        this.mapper = Objects.requireNonNull(mapper);
    }

    /**
     * 校验本轮请求后按顺序执行，等待本轮结束再返回。
     * @param request 工作目录、提示词、可选会话 ID 和模型配置
     * @param onDelta 在业务线程上执行的增量回调，传空时只返回最终答复
     * @throws IOException 连接、协议、轮次或回调失败，或超过整轮时限
     * @throws InterruptedException 排队或等待结果时调用线程被中断
     */
    @Override
    public RunnerReply run(RunRequest request, Consumer<String> onDelta) throws IOException, InterruptedException {
        String cwd = validateAndResolveDirectory(request);
        return execute(server -> server.runTurn(request, cwd, onDelta));
    }

    /** 在创建进程前拒绝无效输入，统一使用工作目录的真实路径。 */
    private static String validateAndResolveDirectory(RunRequest request) throws IOException {
        if (request == null || request.getPrompt() == null || request.getPrompt().isBlank()
                || request.getCwd() == null || !Files.isDirectory(request.getCwd())) {
            throw new IllegalArgumentException("Expected an existing directory and a nonempty prompt");
        }
        return request.getCwd().toRealPath().toString();
    }

    /** 目录查询与对话共用同一连接和超时策略。 */
    @Override
    public RunnerModelCatalog getModelCatalog() throws IOException, InterruptedException {
        return execute(CodexAppServer::getModelCatalog);
    }

    /** 在握手完成后执行的单次操作。 */
    @FunctionalInterface
    private interface Operation<T> {
        /** 在指定连接上执行对话或目录查询。 */
        T run(CodexAppServer server) throws IOException;
    }

    /**
     * 同一实例一次只执行一个普通操作。排队时被中断不会影响当前任务。
     * 执行失败后丢弃连接，下一次显式调用才重建，避免重发可能已执行的任务。
     */
    private <T> T execute(Operation<T> operation) throws IOException, InterruptedException {
        slot.lockInterruptibly();
        try {
            return awaitTask(startTask(operation));
        } catch (IOException | InterruptedException e) {
            disconnect(false);
            throw e;
        } finally {
            running = null;
            slot.unlock();
        }
    }

    /** 将连接与任务一起登记，确保并发关闭时可以取消握手、管道等待或正在执行的回调。 */
    private synchronized <T> FutureTask<T> startTask(Operation<T> operation) throws IOException {
        if (closed) {
            throw new IOException("CodexRunner is closed");
        }
        CodexAppServer current = connection();
        var task = new FutureTask<>(() -> {
            current.initializeOnce();
            return operation.run(current);
        });
        running = task;
        Thread.startVirtualThread(task);
        return task;
    }

    /** 在任务登记期间复用健康连接，失效后先回收旧进程再创建新连接。 */
    private CodexAppServer connection() throws IOException {
        if (server != null && server.isAlive()) {
            return server;
        }
        if (server != null) {
            server.abort();
        }
        server = new CodexAppServer(command, mapper, timeout);
        return server;
    }

    /** 握手、请求、轮次通知和用户回调共用这一次等待的时限。 */
    private <T> T awaitTask(FutureTask<T> task) throws IOException, InterruptedException {
        try {
            return task.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new IOException("Codex app-server timed out after " + timeout, e);
        } catch (CancellationException e) {
            throw new IOException("CodexRunner is closed", e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof IOException io) {
                throw io;
            }
            throw new IOException("Codex app-server request failed", e.getCause());
        }
    }

    /** 摘除连接后在锁外清理。活动任务需要强制中止，空闲连接可以正常退出。 */
    private void disconnect(boolean permanent) {
        CodexAppServer current;
        FutureTask<?> task;
        synchronized (this) {
            if (permanent) {
                closed = true;
            }
            current = server;
            server = null;
            task = running;
            running = null;
        }
        if (current == null) {
            return;
        }
        if (task != null) {
            task.cancel(true);
            current.abort();
        } else {
            current.close();
        }
    }

    /** 永久关闭执行器，之后的请求不能重新启动进程。 */
    @Override
    public void close() {
        disconnect(true);
    }
}
