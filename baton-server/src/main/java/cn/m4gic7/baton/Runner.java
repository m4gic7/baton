package cn.m4gic7.baton;

import java.io.IOException;

/**
 * 不同 coding agent CLI 适配器共用的执行契约。
 * 调用方只依赖统一请求、回复和模型目录，不需要感知底层进程协议。
 */
public interface Runner extends AutoCloseable {
    /** 同步执行一轮任务，并在完成后返回会话 ID 与助手答复。 */
    RunnerReply run(RunRequest request) throws IOException, InterruptedException;

    /** 查询当前适配器可供用户选择的模型及推理等级。 */
    RunnerModelCatalog getModelCatalog() throws IOException, InterruptedException;

    @Override
    /** 释放适配器持有的进程、管道等资源；关闭后不再接受新任务。 */
    void close();
}
