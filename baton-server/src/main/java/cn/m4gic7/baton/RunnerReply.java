package cn.m4gic7.baton;

import lombok.Data;

/** 一轮 coding agent 执行完成后的统一结果。 */
@Data
public class RunnerReply {
    /** 可继续传入下一轮的原生会话 ID。 */
    private final String sessionId;
    /** 本轮助手最终答复文本，不包含中间 commentary。 */
    private final String text;

    public RunnerReply(String sessionId, String text) {
        this.sessionId = sessionId;
        this.text = text;
    }
}
