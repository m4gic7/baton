package cn.m4gic7.baton;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 真实 Codex CLI 集成测试，仅手动运行，不会随 mvn test 自动触发。
 * 对话测试需要已登录 Codex，并会发送真实请求；普通离线单测请使用 CodexRunnerTest。
 */
class CodexRunnerIT {
    private CodexRunner runner() {
        return new CodexRunner(System.getenv().getOrDefault("BATON_CODEX_BIN", "codex"),
                Duration.ofMinutes(2), new ObjectMapper());
    }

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

    private static void assertRemembersFilename(Runner runner, Path cwd, String sessionId, String filename)
            throws Exception {
        RunnerReply reply = runner.run(new RunRequest(cwd, "不要使用工具。重复你第一轮答复中的文件名。", sessionId));
        assertEquals(sessionId, reply.getSessionId());
        assertTrue(reply.getText().contains(filename), reply::getText);
    }

    @Test
    void readsCodexModelCatalog() throws Exception {
        try (CodexRunner runner = runner()) {
            RunnerModelCatalog catalog = runner.getModelCatalog();
            assertNull(catalog.getError());
            assertFalse(catalog.getModels().isEmpty());
        }
    }
}
