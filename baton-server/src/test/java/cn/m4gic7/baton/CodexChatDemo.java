package cn.m4gic7.baton;

import cn.m4gic7.baton.runner.Runner;
import cn.m4gic7.baton.runner.TurnInterruptedException;
import cn.m4gic7.baton.runner.codex.CodexRunner;
import cn.m4gic7.baton.runner.model.RunRequest;
import cn.m4gic7.baton.runner.model.RunnerReply;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Path;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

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

    /**
     * 按输入顺序处理普通消息。停止指令由输入线程直接交给执行器，避免排在正在生成的答复后面。
     *
     * @param runner 本次控制台会话复用的执行器
     * @param repository 只读工作目录
     * @throws InterruptedException 等待输入或执行对话时主线程被中断
     */
    private static void chat(Runner runner, Path repository) throws InterruptedException {
        var messages = new LinkedBlockingQueue<String>();
        String sessionId = null;
        System.out.println("只读目录：" + repository + "。回车发送，/stop 停止本轮，/new 新对话，/resume <id> 恢复，/exit 退出。");
        Thread.ofPlatform().daemon().name("baton-console-input").start(() -> readInput(runner, messages));
        while (true) {
            System.out.print("你：");
            System.out.flush();
            String message = messages.take();
            if ("/exit".equals(message.trim())) {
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
            } catch (TurnInterruptedException stopped) {
                // 即使第一轮就被停止，仍然能用服务端返回的会话 ID 继续提问。
                sessionId = stopped.getSessionId();
                System.out.println();
                System.out.println("本轮已停止，可以继续提问。会话 ID：" + sessionId);
            } catch (IOException error) {
                System.out.println();
                System.err.println("调用失败：" + error.getMessage());
            }
        }
    }

    /**
     * 持续读取标准输入，立即处理 /stop。输入结束或读取失败时唤醒等待下一条消息的主线程。
     *
     * @param runner 当前执行器，收到停止指令时只登记请求，最终状态由主线程展示
     * @param messages 普通消息和会话命令的队列
     */
    private static void readInput(Runner runner, BlockingQueue<String> messages) {
        var input = new BufferedReader(new InputStreamReader(System.in));
        try {
            String line;
            while ((line = input.readLine()) != null) {
                if ("/exit".equals(line.trim())) {
                    break;
                }
                if ("/stop".equals(line.trim())) {
                    System.out.println(runner.interrupt() ? "已请求停止，等待本轮结束。" : "没有可停止的轮次，或已请求停止。");
                } else {
                    messages.add(line);
                }
            }
        } catch (IOException error) {
            System.err.println("读取输入失败：" + error.getMessage());
        } finally {
            messages.add("/exit");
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
