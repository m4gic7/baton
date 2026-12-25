package cn.m4gic7.baton;

import cn.m4gic7.baton.runner.Runner;
import cn.m4gic7.baton.runner.codex.CodexRunner;
import cn.m4gic7.baton.runner.model.RunRequest;
import cn.m4gic7.baton.runner.model.RunnerReply;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Path;

/**
 * 可在 IDEA 中直接运行的命令行对话示例：复用一个 App Server 进程，展示新建、继续和恢复会话。
 * 直接打印本轮文本增量，服务端没有推送完整文本时补充最终答复。
 */
public class CodexChatDemo {
    /** 在指定目录启动只读对话。未传目录时使用当前目录，退出时关闭 Runner 和子进程。 */
    public static void main(String[] args) throws Exception {
        Path repository = Path.of(args.length == 0 ? "." : args[0]).toRealPath();
        try (Runner runner = CodexRunner.fromEnvironment(new ObjectMapper())) {
            chat(runner, repository);
        }
    }

    /** 读取用户输入并处理新建、恢复和退出指令。收到文本片段就立即打印，只有流式输出缺少最终答复时才补打。 */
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
                sessionId = send(runner, new RunRequest(repository, message, sessionId));
                System.out.println("会话 ID：" + sessionId);
            } catch (IOException error) {
                System.out.println();
                System.err.println("调用失败：" + error.getMessage());
            }
        }
    }

    /** 实时输出文本片段，只有本轮成功后才更新当前会话 ID。 */
    private static String send(Runner runner, RunRequest request) throws IOException, InterruptedException {
        var streamed = new StringBuilder();
        System.out.print("Codex：");
        RunnerReply reply = runner.run(request, delta -> {
            streamed.append(delta);
            System.out.print(delta);
            System.out.flush();
        });
        printFinalAnswer(streamed.toString(), reply.getText());
        return reply.getSessionId();
    }

    /** 若服务端没有推送完整答复，则补打最终文本，避免同一答复出现两次。 */
    private static void printFinalAnswer(String streamed, String answer) {
        if (streamed.isEmpty()) {
            System.out.print(answer);
        } else if (!streamed.endsWith(answer)) {
            System.out.println();
            System.out.print("最终答复：" + answer);
        }
        System.out.println();
    }
}
