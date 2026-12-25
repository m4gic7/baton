package cn.m4gic7.baton.runner;

import cn.m4gic7.baton.runner.model.RunRequest;
import cn.m4gic7.baton.runner.model.RunnerModelCatalog;
import cn.m4gic7.baton.runner.model.RunnerReply;

import java.io.IOException;
import java.util.function.Consumer;

/**
 * 不同 coding agent CLI 适配器共用的执行契约。
 * 调用方只依赖统一请求、回复和模型目录，不需要感知底层进程协议。
 */
public interface Runner extends AutoCloseable {
    /**
     * 只等待最终答复，仍可在其他线程调用 {@link #interrupt()} 请求停止。
     *
     * @param request 本轮输入和会话配置
     * @return 正常完成的助手答复和会话 ID
     * @throws TurnInterruptedException 服务端已确认主动中断本轮
     * @throws IOException 调用失败、超时或断线
     * @throws InterruptedException Java 调用线程被中断
     */
    default RunnerReply run(RunRequest request) throws IOException, InterruptedException {
        return run(request, null);
    }

    /**
     * 按顺序回调本轮助手文本增量，结束时返回完整答复。增量可以包含过程说明，回调可为 {@code null}。
     * 回调占用本轮执行时间，可以调用 {@link #interrupt()}，请勿同步等待同一个 Runner 的下一次对话。
     *
     * @param request 本轮输入及会话配置
     * @param onDelta 文本增量回调，传 {@code null} 时只等待最终答复
     * @return 正常完成的助手答复和会话 ID
     * @throws TurnInterruptedException 服务端确认本轮被主动中断，可用异常中的会话 ID 继续对话
     * @throws IOException 调用失败、超时或连接断开
     * @throws InterruptedException Java 调用线程被中断
     */
    RunnerReply run(RunRequest request, Consumer<String> onDelta) throws IOException, InterruptedException;

    /**
     * 请求停止当前一轮对话。可从其他线程或文本回调调用，不等待本轮结束，也不影响排队中的下一轮。
     * 最终状态由正在执行的 {@code run} 返回或抛出，停止请求与正常完成同时发生时仍可能得到完整答复。
     *
     * @return 首次登记停止请求时返回 {@code true}。空闲、已结束或重复请求时返回 {@code false}
     */
    boolean interrupt();

    /**
     * 查询当前适配器可供用户选择的模型及推理等级。
     *
     * @return 可用模型目录
     * @throws IOException 查询失败、超时或断线
     * @throws InterruptedException Java 调用线程被中断
     */
    RunnerModelCatalog getModelCatalog() throws IOException, InterruptedException;

    /** 释放适配器持有的进程、管道等资源，关闭后不再接受新任务。 */
    @Override
    void close();
}
