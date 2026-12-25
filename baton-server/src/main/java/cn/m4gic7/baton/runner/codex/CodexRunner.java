package cn.m4gic7.baton.runner.codex;

import cn.m4gic7.baton.runner.Runner;
import cn.m4gic7.baton.runner.TurnInterruptedException;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/** Codex 执行入口，负责输入校验、串行调度、整次调用的超时和连接复用。 */
public final class CodexRunner implements Runner {
    /** Codex 可执行文件及前置参数，创建连接时才启动进程。 */
    private final List<String> command;
    /** 单次操作的总时限，包括握手、RPC、轮次通知和增量回调。 */
    private final Duration timeout;
    /** 各连接用来构造和解析协议消息的 JSON 映射器。 */
    private final ObjectMapper mapper;
    /** 普通任务依次执行。关闭操作不获取此锁，以便随时终止阻塞的任务。 */
    private final ReentrantLock slot = new ReentrantLock();
    /** 创建和摘除连接时同步更新状态，等待任务期间不持有对象监视器。 */
    private CodexAppServer server;
    /** 当前执行的任务。超时或关闭时可以取消任务，包括正在阻塞的用户回调。 */
    private volatile FutureTask<?> running;
    /** 每轮独立的停止信号。拿到执行名额后才发布，排队的对话和模型查询不会成为中断目标。 */
    private volatile CompletableFuture<Void> interruptSignal;
    /** 执行器一旦关闭就不再接受新任务。停止单轮对话不会修改这个标记。 */
    private boolean closed;

    /**
     * 读取 BATON_CODEX_BIN，未设置时使用 PATH 中的 codex。
     *
     * @param mapper 读写协议消息的 JSON 映射器
     * @return 使用两分钟操作时限、按需建立连接的执行器
     */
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

    /**
     * 支持带前置参数的启动命令，便于在离线测试中替换服务端。
     *
     * @param command 可执行文件及前置参数
     * @param timeout 单次操作的总时限
     * @param mapper 读写协议消息的 JSON 映射器
     * @throws IllegalArgumentException 时限为零或负数
     */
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
        var signal = new CompletableFuture<Void>();
        return execute(server -> server.runTurn(request, cwd, onDelta, signal), signal);
    }

    /**
     * 只读取一次当前轮次的信号，不获取整轮持有的 slot 锁。并发点击停止时只有首次完成信号的调用生效。
     *
     * @return 本次调用是否登记了新的停止请求，实际结果由 {@link #run(RunRequest, Consumer)} 报告
     */
    @Override
    public boolean interrupt() {
        CompletableFuture<Void> signal = interruptSignal;
        return signal != null && signal.complete(null);
    }

    /**
     * 在创建进程前拒绝无效输入，统一使用工作目录的真实路径。
     *
     * @param request 要执行的对话请求
     * @return 解析符号链接后的工作目录绝对路径
     * @throws IllegalArgumentException 缺少请求、提示词为空白或工作目录无效
     * @throws IOException 无法解析工作目录的真实路径
     */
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
        return execute(CodexAppServer::getModelCatalog, null);
    }

    /**
     * 在握手完成后执行的单次操作。
     *
     * @param <T> 对话答复或模型目录等操作结果的类型
     */
    @FunctionalInterface
    private interface Operation<T> {
        /**
         * 在指定连接上执行对话或目录查询。
         *
         * @param server 已完成握手的连接
         * @return 本次操作的结果
         * @throws IOException 请求失败、轮次被停止或连接断开
         */
        T run(CodexAppServer server) throws IOException;
    }

    /**
     * 同一实例一次只执行一个普通操作。排队时被中断不会影响当前任务。
     * 服务端确认主动中断时保留连接。其他执行失败后丢弃连接，避免重发可能已执行的任务。
     *
     * @param operation 需要串行执行的对话或模型查询
     * @param signal 本轮专属的停止信号，查询模型时传 {@code null}
     * @param <T> 操作的返回类型
     * @return 本次操作的结果
     * @throws IOException 执行失败、超时或本轮已被停止
     * @throws InterruptedException 调用线程在排队或等待期间被中断
     */
    private <T> T execute(Operation<T> operation, CompletableFuture<Void> signal) throws IOException, InterruptedException {
        slot.lockInterruptibly();
        try {
            return awaitTask(startTask(operation, signal));
        } catch (TurnInterruptedException e) {
            // 正常的协议中断不会破坏连接，下一轮可直接复用原进程和会话。
            throw e;
        } catch (IOException | InterruptedException e) {
            disconnect(false);
            throw e;
        } finally {
            interruptSignal = null;
            running = null;
            slot.unlock();
        }
    }

    /**
     * 将连接、任务和本轮停止信号一起登记，使握手和启动期间的停止请求也能保留。
     *
     * @param operation 握手后要执行的操作
     * @param signal 本轮的停止信号，模型查询没有该信号
     * @param <T> 操作的返回类型
     * @return 已在独立虚拟线程上启动的任务
     * @throws IOException 执行器已关闭或创建连接失败
     */
    private synchronized <T> FutureTask<T> startTask(Operation<T> operation, CompletableFuture<Void> signal) throws IOException {
        if (closed) {
            throw new IOException("CodexRunner is closed");
        }
        // 在创建进程前就发布信号，启动较慢时也能接收用户的停止请求。
        interruptSignal = signal;
        CodexAppServer current = connection();
        var task = new FutureTask<>(() -> {
            current.initializeOnce();
            return operation.run(current);
        });
        running = task;
        Thread.startVirtualThread(task);
        return task;
    }

    /**
     * 在任务登记期间复用健康连接，失效后先回收旧进程再创建新连接。
     *
     * @return 可供本次任务使用的连接
     * @throws IOException 启动子进程失败
     */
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

    /**
     * 握手、请求、轮次通知和用户回调共用这一次等待的时限。
     *
     * @param task 已启动的业务任务
     * @param <T> 任务返回值的类型
     * @return 任务成功完成后的结果
     * @throws IOException 调用失败、超时、被关闭或服务端确认本轮已停止
     * @throws InterruptedException Java 调用线程在等待时被中断
     */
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

    /**
     * 摘除连接后在锁外清理。活动任务需要强制中止，空闲连接可以正常退出。
     *
     * @param permanent 为 {@code true} 时永久关闭执行器，否则下次显式调用时允许重建连接
     */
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
            interruptSignal = null;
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
