# Baton 实现计划

**v0.1 要让两个只读 Codex 成员在用户发出一次请求后，自主完成一次问答。** 先用控制台和测试验证消息能让原会话继续，再接 Dashboard、任务编排和第二种 CLI。

本文以 [Baton main · f558d98](https://github.com/m4gic7/baton/tree/f558d988416ee51495f5af799250fc73392ffab9) 为基线。除已注明的现状和协议验证外，下列类、接口、测试与命令均为建议，复选框表示待开发工作。Java 路径相对于 `baton-server/src/{main,test}/java/cn/m4gic7/baton/`。

## 开发顺序

| 版本 | 大步骤 | 完成后能做什么 |
| --- | --- | --- |
| v0.1 | 1 拆分协议读写 → 2 独立运行成员 → 3 保存消息并唤醒 → 4 接通自主问答 | A 向 B 提问，B 回复，A 自动继续 |
| v0.2 | 5 接入控制台和命令行 | 查看协作过程，随时停止或恢复 |
| v0.3 | 6 编排任务与依赖 | 分派、并行、重试和验收任务 |
| v0.4 | 7 接入第二种 Agent | 让不同厂商的 Agent 互相协作 |
| v0.5 | 8 隔离工作区并开放写入 | 并行修改代码，审查后合并 |

前四个大步骤各对应一个 PR。按小步骤编号依次开发，完成一项勾选一项。每个大步骤通过验收后，再进入下一步。

## 第 1 步 · 拆分 Codex 协议读写

**v0.1 · PR 1**　让长任务执行期间也能接收增量输出和中断请求。

当前执行入口为 [CodexRunner.execute](baton-server/src/main/java/cn/m4gic7/baton/runner/codex/CodexRunner.java)，会话和轮次由 [CodexAppServer](baton-server/src/main/java/cn/m4gic7/baton/runner/codex/CodexAppServer.java) 管理。各层职责见 [README 代码入口](README.md#代码入口)。

- [x] **1.1 补充协议异常和迟到消息测试。** 在 `FakeAppServer.java` 和 `CodexRunnerTest.java` 中验证第二轮回执前到达的第一轮文本和完成通知不会串入新一轮，两轮复用同一进程和会话。另覆盖 JSON 损坏、响应 ID 不匹配、缺少 `result` 和缺少轮次 ID，确认失败后不自动重发，下一次显式调用可以恢复。
- [x] **1.2 建立独立的消息读取线程。** 新增 `CodexRpcDispatcher`。每条连接由一个虚拟线程持续读取 stdout，写入 stdin 时按完整帧串行。新增 4 个离线测试，覆盖空闲时拒绝反向请求、并发写入、断连前消息交付和队列满时中止并回收读取线程。
- [x] **1.3 匹配请求和响应。** `CodexRpcDispatcher` 在发送前按请求 ID 注册 `CompletableFuture`，按 ID 匹配乱序响应。发送失败、取消、超时或断线时清理等待项。已结束请求的迟到响应不会串到新请求。
- [x] **1.4 分发事件。** 移除连接级统一消息队列，直接分发 RPC 响应、通知和服务端请求。`CodexTurn` 按 `threadId + turnId` 匹配事件，最多缓存 256 条早于回执到达的相关事件。通过 `run(request, onDelta)` 按序回调文本增量，单独确认最终答复。控制台 Demo 已接入。
- [x] **1.4.1 整理执行器分层。** `runner` 定义调用接口，`runner.model` 保存通用数据对象，`runner.codex` 实现 Codex 适配器。轮次由 `CodexAppServer` 登记和释放，`CodexRpcDispatcher` 处理 RPC，`CodexStdio` 管理管道和进程。
- [x] **1.5 接通中断。** `Runner.interrupt()` 和控制台 `/stop` 可在生成期间登记停止请求。每轮使用独立信号，启动回执到达后按会话和轮次 ID 发送一次 `turn/interrupt`，无需等待整轮锁。匹配的 `turn/completed` 确认主动停止后，调用方可从 `TurnInterruptedException` 取得会话 ID，复用原进程续聊。增量回调在业务线程执行，未注册的反向请求仍由分发器拒绝。后续工具处理和数据库写入应在读取线程之外执行。

**验收**　保留原有 34 个离线用例，并通过 [CodexInterruptTest](baton-server/src/test/java/cn/m4gic7/baton/runner/codex/CodexInterruptTest.java) 和 [CodexTurnTest](baton-server/src/test/java/cn/m4gic7/baton/runner/codex/CodexTurnTest.java) 验证启动期间停止、重复停止、回执乱序、断线、超时和原会话续聊。模拟长轮次时能看到增量，回调等待期间仍能处理反向请求。无论中断回执和完成通知谁先到，都只依据匹配的 `turn/completed` 确认终态。进程退出或调用中断后无残留等待项，未确认的请求不会自动重发。

## 第 2 步 · 让两个 Agent 独立运行

**v0.1 · PR 2**　同一成员按顺序处理请求，两个成员可以同时工作。

调整 [Main.codexRunner](baton-server/src/main/java/cn/m4gic7/baton/Main.java)、`Runner` 和 `CodexRunner`，新增 `RunnerFactory`、`AgentSession` 和 `AgentRuntime`。

- [ ] **2.1 按成员创建 Runner。** 用工厂替换 Spring 共享单例。成员首次执行时创建 Runner，关闭成员仅回收其自身资源，应用退出时统一关闭。
- [ ] **2.2 分开管理三种 ID。** 用 `agentId` 标识成员、`sessionId` 标识 Baton 会话、`nativeThreadId` 标识 Codex 会话。旧 `RunnerReply.sessionId` 继续表示原生 ID，由适配层转换。
- [ ] **2.3 封装会话操作。** 将会话绑定到工作目录，提供启动轮次、订阅事件、中断和关闭操作。恢复失败时明确报错。保留同步 `Runner.run()` 和 `CodexChatDemo`。
- [ ] **2.4 控制并发和排队。** 为每个成员建立串行队列，等待时不占执行名额。建议默认最多 2 个成员并行，每次协作最多 6 轮，两项均可配置。分别记录排队超时和执行超时。
- [ ] **2.5 实现停止协作。** 停止后不接收新轮次，向运行中的轮次发送中断，等待最终状态。超时仍未确认时标记为 `UNKNOWN`。

**验收**　用两个模拟进程测试，等两者都收到输入才允许返回。A 的第二条输入按序等待，关闭 A 后 B 仍能续聊。已排队超时的输入不会再执行。

## 第 3 步 · 保存消息并自动唤醒收件人

**v0.1 · PR 3**　让服务端记住谁收到了什么消息，避免漏发和重复执行。

- [ ] **3.1 建立 SQLite 表。** 在 `baton-server/pom.xml` 引入 SQLite JDBC 和迁移支持。先建附录 A 中的五张表。
- [ ] **3.2 统一待办来源。** 新增 `MailboxRepository`，用数据库替换第 2 步的内存待办队列。内存只保留执行状态和唤醒信号。
- [ ] **3.3 保存消息并返回回执。** 由 `MessageService` 在短事务内校验成员、保存消息，提交后通知收件人。相同调用返回原回执，不按正文去重。回执只证明已收件。
- [ ] **3.4 原子领取消息。** 在 `WakeupService.tryDispatch(agentId)` 中检查成员空闲、协作未停止、轮数充足。在同一事务中领取最早的待投递消息、创建轮次并扣减预算。提交后才调用模型。
- [ ] **3.5 补偿遗漏的唤醒。** 新消息到达、当前轮结束、全局并发名额释放时重新检查待办。服务重启时扫描已入库但尚未投递的消息。
- [ ] **3.6 处理断线和未知状态。** 区分未发送、可能已发送、已拿到原生轮次 ID、已结束。对可能已执行的输入先核对原生历史，证据不足时暂停会话并标记 `UNKNOWN`，禁止自动重放。

**验收**　用临时数据库模拟重复请求、并发领取、回信早到、写库后通知前崩溃、发送后回执前断线、轮数用尽和人工停止。每条收件消息最多自动启动一个轮次，重启后仍能查明去向。

## 第 4 步 · 让 Agent 主动提问和回复

**v0.1 · PR 4**　用户只输入一次，A 主动询问 B，收到回复后自动继续原会话。

调整 `CodexAppServer.initializeOnce / attach` 与 `CodexTurn.awaitReply`，新增 `BatonToolHandler`、`AgentPromptBuilder` 和 `BatonCollaborationDemo`。

- [ ] **4.1 注册协作工具。** 仅在协作模式开启 `experimentalApi`，为新线程注册 `baton_send(to, body)` 和 `baton_reply(messageId, body)`。普通聊天保持原有配置。
- [ ] **4.2 注入协作说明。** 在提示词中写明可联系的成员、提问后何时结束本轮、收到答复后何时停止。
- [ ] **4.3 校验工具调用。** 收到 `item/tool/call` 时，校验连接、原生线程、活动轮次和参数。由服务端确定发送者，从原消息解析回复目标。
- [ ] **4.4 接入消息服务。** 用会话、轮次和 `callId` 组成幂等键。写库后立即返回消息编号，让发送者结束本轮，无需等待对方回答。
- [ ] **4.5 记录轮次结果。** 用 `TurnResult` 记录终态、可选文本和工具回执。允许协作轮次只返回工具结果。分别记录工具和轮次是否成功，原有同步聊天仍要求最终文本。
- [ ] **4.6 运行三轮问答演示。** 先用 `FakeAppServer`，再用两个真实 App Server 配合本地模拟响应，最后单独手动验证真实模型。A 给出答案后，等在途轮次结束并确认无待处理消息再退出。

### v0.1 验收场景

准备两个成员。A 负责回答用户，B 负责查资料。测试在 B 的临时工作目录中生成 `reference.txt`，写入随机代号，A 的输入和工作目录不提供代号。

| 时点 | 发生的事 | 必须能观察到的证据 |
| --- | --- | --- |
| A 第一轮 | 用户要求 A 向 B 查询代号。A 调用 `baton_send`，拿到消息编号后结束本轮 | A 的会话 ID、消息 M1、发送回执。此时协作仍未完成 |
| B 第一轮 | 服务端投递 M1。B 读取文件并调用 `baton_reply` | B 有独立会话，回复 M2 的 `replyTo` 指向 M1 |
| A 第二轮 | 服务端将 M2 投给原来的 A。A 回答用户并停止 | A 的原生 `threadId` 保持不变，答案等于随机代号，没有第四轮 |

**验收时应当恰好有一条用户输入、三个模型轮次、两条成员消息，全程无需人工转发。** 分两次测试，让 B 分别在 A 第一轮结束前和结束后回复，两种时序都要通过。测试同时核对调用记录，避免仅凭最终文本判断通信成功。

补测越权收件人、伪造身份、旧轮次回调、重复工具请求和只在文本里提到成员的情况。以上情况均不应额外触发轮次。

## 第 5 步 · 接入 Dashboard 和命令行

**v0.2**　让用户能看到协作过程，也能主动停止和恢复。

- [ ] **5.1 提供本机 HTTP API。** 支持创建协作、查看成员、查询消息、停止与恢复。复用第 2、3 步的运行时和消息服务。
- [ ] **5.2 推送 SSE 事件。** 为状态变化和消息事件分配序号。刷新或断线重连时，通过快照与后续事件恢复视图。
- [ ] **5.3 实现 Dashboard。** 在 `baton-dashboard` 展示成员列表、当前会话、消息往来与执行状态，接入停止和恢复操作。
- [ ] **5.4 实现 `baton-cli`。** 命令行调用与 Dashboard 相同的应用服务，共用校验规则和回执。

**验收**　页面可以还原 A → B → A 的完整过程。关闭页面不影响协作，重新打开后状态一致。任一入口停止协作后，不再自动唤醒成员。

## 第 6 步 · 实现任务分派和依赖编排

**v0.3**　让协调 Agent 决定谁来执行任务，由服务端跟踪每次执行并校验结果。

- [ ] **6.1 建立任务模型。** 在已有 `Run` 下新增 `Task` 和 `Dispatch`。同一任务每次重派都生成独立的 `dispatchId`。
- [ ] **6.2 建立任务依赖图。** 校验依赖存在且无环。依赖未完成时任务保持 `pending`，全部成功后才转为 `ready`。
- [ ] **6.3 接入协调 Agent。** 支持查看就绪任务、选择成员和分派。向 Worker 注入任务说明、`taskId`、`dispatchId` 和汇报规则。
- [ ] **6.4 处理完成报告。** 收到 `worker_done` 后校验发送者和当前分派。在同一事务中保存报告、更新任务与分派状态、推进依赖并记录回执，提交后唤醒协调者。
- [ ] **6.5 支持重派与人工决策。** 重复或过期报告不得重复结算。将“已完成检查”和“检查结果合格”分开记录，需要人工决定的任务在决策前保持阻塞。

**验收**　任务 A 完成后，B、C 可以并行执行。两者成功后 D 才就绪。重派 B 后，原 Worker 的迟到报告不能改变新分派的状态。需人工决策的任务在确认前不继续。

## 第 7 步 · 接入第二种 Agent

**v0.4**　让不同厂商的 Agent 共用同一套通信与调度逻辑。

- [ ] **7.1 选择第二个适配器。** 从本机能验证的 Claude 或支持 ACP 的 CLI 中选择一个，跑通单轮对话和会话恢复。
- [ ] **7.2 统一能力声明。** 对照两套实现，统一消息、工具调用、失败和结束事件，声明各自支持的恢复、中断和追加指令能力。
- [ ] **7.3 支持运行中追加指令。** 对支持 `steer` 的会话校验当前轮次再追加。其他会话明确排队，并向调用方返回排队状态。
- [ ] **7.4 实现跨厂商交接。** 更换执行工具时保留成员身份和任务归属，新建原生会话并显式传递上下文摘要。

**验收**　用两种 Agent 重跑第 4 步的问答场景，交换提问者和回答者后仍可通过。更换厂商后能查到原任务和交接记录。

## 第 8 步 · 隔离工作区并开放代码写入

**v0.5**　先完成隔离和审批，再让多个成员并行修改代码。

- [ ] **8.1 创建独立工作树。** 为需要并行写入的成员准备独立 Git worktree，记录工作目录、分支和分派的对应关系。
- [ ] **8.2 约束写入权限。** 由服务端限制可写目录与可执行命令，明确哪些操作需要人工审批。工作树只负责隔离文件改动。
- [ ] **8.3 支持独立取消。** 取消单个成员时只停止它的执行，保留已有差异和执行记录供审查。
- [ ] **8.4 审查、合并与清理。** 展示变更和测试结果，经用户确认后合并。清理前检查未提交改动和仍在运行的任务。

**验收**　两个成员同时修改同一文件时各自保留差异，取消其中一个不影响另一个。未经确认的改动不会合入用户分支。

## 附录 A · 第 3 步的数据库表

| 首批表 | 关键内容与约束 |
| --- | --- |
| `runs` | 协作目标、成员范围、状态、剩余轮数、停止标记。首版只管理一次协作，不要求创建任务图 |
| `agents` / `sessions` | 成员配置及原生会话映射。每个活跃会话只能有一个执行者 |
| `messages` | `message_id`、`run_id`、发送与接收成员、类型、正文、`reply_to`、顺序号、幂等键。相同调用重复提交返回同一回执 |
| `turns` | 本地轮次 ID、所属会话、输入消息 ID、原生轮次 ID、状态、时间和失败原因。首版一条收件消息最多自动启动一个轮次 |

## 附录 B · 设计取舍与协议验证

| 当前设计或顺序 | 建议 | 原因 |
| --- | --- | --- |
| Spring 共享一个 `CodexRunner` | 改成工厂创建，每个活跃成员持有独立 Runner | 当前整轮持锁。模拟超时设为 3 秒时，同实例第二个请求耗时 5.90 秒，独立实例只需 3.01 秒 |
| 先做完流式输出、追加指令、回收，再进多成员阶段 | 先拆协议读写、保留同步入口，支持增量事件和停止。主动插话与精细回收延后 | A 等 B 回复只需要结束当前轮、收到消息后开启下一轮 |
| 先接多家 CLI，再做自主通信 | 先让两个 Codex 成员互发消息 | 可以独立定位协议、排队与唤醒问题，第二个厂商接入时已有可复用的测试 |
| 尽早要求模型在终端执行 `baton-cli` | 第一版通过 App Server 注册受限的协作工具，CLI 后续复用同一服务 | 当前轮次使用只读沙箱并关闭工具网络。先验证现有 stdio 通道，可减少对 Shell 和本机端口的依赖 |
| 可靠性集中在最后阶段 | 去重、取消、并发限制和状态未知处理随消息系统落地 | 收到回执前断连时，自动重跑可能产生第二条消息或启动第二轮 |

保留 Java 21、Spring Boot、SQLite 和单体部署。保留现有 `Runner.run()`、`CodexChatDemo` 和只读策略。首版一个服务进程管理一个本地数据库，不引入进程共享池、PTY 自动输入或分布式调度。

仅在真实需求出现时再投入 PTY 兼容、共享 App Server 进程池、跨主机协作和嵌套 Worker。若首批用户更需要自动改代码，可把整套可写工作区能力提前到 v0.3 之后，仍须先完成隔离与审批。

### 已验证的协议边界

本机 `codex-cli 0.146.0` 的独立验证使用临时 `CODEX_HOME`、真实 App Server 和仅在本机运行的模拟模型响应。保持 `read-only`、`approvalPolicy=never` 及轮次工具网络关闭。新建线程后收到一次 `baton_send` 回调，返回模拟回执后正常结束。重启进程并恢复同一线程后再次收到回调，两轮均完成。

这只验证了工具声明、回调、返回和跨进程恢复。Baton 尚未接入，真实模型能否按要求自主调用工具仍需第 4 步验收。[Codex App Server 协议](https://developers.openai.com/codex/app-server/) 将动态工具标为实验特性。升级时先运行协议测试，确认不可用时关闭该适配功能，保留普通对话。备选方案是通过本地 stdio MCP 服务暴露相同的两个工具，复用 `MessageService`，无需放宽工作区权限。

## 附录 C · 回归命令和参考源码

在完整检出仓库的根目录执行。每个 PR 同步更新 README 中的“当前进度”和验收项。

```bash
# 现有默认测试。后续把离线用例加入这一组
(cd baton-server && mvn test)

# 可选检查。需要本机 Codex，不发起模型推理
(cd baton-server && mvn -Dtest=CodexRunnerIT#readsCodexModelCatalog test)

# 生成本机实验协议定义，核对动态工具、轮次控制和回调字段
codex app-server generate-ts --experimental --out "$(mktemp -d)"

# 修改 Dashboard 后执行
(cd baton-dashboard && npm ci && npm run lint && npm run build)
```

可对照 Orca v1.4.321 的 [Worker 提示词](https://github.com/stablyai/orca/blob/v1.4.321/src/main/runtime/orchestration/workers/launch/worker-dispatch-preamble.ts#L123-L169)、[邮箱通知](https://github.com/stablyai/orca/blob/v1.4.321/src/main/runtime/orchestration/mailbox/notifications/mailbox-notification-coordinator.ts#L103-L134)、[投递前登记](https://github.com/stablyai/orca/blob/v1.4.321/src/main/runtime/orchestration/mailbox/structured-pointer/structured-mail-card-admission.ts#L188-L267) 和 [任务结算](https://github.com/stablyai/orca/blob/v1.4.321/src/main/runtime/orchestration/db/dispatch-context/worker-report-settlement.ts#L66-L205)。当前编排入口见 [Orca 官方文档](https://orca.dev/docs/cli/orchestration)。
