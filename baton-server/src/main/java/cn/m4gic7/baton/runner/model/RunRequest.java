package cn.m4gic7.baton.runner.model;

import lombok.Data;

import java.nio.file.Path;

/** 一轮 coding agent 执行所需的不可变输入参数。 */
@Data
public class RunRequest {
    /** Agent 工作目录，Runner 要求该路径在执行前已存在。 */
    private final Path cwd;
    /** 本轮发送给 Agent 的用户提示词，不能是空白字符串。 */
    private final String prompt;
    /** 原生会话 ID；为空时创建新会话，非空时尝试恢复对应会话。 */
    private final String sessionId;
    /** 可选模型 ID；为空时沿用 CLI/App Server 的默认模型。 */
    private final String model;
    /** 可选推理等级，例如 low、medium 或 high；具体取值由模型目录决定。 */
    private final String effort;

    /** 在指定目录启动或继续会话，沿用 Codex 的模型及推理等级配置。 */
    public RunRequest(Path cwd, String prompt, String sessionId) {
        this(cwd, prompt, sessionId, null, null);
    }

    /** 提交一轮任务，可单独指定模型和推理等级。 */
    public RunRequest(Path cwd, String prompt, String sessionId, String model, String effort) {
        this.cwd = cwd;
        this.prompt = prompt;
        this.sessionId = sessionId;
        this.model = model;
        this.effort = effort;
    }
}
