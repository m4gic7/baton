# Baton

Baton 是一个面向本地开发的多 CLI Agent 协作引擎。目标是让不同厂商的 Agent 能在同一个项目里分工、发消息、交接任务，并在收到结果时继续工作。编排思路参考 Orca；Baton 先做运行时，不重做桌面 IDE。

**当前进度为 Phase 1，已接入 Codex App Server。** Java 和控制台 Demo 支持多轮对话、实时输出、主动停止当前轮次和原会话续聊。还没有多成员聊天室、任务编排或聊天 HTTP 接口。

## 快速开始

后端使用 Java 21、Maven 3.9 和 Spring Boot。运行真实对话还需要本机安装并登录支持 `app-server` 的 Codex CLI。本机已用 `codex-cli 0.180.0` 验证握手、模型目录和流式消息。默认从 `PATH` 查找 `codex`；如果 IDE 找不到它，可以将 `BATON_CODEX_BIN` 设为可执行文件的绝对路径，不要带额外参数。

```bash
cd baton-server
mvn test                         # 离线协议测试；不需要 Codex 或模型账号
mvn spring-boot:run              # 启动本机服务；启动本身不会拉起 Codex
```

另开终端检查 `curl http://127.0.0.1:8080/api/health`，期望返回 `{"status":"UP"}`。这只表明 HTTP 服务正常，不代表 Codex 已经登录或可推理。

### 试一次多轮会话

在 IntelliJ IDEA 中按 Maven 项目加载 `baton-server/pom.xml`，用 JDK 21 运行 [CodexChatDemo.main](baton-server/src/test/java/cn/m4gic7/baton/CodexChatDemo.java)。第一个程序参数可指定工作目录，默认是当前目录。Demo 独立于 Spring 运行，真实对话会使用本机 Codex 的账号及额度。

1. 输入「记住代号 蓝桥-37，只回复收到」，记录输出中的会话 ID。
2. 输入「刚才的代号是什么？」。检查回复与 ID，第二轮应沿用原会话。
3. 发送一个需要较长时间回答的问题，在生成期间输入 `/stop` 并回车。看到“本轮已停止”后继续提问，检查前后会话 ID 是否一致。若回答先完成，仍会显示完整答复。
4. 输入 `/new`，下一条普通消息会建立新会话，不重启 App Server。
5. 输入 `/resume <原会话ID>`，再发一条消息以恢复之前的会话。输入 `/exit` 关闭 Demo 和子进程。

### 代码入口

[Main](baton-server/src/main/java/cn/m4gic7/baton/Main.java) 和 [CodexChatDemo](baton-server/src/test/java/cn/m4gic7/baton/CodexChatDemo.java) 分别启动 Spring 服务和命令行对话。两者使用相同的 Codex 配置。

代码按职责分包。业务调用方使用 [runner/Runner](baton-server/src/main/java/cn/m4gic7/baton/runner/Runner.java) 和 [runner/model](baton-server/src/main/java/cn/m4gic7/baton/runner/model/) 中的请求、答复和模型对象。与 Codex 协议有关的代码集中在 `runner/codex`。

| 要了解的行为 | 从这里开始 |
| --- | --- |
| 谁负责校验、串行调度、总超时和连接复用 | [CodexRunner.run / execute](baton-server/src/main/java/cn/m4gic7/baton/runner/codex/CodexRunner.java) |
| 如何在生成过程中停止当前轮次 | [CodexRunner.interrupt](baton-server/src/main/java/cn/m4gic7/baton/runner/codex/CodexRunner.java) → [CodexTurn.enableInterrupt](baton-server/src/main/java/cn/m4gic7/baton/runner/codex/CodexTurn.java) → [CodexAppServer.interrupt](baton-server/src/main/java/cn/m4gic7/baton/runner/codex/CodexAppServer.java) |
| 如何握手、续聊、发起轮次和查询模型目录 | [CodexAppServer.attach / runTurn](baton-server/src/main/java/cn/m4gic7/baton/runner/codex/CodexAppServer.java) |
| 怎样过滤旧通知、交付增量并确认最终答复 | [CodexTurn.accept / awaitReply](baton-server/src/main/java/cn/m4gic7/baton/runner/codex/CodexTurn.java) |
| 如何匹配响应、分发通知和拒绝未支持的反向请求 | [CodexRpcDispatcher.requestAsync / onLine](baton-server/src/main/java/cn/m4gic7/baton/runner/codex/CodexRpcDispatcher.java) |
| 子进程何时启动、如何读写和退出 | [CodexStdio.launch / readLoop / close](baton-server/src/main/java/cn/m4gic7/baton/runner/codex/CodexStdio.java) |

同一会话连续提问两次，通常复用同一个进程、连接和会话 ID。每次提问都会新建一个 `CodexTurn`。读取线程先绑定启动回执中的轮次 ID，再读取下一条通知。业务线程负责执行文本回调。

### Java 调用示例

直接创建 Runner 时用 `try-with-resources` 管理生命周期。从 Spring 注入时由容器统一关闭，避免单次调用关闭共享 Bean。

```java
import cn.m4gic7.baton.runner.Runner;
import cn.m4gic7.baton.runner.codex.CodexRunner;
import cn.m4gic7.baton.runner.model.RunRequest;
import cn.m4gic7.baton.runner.model.RunnerReply;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;

class Example {
    public static void main(String[] args) throws Exception {
        try (Runner runner = CodexRunner.fromEnvironment(new ObjectMapper())) {
            Path cwd = Path.of(".");
            RunnerReply first = runner.run(new RunRequest(cwd, "概括当前项目", null));
            RunRequest next = new RunRequest(cwd, "列出刚才提到的入口文件", first.getSessionId());
            RunnerReply reply = runner.run(next, System.out::print);
            String finalAnswer = reply.getText();
        }
    }
}
```

只需要最终答复时调用 `run(request)`。传入 `Consumer<String>` 时，`run(request, onDelta)` 会按顺序交付本轮的 `item/agentMessage/delta`。增量可能包含过程说明，部分服务端只发送完整答复。保存结果请使用 `RunnerReply.getText()`。两种调用都等到本轮结束才返回。

回调在本轮的业务线程上执行，耗时计入整轮超时。请及时返回，避免在回调里同步等待同一个 Runner 的其他操作。控制台 Demo 已使用该接口，HTTP 和 SSE 留到控制台接入阶段。

### 停止本轮并继续原会话

在其他线程或增量回调中调用同一个 `runner.interrupt()`。它绕过普通任务的串行锁，首次登记停止请求时返回 `true`。当前没有对话、轮次已结束或已请求停止时返回 `false`。停止只针对当前轮次，排队中的下一轮不受影响。

调用 `run` 的线程负责取得最终结果。服务端确认主动中断时会抛出 [TurnInterruptedException](baton-server/src/main/java/cn/m4gic7/baton/runner/TurnInterruptedException.java)，其中包含可继续使用的会话 ID。它继承自 `IOException`，请在通用异常处理之前捕获。

```java
try {
    RunnerReply reply = runner.run(request, System.out::print);
    sessionId = reply.getSessionId();
} catch (TurnInterruptedException stopped) {
    sessionId = stopped.getSessionId();
}
```

- 启动响应尚未到达时，执行器先记下停止请求。拿到轮次 ID 后，使用当前连接发送一次 `turn/interrupt`，同时指定 `threadId` 和 `turnId`。
- 中断回执只确认请求已受理。只有对应的 `turn/completed` 才能确认轮次终态。若自然完成则保留答复，若明确中断则保留连接和会话。回执迟到不会拖住下一轮。
- 中断请求被拒绝时继续等待实际结果。断线或超时会按失败处理，不自动重发。已进入用户回调的代码仍需自行返回。

### 已确定的协议与边界

- **唯一执行路径是 `codex app-server --listen stdio://`。** 不保留一次性执行适配器，不在故障时回退到 `codex exec`。模型目录也走同一连接的 `model/list`，支持分页、过滤隐藏模型、读取推理等级。
- 每个 Runner 按需启动一个进程，握手为 `initialize` → `initialized`。每条连接由一个常驻虚拟线程读取 stdout，业务请求和反向回复按完整 JSON 帧串行写入 stdin。
- 同一连接允许多个 RPC 同时等待回执，响应按请求 ID 完成对应的 `CompletableFuture`。已超时或取消的请求即使迟到也不会交给新请求。未分配过的响应 ID 会触发协议错误。单个 Runner 的普通对话和目录查询仍串行执行。
- `sessionId` 是 Codex 返回的原生 `threadId`。不传 ID 意味着新建 `thread/start`；传入当前 ID 直接开始下一轮；切换会话先 `thread/unsubscribe`，恢复历史用 `thread/resume`。会话历史由 Codex 管理，Baton 目前不另建数据库。
- `turn/start` 的响应只表示已受理。按 `threadId` 和 `turnId` 匹配通知，从 `item/completed` 读取助手答复，排除 `commentary`。核对 `turn/completed` 的状态，必要时从 `turn.items` 提取最终答复。
- 为防止消息无限积压，每轮最多暂存 256 条早于启动回执到达的相关事件。仅在订阅增量时，另可暂存 1024 条待回调的文本。超过上限会报告错误并关闭连接。回调抛出异常也会结束本次调用。
- 工作区以只读模式运行，审批策略为 `never`，不自动批准服务端交互请求。Spring 和 Demo 的单次调用超时为 2 分钟。服务端确认主动中断后可复用原连接。失败、超时或 Java 调用线程被中断时丢弃异常连接，下一次显式请求按需重建。**不自动重发**可能已经执行过的任务。

### 验证命令

以下在 `baton-server/` 执行。默认离线测试覆盖 [会话与生命周期](baton-server/src/test/java/cn/m4gic7/baton/runner/codex/CodexRunnerTest.java)、[RPC 与管道](baton-server/src/test/java/cn/m4gic7/baton/runner/codex/CodexRpcDispatcherTest.java) 和 [单轮事件](baton-server/src/test/java/cn/m4gic7/baton/runner/codex/CodexTurnTest.java)。手动集成测试与默认测试分开，避免意外消耗模型额度。

```bash
mvn test                                            # 模拟子进程，无模型推理
mvn -Dtest=CodexInterruptTest test                  # 单独验证中断、回执乱序和续聊
mvn -Dtest=CodexRunnerIT#readsCodexModelCatalog test   # 本机 Codex，验证握手和模型目录
mvn -Dtest=CodexRunnerIT#readsTemporaryRepository test # 真实推理三轮，需要 Git 和登录账号
```

最后一项在临时 Git 仓库里生成随机文件名。首轮读取后删除文件，再分别验证同进程续聊、关闭进程后恢复会话。改协议时用 `codex app-server generate-ts --out <临时目录>` 核对本机协议字段，生成物不提交。

## 目标架构（规划）

```text
Baton Dashboard（人）             baton-cli（Agent）
             │ HTTP / SSE            │ 本机控制接口
             └─────────────┬─────────┘
                       Baton Server
              ┌────────────┴────────────┐
              │ 编排：Run / Task / DAG  │
              │      Dispatch / Gate    │
              ├─────────────────────────┤
              │ 运行时：注册、会话、排队 │──── SQLite：消息、任务、执行记录
              │         邮箱、唤醒、恢复 │
              ├─────────────────────────┤
              │ Runner / AgentSession   │
              └──────┬──────┬──────┬────┘
                  Codex   Claude   ACP 等
```

Baton 管运行机制，不把架构师、开发、审查等岗位写死在引擎里。业务系统可通过配置、提示词和 Skill 定义岗位及流程。负责拆解需求和决策的是 Coordinator Agent；Baton Server 负责可靠地执行这些决策，模型空闲时不需要反复推理或轮询。

### 先划清六个对象

| 对象 | 解决的问题 | 建议的关键字段 |
| --- | --- | --- |
| Run | 这次团队协作的目标是什么？ | `runId`, `objective`, `coordinatorId`, `status` |
| Agent | 谁负责？能做什么？ | `agentId`, `name`, `role`, `runnerType`, `model`, `parentAgentId` |
| Session | 通过哪个进程和原生会话工作？ | `sessionId`, `agentId`, `nativeSessionId`, `workspace`, `status` |
| Task | 要交付什么？依赖哪些任务？ | `taskId`, `runId`, `spec`, `dependencies`, `status` |
| Dispatch | 这是任务的第几次执行，指派给谁？ | `dispatchId`, `taskId`, `agentId`, `attempt`, `status` |
| Message | 谁给谁发了什么，处理到哪一步？ | `messageId`, `runId`, `from`, `to`, `type`, `body`, `status` |

Agent 是协作者身份，CLI 是执行工具，Session 承载上下文，PID 只是临时进程标识。更换 CLI 不应丢失岗位与任务归属，也不应假设不同厂商能直接共享原生历史。未来引入内部 Session ID 后，将现有原生会话 ID 映射到 `nativeSessionId`。

### 运行与通信约定

1. `Runner` 处理协议差异，后续通过 `AgentSession` 暴露 `prompt`、`steer`、`interrupt`、事件订阅和关闭。通过能力声明判断是否能续接、追加指令或中断，不支持时明确排队或拒绝。
2. 同一成员一次只有一轮普通任务在运行，不同成员可并行。新消息先落库，空闲则唤醒，忙碌默认排队；仅在明确要求且协议支持时插入当前轮次。发送成功不等于已读或已完成。
3. Coordinator 创建任务和分派。Worker 可以直接发消息、提问、报告阻塞和完成结果。运行时校验发送者及当前 `dispatchId`，过期或重复汇报不能结算新的执行。
4. `turn/completed` 只代表模型一轮结束，不等于业务任务成功。只有正确的任务结算才推进依赖。DAG 依赖全部成功后，后继任务从 `pending` 转为 `ready`，由调度策略或 Coordinator 决定何时派发。
5. 读写权限、工作目录和并发上限由服务端约束。**开放多 Agent 写代码之前**必须先落实工作区隔离、权限审批和取消策略，不能只依赖提示词。

## 开发路线与验收

### Phase 1 · Codex 常驻会话（当前）

- [x] 修复旧 Runner 的编译和续聊问题，移除一次性执行路径。
- [x] 接入 Codex App Server：握手、原生线程创建与恢复、多轮复用、只读执行、模型目录。
- [x] 超时、异常断连、关闭清理及离线协议回归测试。
- [x] 每条连接独立读取 stdout，按完整帧串行写入 stdin。验证空闲反向请求、并发写入、断连前消息交付和读取线程回收。
- [x] 按请求 ID 匹配乱序响应，清理超时、取消和断线后的等待项。
- [x] 按会话和轮次分发通知，支持 Java 文本增量回调和控制台实时输出。
- [ ] 提取 `AgentSession` 与能力声明，支持异步发起轮次和通用事件订阅。
- [x] 通过 `turn/interrupt` 主动停止本轮，确认结果后继续原会话。控制台支持 `/stop`。
- [ ] 增加 `turn/steer` 和安全的空闲回收机制。

**验收**：同一常驻进程连续对话 10 轮；重启可恢复会话；长任务能看到增量、追加指令或中断，不把上一轮结果交给下一轮。

### Phase 2 · 多 Agent 运行时

- [ ] `AgentRegistry`、`SessionManager`、状态机、并发上限与单成员队列。
- [ ] SQLite 保存 Agent 和会话映射，提供 HTTP 控制与 SSE 事件，Dashboard 展示成员状态。

**验收**：先用三个 Codex 实例模拟不同岗位，能并发执行、独立续聊；关闭一个不会影响其他成员。

### Phase 3 · 多 CLI 适配

- [ ] 接入 Claude；建立通用 ACP 客户端，按安装版本验证 Grok、Kimi、Hermes、DeepSeek 等适配器。
- [ ] 统一文本、工具调用、错误与终止事件；未支持的能力显式标注。

**验收**：同一调度逻辑可驱动至少两种不同 CLI，业务层不依赖厂商协议细节。

### Phase 4 · Agent 自主通信

- [ ] `baton-cli`、成员发现、Mailbox、点对点消息、组播、Ask / Reply、消息去重与回执。
- [ ] 支持 Agent 在执行过程中发消息，服务端按目标状态唤醒或排队，不依赖最终输出中的 `@成员`。

**验收**：A 给 B 发消息并结束当前轮次；B 处理后回复，Baton 自动唤醒 A，整个过程不需要人再按一次回车。可先用两个 Codex 实例验证，再换成跨厂商组合。

### Phase 5 · Coordinator 与任务编排

- [ ] Run、Task、Dispatch、协调者和 Worker 身份注入、依赖校验、决策门、重试与嵌套上限。
- [ ] 完成汇报与任务状态更新在同一事务内处理；防止循环依赖、越权和重复结算。

**验收**：A 完成后并行执行 B、C，二者成功才允许 D 就绪；失败后换人重试，旧 Worker 的迟到汇报不影响新执行。

### Phase 6 · 可靠性与工程化

- [ ] Git Worktree 隔离、审批、进程崩溃恢复、执行预算和自动协作轮次上限。
- [ ] 执行轨迹、耗时与用量、可视化 DAG；按实际需求增加跨机器执行。

**验收**：服务重启能区分已完成、未完成和状态未知的任务；不会因自动恢复而重复执行具有副作用的操作。

## 参考

- [Codex App Server 官方协议](https://developers.openai.com/codex/app-server/)
- [Orca 编排模型与 CLI](https://orca.dev/docs/cli/orchestration)
- [Agent Client Protocol](https://agentclientprotocol.com/)
