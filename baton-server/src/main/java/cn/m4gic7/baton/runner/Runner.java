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
    /** 只获取最终结果时复用相同的执行流程，并跳过增量订阅。 */
    default RunnerReply run(RunRequest request) throws IOException, InterruptedException {
        return run(request, null);
    }

    /**
     * 按顺序回调本轮助手文本增量，结束时返回完整答复。增量可以包含过程说明，回调可为 {@code null}。
     * 回调占用本轮执行时间，请勿在回调中同步等待同一个 Runner 的下一次调用。
     */
    RunnerReply run(RunRequest request, Consumer<String> onDelta) throws IOException, InterruptedException;

    /** 查询当前适配器可供用户选择的模型及推理等级。 */
    RunnerModelCatalog getModelCatalog() throws IOException, InterruptedException;

    /** 释放适配器持有的进程、管道等资源，关闭后不再接受新任务。 */
    @Override
    void close();
}
