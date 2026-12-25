package cn.m4gic7.baton.runner;

import java.io.IOException;

/** 服务端确认主动停止了本轮对话。调用方可使用原会话继续提问，无需中断 Java 线程。 */
public final class TurnInterruptedException extends IOException {
    /** 异常对象的序列化版本。 */
    private static final long serialVersionUID = 1L;

    /** 被停止的轮次所属的会话 ID，即使第一轮就停止也能用它继续对话。 */
    private final String sessionId;

    /**
     * 创建已经得到服务端确认的中断结果。
     *
     * @param sessionId 可继续传给下一轮请求的会话 ID
     */
    public TurnInterruptedException(String sessionId) {
        super("Turn interrupted");
        this.sessionId = sessionId;
    }

    /**
     * 获取本轮所属的会话。
     *
     * @return 下一轮请求可复用的会话 ID
     */
    public String getSessionId() {
        return sessionId;
    }
}
