package cn.m4gic7.baton.runner.codex;

import cn.m4gic7.baton.runner.model.RunRequest;
import cn.m4gic7.baton.runner.model.RunnerModel;
import cn.m4gic7.baton.runner.model.RunnerModelCatalog;
import cn.m4gic7.baton.runner.model.RunnerReply;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 管理一条 Codex App Server 连接。{@link CodexRunner} 在业务线程上依次执行初始化、
 * 会话切换和对话请求。{@link CodexRpcDispatcher} 在读取线程上分发响应和通知。
 * <p>
 * 一个会话（thread）可以包含多轮对话（turn）。例如连续追问两次时，两轮共用同一个
 * {@code threadId}，各自有独立的 {@code turnId}。每次 RPC 的顶层 {@code id} 只用来匹配请求和响应。
 */
final class CodexAppServer implements AutoCloseable {
    /** 中断请求被拒绝时保留诊断信息，原轮次仍可能正常完成。 */
    private static final Logger LOG = Logger.getLogger(CodexAppServer.class.getName());
    /** 负责发送请求、按请求 ID 匹配响应，并将通知和断线原因回传给本类。 */
    private final CodexRpcDispatcher rpc;
    /** 用于构造握手、会话、对话和模型查询所需的 JSON 参数。 */
    private final ObjectMapper mapper;
    /** 单次 RPC 写入后等待响应的时限。整次业务调用的时限由 {@link CodexRunner} 控制。 */
    private final Duration timeout;
    /** 业务线程登记当前轮次，读取线程据此转交通知。原子引用确保两个线程都能看到最新的登记。 */
    private final AtomicReference<CodexTurn> activeTurn = new AtomicReference<>();
    /** 当前连接是否已完成初始化握手。复用连接时无需重复握手。 */
    private boolean initialized;
    /** 当前连接已订阅的 Codex 会话 ID。值为 {@code null} 时尚未绑定会话或已取消订阅。 */
    private String attachedThread;

    /**
     * 启动子进程并建立独立的 RPC 连接。首次调用业务方法前，由执行器调用 {@link #initializeOnce()}。
     *
     * @param command 启动命令，首项为可执行文件名或路径，其余各项为前置参数
     * @param mapper 构造请求参数和读写 JSON 消息所用的映射器
     * @param timeout 每次 RPC 等待响应的最长时间
     * @throws IOException 子进程启动失败
     */
    CodexAppServer(List<String> command, ObjectMapper mapper, Duration timeout) throws IOException {
        this.mapper = mapper;
        this.timeout = timeout;
        // 将本类的两个方法作为回调交给分发器。收到通知时调用 onNotification，连接关闭时调用 onDisconnect。
        this.rpc = new CodexRpcDispatcher(CodexStdio.launch(command), mapper, this::onNotification, this::onDisconnect);
    }

    /**
     * 在当前连接上完成一次初始化握手。握手成功后，后续对话和模型查询都可以复用这条连接。
     *
     * @throws IOException 初始化请求失败、等待响应超时或中断，或发送就绪通知失败
     */
    void initializeOnce() throws IOException {
        if (initialized) {
            return;
        }
        ObjectNode params = mapper.createObjectNode();
        params.putObject("clientInfo").put("name", "baton").put("title", "Baton").put("version", "1.0");
        // initialize 是请求，需等待响应。initialized 是通知，写入成功就可以继续。
        request("initialize", params);
        rpc.sendNotification("initialized");
        initialized = true;
    }

    /**
     * 在指定会话中发起一轮对话。先等待 {@code turn/start} 响应以确定轮次 ID，
     * 再由 {@link CodexTurn} 根据 {@code turn/completed} 通知确认本轮状态并提取最终答复。
     *
     * @param request 本轮的提示词、可选会话 ID、模型和推理等级等配置
     * @param cwd 执行器已校验并解析出的工作目录真实路径
     * @param onDelta 在业务线程上接收文本片段的回调，传 {@code null} 时只等待最终答复
     * @param interruptSignal 执行器为本轮单独创建的停止信号，可能在启动响应返回前就已触发
     * @return 包含会话 ID 和最终答复的结果，下轮可传回此会话 ID 继续对话
     * @throws IOException 已有轮次在执行、会话绑定或启动失败、等待中断、连接断开、轮次或回调执行失败
     */
    RunnerReply runTurn(RunRequest request, String cwd, Consumer<String> onDelta,
                        CompletableFuture<Void> interruptSignal) throws IOException {
        String threadId = attach(request, cwd);
        var turn = new CodexTurn(threadId, onDelta);
        // 仅在没有活动轮次时登记。先登记再发送，即使通知比启动响应先到，CodexTurn 也能暂存它。
        if (!activeTurn.compareAndSet(null, turn)) {
            throw new IOException("Codex already has an active turn");
        }
        try {
            ObjectNode params = turnParams(request, cwd, threadId);
            // 第四个参数是分发器的 onResult 回调。读取线程先记录 result.turn.id，再按顺序处理暂存的通知。
            var started = rpc.requestAsync("turn/start", params, timeout,
                    result -> turn.started(requiredId(result.path("turn"), "turn/start")));
            // 第一次等待只确认启动请求成功，收到响应时 Codex 可能还在生成回答。
            CodexRpcDispatcher.await(started);
            // 绑定本轮的两个 ID。启动期间已点击停止时也会执行，绝不重新查询当前活动轮次。
            turn.enableInterrupt(interruptSignal, turnId -> interrupt(threadId, turnId));
            // 第二次等待期间，业务线程按顺序调用 onDelta，直到本轮有最终结果或失败。
            return turn.awaitReply();
        } finally {
            // 成功和异常退出都清理登记。只有引用仍指向本轮时才清空，避免误删其他轮次。
            activeTurn.compareAndSet(turn, null);
        }
    }

    /**
     * 在原连接上异步请求中断。RPC 回执只表示请求已受理，轮次结果仍由匹配的完成通知决定。
     *
     * @param threadId 目标会话 ID
     * @param turnId 目标轮次 ID
     * @return 中断请求的回执，若完成通知先到则可取消本地等待
     */
    private CompletableFuture<JsonNode> interrupt(String threadId, String turnId) {
        ObjectNode params = mapper.createObjectNode().put("threadId", threadId).put("turnId", turnId);
        var response = rpc.requestAsync("turn/interrupt", params, timeout);
        response.whenCompleteAsync((value, error) -> {
            if (error != null && !response.isCancelled() && rpc.isAlive()) {
                LOG.log(Level.WARNING, "中断请求失败，仍等待本轮的最终状态。{0}", error.getMessage());
            }
        }, Thread::startVirtualThread);
        return response;
    }

    /**
     * 确定本轮使用的会话。指定当前会话 ID 时直接复用，指定其他 ID 时恢复对应会话，
     * 未提供有效 ID 时新建会话。
     *
     * @param request 通过其中的 {@code sessionId} 选择会话，并读取可选的模型配置
     * @param cwd 新建或恢复会话时传给 Codex 的工作目录
     * @return 已绑定的 Codex 会话 ID，供本轮请求的 {@code threadId} 字段使用
     * @throws IOException 取消订阅、新建或恢复会话失败，响应缺少会话 ID，或恢复的 ID 与指定值不一致
     */
    private String attach(RunRequest request, String cwd) throws IOException {
        String requested = request.getSessionId();
        if (attachedThread != null && attachedThread.equals(requested)) {
            return attachedThread;
        }
        if (attachedThread != null) {
            // 在同一连接上切换会话时先停止接收旧会话的通知，旧会话的历史记录仍然保留。
            request("thread/unsubscribe", mapper.createObjectNode().put("threadId", attachedThread));
            attachedThread = null;
        }
        boolean resume = present(requested);
        String method = resume ? "thread/resume" : "thread/start";
        ObjectNode options = threadOptions(request, cwd);
        if (resume) {
            options.put("threadId", requested);
        }
        String id = requiredId(request(method, options).path("thread"), method);
        if (resume && !requested.equals(id)) {
            throw new IOException("Codex resumed a different thread than requested");
        }
        attachedThread = id;
        return id;
    }

    /**
     * 组装 {@code thread/start} 和 {@code thread/resume} 共用的参数，设置只读沙箱并禁用审批请求。
     *
     * @param request 提供可选模型名，未指定时省略 {@code model} 字段，沿用服务端配置
     * @param cwd 会话的工作目录
     * @return 会话参数对象，恢复历史会话时由调用方补上 {@code threadId}
     */
    private ObjectNode threadOptions(RunRequest request, String cwd) {
        ObjectNode options = mapper.createObjectNode().put("cwd", cwd)
                .put("sandbox", "read-only").put("approvalPolicy", "never");
        if (present(request.getModel())) {
            options.put("model", request.getModel());
        }
        return options;
    }

    /**
     * 组装 {@code turn/start} 的参数。每轮显式指定只读沙箱、关闭工具的网络访问，并按需传入模型选项。
     *
     * @param request 提供用户提示词、可选模型和推理等级
     * @param cwd 本轮使用的工作目录
     * @param threadId 本轮所属的会话 ID，由 {@link #attach(RunRequest, String)} 返回
     * @return 直接放入启动请求 {@code params} 字段的 JSON 对象
     */
    private ObjectNode turnParams(RunRequest request, String cwd, String threadId) {
        ObjectNode params = mapper.createObjectNode().put("threadId", threadId).put("cwd", cwd)
                .put("approvalPolicy", "never");
        params.putObject("sandboxPolicy").put("type", "readOnly").put("networkAccess", false);
        // 协议用 input 数组表示输入。这里发送一条纯文本，text_elements 留空。
        params.putArray("input").addObject().put("type", "text").put("text", request.getPrompt())
                .putArray("text_elements");
        if (present(request.getModel())) {
            params.put("model", request.getModel());
        }
        if (present(request.getEffort())) {
            params.put("effort", request.getEffort());
        }
        return params;
    }

    /**
     * 分发器在读取线程上调用此方法。没有活动轮次时忽略通知，否则由 {@link CodexTurn}
     * 核对会话 ID、轮次 ID 和事件类型，将文本片段放入队列或结束本轮等待。
     *
     * @param frame 含 {@code method} 和 {@code params} 的完整通知，例如 {@code item/agentMessage/delta}
     * @throws IOException 启动响应前暂存的事件过多，或文本回调消费过慢导致队列积压超限
     */
    private void onNotification(JsonNode frame) throws IOException {
        CodexTurn turn = activeTurn.get();
        if (turn != null) {
            turn.accept(frame);
        }
    }

    /**
     * 连接关闭时结束仍在等待的轮次。分发器会处理尚未收到响应的 RPC，
     * 这里还要唤醒已收到启动响应、仍在等待 {@code turn/completed} 的业务线程。
     *
     * @param cause 分发器传来的首次关闭原因，作为当前轮次的失败原因
     */
    private void onDisconnect(IOException cause) {
        CodexTurn turn = activeTurn.get();
        if (turn != null) {
            turn.fail(cause);
        }
    }

    /**
     * 逐页请求 {@code model/list}，将各页可见模型合并为一份目录。
     *
     * @return 包含模型标识、显示名和可选推理等级的目录，成功时错误信息为 {@code null}
     * @throws IOException 请求失败、响应缺少模型数组，或服务端重复返回已使用的分页游标
     */
    RunnerModelCatalog getModelCatalog() throws IOException {
        List<RunnerModel> models = new ArrayList<>();
        var seen = new HashSet<String>();
        ObjectNode params = mapper.createObjectNode().put("includeHidden", false);
        while (true) {
            JsonNode page = request("model/list", params);
            appendVisibleModels(page.path("data"), models);
            String cursor = page.path("nextCursor").textValue();
            if (!present(cursor)) {
                return new RunnerModelCatalog(models, null);
            }
            // HashSet.add 在游标已存在时返回 false，防止反复请求同一页或在多页之间循环。
            if (!seen.add(cursor)) {
                throw new IOException("Codex model/list returned a repeated cursor");
            }
            params.put("cursor", cursor);
        }
    }

    /**
     * 解析一页模型，跳过隐藏项和缺少有效标识的项。优先读取 {@code model}，
     * 字段缺失或为 {@code null} 时再读取 {@code id}。
     *
     * @param rows 当前页响应中的 {@code data} 数组
     * @param models 累积各页结果的列表，本页可见模型会按返回顺序追加到末尾
     * @throws IOException 当前页的 {@code data} 字段缺失或类型不是数组
     */
    private static void appendVisibleModels(JsonNode rows, List<RunnerModel> models) throws IOException {
        if (!rows.isArray()) {
            throw new IOException("Codex model/list returned no data array");
        }
        for (JsonNode row : rows) {
            String id = row.path("model").asText(row.path("id").asText());
            if (!row.path("hidden").asBoolean() && present(id)) {
                models.add(new RunnerModel(id, row.path("displayName").asText(id), reasoningEfforts(row)));
            }
        }
    }

    /**
     * 从模型的 {@code supportedReasoningEfforts} 中提取可选推理等级。
     *
     * @param model 模型目录中单个模型的 JSON 对象
     * @return 按服务端声明顺序排列的非空白等级，未提供有效等级时返回空列表
     */
    private static List<String> reasoningEfforts(JsonNode model) {
        var efforts = new ArrayList<String>();
        for (JsonNode level : model.path("supportedReasoningEfforts")) {
            String effort = level.path("reasoningEffort").asText();
            if (present(effort)) {
                efforts.add(effort);
            }
        }
        return efforts;
    }

    /**
     * 发送 RPC 请求并在业务线程上同步等待对应响应。等待期间，读取线程继续处理响应和通知。
     *
     * @param method RPC 方法名，例如 {@code thread/start} 或 {@code model/list}
     * @param params 该方法所需的 JSON 参数对象
     * @return 匹配本次请求 ID 的响应中的 {@code result} 字段
     * @throws IOException 发送失败、服务端返回错误、响应无效、连接断开、等待超时或中断
     */
    private JsonNode request(String method, ObjectNode params) throws IOException {
        return CodexRpcDispatcher.await(rpc.requestAsync(method, params, timeout));
    }

    /**
     * 校验并提取 Codex 分配的会话或轮次 ID，用于匹配后续通知。
     *
     * @param node 响应中的 {@code result.thread} 或 {@code result.turn} 对象
     * @param method 发出请求时的方法名，校验失败时用于指出哪个方法返回了异常数据
     * @return 对象中非空白的字符串 ID
     * @throws IOException ID 缺失、类型不是字符串或内容为空白
     */
    private static String requiredId(JsonNode node, String method) throws IOException {
        String id = node.path("id").textValue();
        if (!present(id)) {
            throw new IOException("Codex " + method + " returned no ID");
        }
        return id;
    }

    /**
     * 判断可选字符串是否提供了有效内容。
     *
     * @param value 待检查的字符串，可以为 {@code null}
     * @return 至少包含一个非空白字符时返回 {@code true}
     */
    private static boolean present(String value) {
        return value != null && !value.isBlank();
    }

    /**
     * 供执行器在下一次调用前判断当前连接能否复用。
     *
     * @return 连接尚未关闭、子进程和读取线程均存活时返回 {@code true}
     */
    boolean isAlive() {
        return rpc.isAlive();
    }

    /** 超时、取消或连接失效时强制中止子进程，通过断线回调结束等待中的请求和轮次。 */
    void abort() {
        rpc.abort();
    }

    /** 关闭空闲连接并回收子进程。Codex 的会话历史仍可通过会话 ID 在新连接上恢复。 */
    @Override
    public void close() {
        rpc.close();
    }
}
