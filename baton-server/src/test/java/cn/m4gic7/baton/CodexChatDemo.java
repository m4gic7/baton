package cn.m4gic7.baton;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Path;
import java.time.Duration;

/**
 * 可在 IDEA 中直接运行的命令行对话示例：复用一个 App Server 进程，展示新建、继续和恢复会话。
 * 示例仅面向本地交互，不启动 Spring，也不代表 Runner 已提供异步或流式 API。
 */
public class CodexChatDemo {
    public static void main(String[] args) throws Exception {
        Path repository = Path.of(args.length == 0 ? "." : args[0]).toRealPath();
        String command = System.getenv().getOrDefault("BATON_CODEX_BIN", "codex");
        try (CodexRunner runner = new CodexRunner(command, Duration.ofMinutes(2), new ObjectMapper())) {
            chat(runner, repository);
        }
    }

    private static void chat(Runner runner, Path repository) throws IOException, InterruptedException {
        BufferedReader input = new BufferedReader(new InputStreamReader(System.in));
        String sessionId = null;
        System.out.println("只读目录：" + repository + "。回车发送，/new 新对话，/resume <id> 恢复，/exit 退出。");
        while (true) {
            System.out.print("你：");
            System.out.flush();
            String message = input.readLine();
            if (message == null || "/exit".equals(message.trim())) {
                return;
            }
            if (message.isBlank()) {
                continue;
            }
            if ("/new".equals(message.trim())) {
                sessionId = null;
                System.out.println("下一条消息将开启新会话。");
                continue;
            }
            if (message.startsWith("/resume ") && !message.substring(8).isBlank()) {
                sessionId = message.substring(8).trim();
                System.out.println("下一条消息将恢复会话：" + sessionId);
                continue;
            }
            try {
                RunnerReply reply = runner.run(new RunRequest(repository, message, sessionId));
                sessionId = reply.getSessionId();
                System.out.println("Codex：" + reply.getText());
                System.out.println("会话 ID：" + sessionId);
            } catch (IOException error) {
                System.err.println("调用失败：" + error.getMessage());
            }
        }
    }
}
