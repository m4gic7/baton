package cn.m4gic7.baton.runner.codex;

import cn.m4gic7.baton.runner.TurnInterruptedException;
import cn.m4gic7.baton.runner.model.RunnerReply;
import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * 管理一次提问到收到最终答复的全过程。{@link CodexAppServer} 每发起一轮对话就创建一个实例。
 * 同一会话的多轮对话共用 {@code threadId}，每轮有自己的 {@code turnId}。
 * <p>
 * 读取线程通过 {@link #started(String)} 记录轮次 ID，通过 {@link #accept(JsonNode)} 接收通知。
 * 业务线程调用 {@link #awaitReply()}，按顺序将文本片段交给用户回调，最后取得完整答复。
 */
final class CodexTurn {
    /** 收到启动响应前最多暂存的候选事件数，避免轮次 ID 迟迟未返回时持续占用内存。 */
    static final int MAX_EARLY_EVENTS = 256;
    /** 业务线程尚未取走的文本片段数量上限，按片段计数，不包含结束信号。 */
    static final int MAX_PENDING_DELTAS = 1024;
    /** 队列中的结束信号。空字符串不会作为正文入队，业务线程取到它就停止读取文本。 */
    private static final String END = "";
    /** 本轮所属的 Codex 会话 ID，用于过滤其他会话的通知，也会随最终答复返回给调用方。 */
    private final String threadId;
    /** 轮次 ID 尚未确定时，按到达顺序暂存本会话的候选事件。只有读取线程访问这个队列。 */
    private final Deque<Event> early = new ArrayDeque<>();
    /** 保存整轮对话的最终答复或失败原因。收到 turn/start 响应时，本轮可能还在生成文本。 */
    private final CompletableFuture<RunnerReply> result = new CompletableFuture<>();
    /** 用户提供的流式文本回调，由业务线程逐段调用。值为 {@code null} 时只返回最终答复。 */
    private final Consumer<String> onDelta;
    /** 读取线程将文本片段放入此阻塞队列，业务线程从中取出。未订阅流式输出时为 {@code null}。 */
    private final ArrayBlockingQueue<String> deltas;
    /** 由 {@code turn/start} 响应中的 {@code result.turn.id} 确定，收到响应前为 {@code null}。 */
    private String turnId;
    /** 发送线程登记主动中断，读取线程据此区分主动停止和意外中断。 */
    private volatile boolean interruptSent;
    /** 最近一次从 {@code item/completed} 中取得的完整助手答复，流式片段不会拼接到这里。 */
    private String text = "";

    /**
     * 将不同格式的通知整理为同一种事件，便于暂存和即时处理时共用同一套判断逻辑。
     *
     * @param turnId 从通知中提取的轮次 ID，处理时与当前轮次的 ID 比较
     * @param method 通知的方法名，例如 {@code item/agentMessage/delta} 或 {@code turn/completed}
     * @param params 通知的参数对象，包含文本片段、完整消息或轮次状态等具体内容
     */
    private record Event(String turnId, String method, JsonNode params) {}

    /**
     * 在发送 {@code turn/start} 前创建本轮状态。此时已知会话 ID，轮次 ID 要等启动响应返回后才能确定。
     *
     * @param threadId 创建或恢复会话时 Codex 返回的会话 ID
     * @param onDelta 接收每段新增文本的回调，传 {@code null} 时不分配文本队列
     */
    CodexTurn(String threadId, Consumer<String> onDelta) {
        this.threadId = threadId;
        this.onDelta = onDelta;
        // 多分配一个位置给 END，即使待处理的文本片段已达上限，仍能放入结束信号。
        deltas = onDelta == null ? null : new ArrayBlockingQueue<>(MAX_PENDING_DELTAS + 1);
        if (deltas != null) {
            // 先注册回调。本轮成功或失败时，都会在队尾放入 END，唤醒阻塞在 take() 上的业务线程。
            result.whenComplete((reply, error) -> deltas.offer(END));
        }
    }

    /**
     * 收到 {@code turn/start} 的成功响应时，分发器在读取线程上调用此方法。
     * 记录本轮 ID 后，从队首依次取出提前到达的事件，交给 {@link #apply(Event)} 核对归属并处理。
     *
     * @param id 启动响应中经过校验的轮次 ID
     * @throws IOException 处理暂存的文本事件时，待交付的文本片段超过队列上限
     */
    void started(String id) throws IOException {
        turnId = id;
        while (!early.isEmpty()) {
            apply(early.removeFirst());
        }
    }

    /**
     * 启动响应已确认轮次 ID 后才允许发送中断。信号提前到达时也只执行一次。
     * 发送过程放到独立虚拟线程上，避免调用方和 stdout 读取线程等待管道写入。
     *
     * @param signal 本轮的停止信号，首次调用 Runner.interrupt() 时完成
     * @param send 按本轮 ID 发送中断，返回独立的 RPC 回执
     */
    void enableInterrupt(CompletableFuture<Void> signal, Function<String, CompletableFuture<JsonNode>> send) {
        // 本轮已结束时拒绝迟到的停止请求，即使业务线程仍在执行最后一个文本回调。
        result.whenComplete((reply, error) -> signal.cancel(false));
        signal.thenRunAsync(() -> {
            if (result.isDone()) {
                return;
            }
            interruptSent = true;
            var response = send.apply(turnId);
            // 完成通知可能先到。取消对中断回执的等待，分发器随即删除对应的 pending 记录。
            result.whenComplete((reply, error) -> response.cancel(false));
        }, Thread::startVirtualThread);
    }

    /**
     * 读取线程收到通知后，先检查会话 ID 和事件类型。已知本轮 ID 时立即处理，
     * 尚未收到启动响应时先暂存，避免丢失比响应更早到达的文本或完成通知。
     *
     * @param frame 由 {@link CodexAppServer} 转交的完整通知，包含 {@code method} 和 {@code params}
     * @throws IOException 提前到达的事件过多，或业务线程尚未处理的文本片段超过上限
     */
    void accept(JsonNode frame) throws IOException {
        JsonNode params = frame.path("params");
        String method = frame.path("method").asText();
        if (result.isDone() || !threadId.equals(params.path("threadId").textValue()) || !relevant(method, params)) {
            return;
        }
        // 完成通知把轮次 ID 放在 params.turn.id，其余需要处理的通知使用 params.turnId。
        String id = "turn/completed".equals(method)
                ? params.at("/turn/id").textValue() : params.path("turnId").textValue();
        if (id == null || id.isBlank()) {
            return;
        }
        var event = new Event(id, method, params);
        if (turnId == null) {
            // 此时只知道通知属于同一会话，也可能是上一轮迟到的消息，等 started() 拿到本轮 ID 再核对。
            if (early.size() >= MAX_EARLY_EVENTS) {
                throw new IOException("Too many Codex turn events before turn/start response");
            }
            early.addLast(event);
        } else {
            apply(event);
        }
    }

    /**
     * 判断本轮是否需要处理这种通知。未订阅流式输出时跳过文本片段，服务端还会重试时继续等待。
     *
     * @param method 通知的方法名
     * @param params 通知的参数对象，用于检查文本类型、消息来源和错误重试标记
     * @return 需要接收的文本片段、完整助手答复、轮次完成通知或不再重试的错误返回 {@code true}
     */
    private boolean relevant(String method, JsonNode params) {
        return switch (method) {
            case "item/agentMessage/delta" -> deltas != null && params.path("delta").isTextual();
            case "item/completed" -> isReply(params.path("item"));
            case "turn/completed" -> true;
            case "error" -> !params.path("willRetry").asBoolean();
            default -> false;
        };
    }

    /**
     * 核对轮次 ID 并处理事件。上一轮迟到的消息和本轮结束后到达的消息都直接忽略。
     *
     * @param event 已通过会话和事件类型检查的通知，可能来自暂存队列，也可能刚刚到达
     * @throws IOException 文本片段积压到上限，无法继续接收新的片段
     */
    private void apply(Event event) throws IOException {
        if (result.isDone() || !turnId.equals(event.turnId())) {
            return;
        }
        JsonNode params = event.params();
        switch (event.method()) {
            case "item/agentMessage/delta" -> publishDelta(params.path("delta").textValue());
            // item/completed 只表示一条消息完成，先保存正文，等 turn/completed 再确认整轮是否成功。
            case "item/completed" -> text = params.at("/item/text").asText();
            case "turn/completed" -> complete(params.path("turn"));
            case "error" -> fail(new IOException("Codex turn failed: " + params.at("/error/message").asText("no details")));
        }
    }

    /**
     * 读取线程将新增文本放入队列，由业务线程执行回调。只跳过空串，单独到达的空格和换行也要保留。
     *
     * @param delta 本次通知携带的新增文本
     * @throws IOException 待交付的片段已达上限，继续入队会占用结束信号的位置
     */
    private void publishDelta(String delta) throws IOException {
        if (delta.isEmpty()) {
            return;
        }
        // 最后一个位置留给 END。积压时立即报错，避免读取线程阻塞在这里，无法继续读取其他消息。
        if (deltas.remainingCapacity() <= 1) {
            throw new IOException("Codex text callback is falling behind");
        }
        deltas.add(delta);
    }

    /**
     * 核对 {@code turn/completed} 的终态。成功时优先采用此前收到的完整助手消息，
     * 缺失时再从 {@code turn.items} 提取答复。两处都没有有效答复则本轮失败。
     *
     * @param turn 完成通知中的 {@code params.turn} 对象，包含最终状态以及可能的消息列表或错误信息
     */
    private void complete(JsonNode turn) {
        String status = turn.path("status").asText();
        // 只有当前轮次的完成通知明确给出 interrupted，才能确认用户的停止请求已生效。
        if ("interrupted".equals(status) && interruptSent) {
            fail(new TurnInterruptedException(threadId));
            return;
        }
        if (!"completed".equals(status)) {
            fail(new IOException("Codex turn " + status + ": " + turn.at("/error/message").asText("no details")));
            return;
        }
        String answer = text.isBlank() ? finalAnswer(turn.path("items")) : text;
        if (answer.isBlank()) {
            fail(new IOException("Codex completed the turn without an assistant reply"));
        } else {
            // 返回会话 ID，调用方可以用它继续追问。完成 Future 也会触发构造时注册的结束回调。
            result.complete(new RunnerReply(threadId, answer));
        }
    }

    /**
     * 没有从独立的消息通知中取得有效正文时，按顺序查找完成通知中的助手答复。
     *
     * @param items 完成通知中的 {@code turn.items} 消息列表
     * @return 最后一条符合条件的助手消息正文，找不到符合条件的消息时返回空串
     */
    private static String finalAnswer(JsonNode items) {
        String answer = "";
        for (JsonNode item : items) {
            if (isReply(item)) {
                answer = item.path("text").asText();
            }
        }
        return answer;
    }

    /**
     * 判断消息能否作为最终答复，排除工具输出和助手在执行任务时发出的过程说明。
     *
     * @param item 来自 {@code item/completed} 或 {@code turn.items} 的单条消息
     * @return 消息类型为 {@code agentMessage} 且阶段未标记为 {@code commentary} 时返回 {@code true}
     */
    private static boolean isReply(JsonNode item) {
        return "agentMessage".equals(item.path("type").asText())
                && !"commentary".equals(item.path("phase").asText());
    }

    /**
     * 让等待本轮答复的业务线程收到异常。Future 只能完成一次，迟到的断线通知不会覆盖已确认的结果。
     *
     * @param cause 轮次执行失败、缺少有效答复或连接关闭等原因
     */
    void fail(IOException cause) {
        result.completeExceptionally(cause);
    }

    /**
     * 业务线程按到达顺序执行增量回调，处理完结束信号前的所有文本后再返回最终答复。
     * 未订阅增量时直接等待轮次结果。
     *
     * @return 包含会话 ID 和完整助手答复的本轮结果
     * @throws TurnInterruptedException 服务端确认主动停止了当前轮次
     * @throws IOException 轮次失败、等待被中断或回调抛出运行时异常
     */
    RunnerReply awaitReply() throws IOException {
        if (deltas != null) {
            deliverDeltas();
        }
        // END 只说明没有更多文本片段。本轮是成功还是失败，要从 result 中获取。
        return CodexRpcDispatcher.await(result);
    }

    /**
     * 业务线程逐段取出文本并调用用户提供的回调，取到 {@link #END} 时退出循环。
     *
     * @throws InterruptedIOException 等待队列中的下一段文本时线程被中断
     * @throws IOException 用户回调抛出运行时异常，原异常会作为失败原因保留
     */
    private void deliverDeltas() throws IOException {
        try {
            String delta;
            // take() 在队列为空时阻塞。取到元素后先赋给 delta，再判断它是否为结束信号。
            while (!END.equals(delta = deltas.take())) {
                onDelta.accept(delta);
            }
        } catch (InterruptedException e) {
            // take() 抛出 InterruptedException 时会清除中断标记，重新设置后上层仍可检测到中断。
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrupted waiting for Codex text");
        } catch (RuntimeException e) {
            throw new IOException("Codex text callback failed", e);
        }
    }
}
