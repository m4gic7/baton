package cn.m4gic7.baton;

import cn.m4gic7.baton.runner.Runner;
import cn.m4gic7.baton.runner.codex.CodexRunner;
import cn.m4gic7.baton.runner.model.RunRequest;
import cn.m4gic7.baton.runner.model.RunnerModelCatalog;
import cn.m4gic7.baton.runner.model.RunnerReply;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 真实 Codex CLI 集成测试，仅手动运行，不会随 mvn test 自动触发。
 * 对话测试需要已登录 Codex，并会发送真实请求；普通离线单测请使用 CodexRunnerTest。
 */
class CodexRunnerIT {
    /** 使用与 Spring 入口相同的本机 Codex 配置。 */
    private CodexRunner runner() {
        return CodexRunner.fromEnvironment(new ObjectMapper());
    }

    /** 在临时仓库验证真实推理、进程内续聊和重启后恢复会话。 */
    @Test
    void readsTemporaryRepository(@TempDir Path repository) throws Exception {
        Process git = new ProcessBuilder("git", "init", "--quiet")
                .directory(repository.toFile()).inheritIO().start();
        assertEquals(0, git.waitFor(), "初始化临时 Git 仓库失败");
        String filename = "baton-" + UUID.randomUUID() + ".txt";
        Path file = Files.createFile(repository.resolve(filename));
        String sessionId;
        try (CodexRunner runner = runner()) {
            RunnerReply reply = runner.run(new RunRequest(repository,
                    "请只读查看当前目录，用 ls 找到唯一可见的 .txt 文件，只返回它的完整文件名。", null));
            sessionId = reply.getSessionId();
            assertFalse(sessionId.isBlank());
            assertTrue(reply.getText().contains(filename), reply::getText);
            Files.delete(file); // 后续只能从会话历史中拿到文件名。
            assertRemembersFilename(runner, repository, sessionId, filename);
        }
        try (CodexRunner runner = runner()) {
            assertRemembersFilename(runner, repository, sessionId, filename);
        }
    }

    /** 文件删除后只能依靠原会话历史找回文件名。 */
    private static void assertRemembersFilename(Runner runner, Path cwd, String sessionId, String filename)
            throws Exception {
        RunnerReply reply = runner.run(new RunRequest(cwd, "不要使用工具。重复你第一轮答复中的文件名。", sessionId));
        assertEquals(sessionId, reply.getSessionId());
        assertTrue(reply.getText().contains(filename), reply::getText);
    }

    /** 仅验证真实 CLI 的握手和模型目录，不发起模型推理。 */
    @Test
    void readsCodexModelCatalog() throws Exception {
        try (CodexRunner runner = runner()) {
            RunnerModelCatalog catalog = runner.getModelCatalog();
            assertNull(catalog.getError());
            assertFalse(catalog.getModels().isEmpty());
        }
    }
}
