# 事件状态机、降级与深度诊断设计

> 配套白皮书 §4.1（双模型路由 + 可靠性增强）、§4.2/4.3（异步深度诊断与升级路由）与 §5.1（事件生命周期管理）的详细设计文档。
> 本文档的实现已通过 **382 个单元测试**（2026-12-21 `test` 全量全绿，41 个测试类；另有 2 个集成用例需本地 Milvus/Ollama 基础设施、以 `gradle integrationTest` 触发；明细见 §6.8）+ 30 个前端单元测试 + 端到端死锁/降级/深度诊断链路验证。
>
> 阅读路线：**§1** 讲两条硬约束（告警不刷屏、LLM 挂了巡检不能停）与 AI 漏报兜底，**§2** 事件状态机与指纹去重，**§3** LLM 降级与阈值兜底，**§4** 单元与端到端验证，**§5** 审计日志，**§6** 异步深度诊断与升级路由全链路。

## 1. 设计背景

巡检调度器（[OpsScheduler](../src/main/java/com/aiops/aiopscopilot/service/OpsScheduler.java)）每分钟跑一次，必须满足两条硬约束：

1. **告警不刷屏**：同一持续性故障（如死锁）在恢复前会被反复"发现"，必须去重——否则 60 条/小时的告警风暴会淹没真正重要的信号，且每轮重复 LLM 推理浪费 Token。
2. **Ollama 挂了巡检不能停**：LLM 是核心决策组件，但不是唯一手段。当 Ollama 进程不可用、网络异常或推理卡死时，巡检调度器必须降级到硬阈值判断，否则等同于"AI 一挂，监控全瞎"。

补充约束：**AI 漏报兜底**——模型可能误判 normal（例如 qwen3:8b 关闭思考链后对复合故障识别有盲区），代码层必须在关键指标严重超阈值时强改 warning/critical，不依赖 AI 的正确性。兜底闸同样覆盖"判不了"（模型输出契约外 status）的目标：硬信号是确定性观测，模型"没说话"不能让死锁漏报一整轮。

## 2. 事件状态机与去重

> 同一持续性故障会被反复"发现"——状态机负责把它压成"NEW 1 次 + 心跳 N 次 + RESOLVED 1 次"。

### 2.1 状态机定义

```
NEW（首次发现）→ ACTIVE（持续中，第二周期起改走 INFO 心跳日志）
   → RESOLVED（该目标连续 3 轮 normal 后自动归档；LLM_UNAVAILABLE 等全局事件按连续 3 轮未降级归档）
```

| 状态 | 触发条件 | 输出 |
|------|----------|------|
| NEW | 当前轮 fingerprint 在 store 中不存在或上次已 RESOLVED | [OpsAlertReporter.report](../src/main/java/com/aiops/aiopscopilot/service/OpsAlertReporter.java) — ERROR + ASCII 框线全量报告 |
| ACTIVE | 同 fingerprint 仍在（未 RESOLVED） | [OpsAlertReporter.logHeartbeat](../src/main/java/com/aiops/aiopscopilot/service/OpsAlertReporter.java) — INFO 一行心跳 |
| RESOLVED | 同一目标连续 3 轮巡检 normal（全局事件为连续 3 轮未降级）后自动标记 | [OpsAlertReporter.logResolved](../src/main/java/com/aiops/aiopscopilot/service/OpsAlertReporter.java) — INFO 一行恢复 |

### 2.2 Fingerprint 构造（基于指标快照，不基于 LLM 文本）

**关键设计决策**：fingerprint 基于**指标快照特征**，**不基于 LLM rootCause 文本**。

> 原因：LLM 对同一故障的描述每次会略有不同（2026-09-15 实测：死锁 NEW 轮的 rootCause 是"存在死锁，死锁线程为 deadlock-worker-1 和 deadlock-worker-2，分别在等待对方持有的锁..."，后续 ACTIVE 轮变成"存在死锁，deadlockedThreads 列出的线程 deadlock-worker-1 和 deadlock-worker-2 因锁顺序问题相互等待..."）。用文本前缀做指纹会导致同故障被反复识别为 NEW、去重失效。
>
> 指标特征是稳定的：只要同一类指标异常（如 BLOCKED>0），无论 LLM 怎么描述都会合并到同一指纹。

实现：[IncidentStore.fingerprintOf](../src/main/java/com/aiops/aiopscopilot/service/IncidentStore.java)

```
fingerprint = 异常级别 + "|APP=" + 目标名 + ";" + 指标特征串
```

指标特征串的构造规则（按优先级）：

| 条件 | 特征片段 | 说明 |
|------|----------|------|
| snapshot 含 `deadlockDiagnosis` 字段 | `DEADLOCK;` | OpsScheduler 在 BLOCKED>0 时主动调用 ThreadMXBean 触发 |
| `blockedThreads > 0` | `BLOCKED=N;` | N 是具体数量（同数量合并） |
| `cpuUsage > 0.8` | `HIGH_CPU=X;` | X = `(int)(cpu * 10)`，分桶避免轻微波动（0.91 vs 0.92）产生不同指纹 |
| `heapUsage > 0.85` | `HIGH_HEAP=X;` | 同 CPU 分桶逻辑 |
| `gcCountLast5m > 10` | `FREQUENT_GC;` | 疑似内存泄漏 |
| 以上均无且 `maxRequestSeconds > 5` | `SLOW_REQ;` | 纯延迟信号；避免指纹退化成 ZERO_QPS 后被空闲基线门控误降为 normal |
| 以上均无且 `qpsLast1m == 0 且 cpu >= 0` | `ZERO_QPS;` | 应用假死信号（兜底特征）；cpu>=0 排除指标拉取失败的 -1 哨兵 |

> **ZERO_QPS 只作兜底特征**：已有死锁/阻塞/CPU/堆/GC/SLOW_REQ 等更具体信号时不再附加——否则同一故障会因"最近一分钟恰好有没有流量"在两种指纹间抖动，被状态机拆成两条并发 ACTIVE 事件，心跳、防抖窗口与 5 分钟升级计时全部按指纹分裂。

**示例**：死锁场景 → `CRITICAL|APP=aiops-copilot;DEADLOCK;BLOCKED=2;`（伴随 QPS=0 也不改变指纹）

**APP 前缀**：目标名进指纹第一位——状态机按指纹字符串去重，不同应用的故障天然分成独立事件，心跳/防抖窗口/5 分钟升级计时互不干扰，状态机本身零改动。巡检快照结构相应升级为 `{targets:{<目标名>:{...7 语义...}}}`（self 永远在列），巡检对每个目标逐一判定、逐一进状态机。

### 2.3 存储选型：本地 JSON 快照

- 实现：`ConcurrentHashMap<String, Incident>` 作为运行时状态，每次变更经 `AiopsStatePersistence` 写回 `data/aiops-state/incidents.json`（临时文件 + `ATOMIC_MOVE` 替换），启动时加载快照恢复
- 取舍：单用户展示分支保持零外部存储依赖；重启后可恢复未结束事件，避免丢失故障上下文
- **RESOLVED 保留窗口 1 小时**：已归档记录不再无限期驻留，超过 1 小时的 RESOLVED 由下一轮 `bumpNormalAndResolve` 顺带清除（过期判定显式 `remove(key, value)`，不依赖 `compute` 返回 null）。理由：复发判定依赖"同指纹的旧 RESOLVED 记录还在"，但无限期保留既让内存单调增长、又会把数月前的同指纹误判成 relapse；1 小时覆盖同一次故障的合理复发周期，过期后同指纹按全新 NEW 处理

### 2.4 Incident 不可变性

每次状态更新都新建 `Incident` 实例（所有字段 final），保证 `ConcurrentHashMap` 读写的内存可见性。`consecutiveNormalRounds` 计数通过新建实例递增，不暴露 setter，避免外部意外修改。

状态流转统一走 `compute` / `computeIfPresent`（单键原子），不用 `forEach + put` 的 get-then-put——后者与 `recordOrUpdate` 并发时会丢失更新（`put` 静默覆盖刚写入的 ACTIVE 版本，复活已 RESOLVED 的事件）。当前调用方是单线程调度器、竞态本不可达，改用原子方法是为了让正确性不依赖外部并发约定。

`durationOf` 取 `firstSeen → lastSeen`（而非 `firstSeen → now`）：`lastSeen` 每轮刷新，归档时写为确认恢复的时刻，心跳里的"已持续 N min"反映从首次发现到确认恢复的观测时长，RESOLVED 事件被查询时也不会"持续增长"。

## 3. LLM 降级与阈值兜底（远程优先 + 本地兜底）

> LLM 是核心决策组件，但不是唯一手段。模型调用默认走远程优先链（智谱 glm-4.7-flash → glm-4-flash-250414），远程不可用/限流时回落本地 Ollama（快通道 qwen3:8b、深度通道 deepseek-r1:8b）；`aiops.models.local-fallback-enabled=false` 可关闭本地兜底。本章八条防线：超时保护、Ollama 连接级超时、框架重试收紧、降级路径、推理让路、阈值兜底、AI 漏报兜底、失效显式告警。

### 3.1 LLM 超时保护

[OpsScheduler.callLlmWithTimeout](../src/main/java/com/aiops/aiopscopilot/service/OpsScheduler.java)：

```java
CompletableFuture<String> future = CompletableFuture.supplyAsync(() ->
        inspectorChatClient.prompt().user(prompt).call().content(), llmCalls);
return future.get(llmTimeoutSeconds, TimeUnit.SECONDS);  // 默认 90 秒，可经配置覆盖
```

- 超时预算：`aiops.inspection.llm-timeout-seconds`（默认 90；远程模型单次超时 `aiops.models.zhipu.timeout=5m`。原 45s = fixedDelay 60 秒的 75% 余量很薄：稳定 system prompt 热态实测 13-27s 尚可，但 Ollama 卸载模型后冷启动要重新加载约 6s 并全量 prompt eval 约 33-51s，45s 会误报 llm_timeout；2026-11-08 双实例实测 49s 的 LLM 轮也曾被预算截断。90s 覆盖单目标冷启动，同时保留硬上限避免真正僵死的调用无限等待；多目标 / 负载更高时按目标数上调至 90-150）
- **Prompt 前缀缓存（2026-12-08 修复）**：此前 `queryTimestamp` 每轮都变且放在 user prompt 最前面，Ollama prompt cache 前缀命中为 0，每轮全量重算约 1360 token（prompt eval 40.8s），叠加约 5s 生成稳定撞 45s 硬超时。现在固定规则、输出契约、判定口径全部在 `INSPECTION_SYSTEM_PROMPT`，user 消息以固定前缀 `按系统契约判定以下指标快照，只输出 JSON：\n` 开头，时间戳只作为快照数据放在后面；热态 prompt eval 降到可缓存前缀 + 增量 token，实测整轮 15-16s。
- 跑在专用虚拟线程执行器 `llmCalls` 上而非公共 ForkJoinPool：超时后 `future.cancel(true)` 并不能中断底层 HTTP，被占死的应是廉价虚拟线程，不能落在 commonPool 上饿死其他并行计算
- 超时后本周期走降级路径，Ollama 侧推理自行结束

**指标拉取超时（2026-09-30 评审补充）**：超时防线不只在 LLM 侧——[PrometheusTool](../src/main/java/com/aiops/aiopscopilot/tool/PrometheusTool.java) 的 RestClient 显式配置连接 2s / 读取 5s 超时（`JdkClientHttpRequestFactory`）。RestClient 默认请求工厂不设超时，Prometheus 挂起（接受连接但不响应）时 `queryScalar` 会永久阻塞；`@Scheduled` 单线程调度器 + fixedDelay 语义下，后续巡检全部静默停摆，监控系统自身悄然死亡且无任何告警。多目标下每目标一个虚拟线程并行采集，不随目标数放大。

**查询并行（2026-11-13 优化）**：一个目标的 8 条 PromQL（6 条默认档语义 + 2 条 QPS 子查询）彼此无依赖，此前**串行**执行意味着采集最坏耗时 = 8 × (连接 2s + 读取 5s) ≈ 56s（黑洞地址实测 40s）——采集阶段就吃掉了整个 60s 巡检周期，LLM 的 45s 预算被前置开销挤到周期之外（当时实测巡检周期被拉到 69s）。改为**并行**发起（每条查询一个虚拟线程，墙钟 = 最慢的一条 ≈ 5-7s）后，采集阶段回到预算内，60s 周期重新成立。并行度 = 每目标 ≤8 条；多目标时总量 = 8 × 目标数，Prometheus 侧自行排队（其默认 `query.max-concurrency=20`）。RestClient / JDK HttpClient / Jackson ObjectMapper 均线程安全。回归见 [PrometheusToolSnapshotTest](../src/test/java/com/aiops/aiopscopilot/tool/PrometheusToolSnapshotTest.java)：用 JDK 内置 HttpServer 起假 Prometheus，记录每条查询的并发进入数，断言最大并发 ≥2（结构断言，不依赖机器速度；改回串行会立刻红）。

**框架级重试收紧（2026-11-13 调整，2026-11-14 语义修正）**：Spring AI 默认 `max-attempts=10` + 退避倍率 5 + 退避上限 180s ⇒ 单次失败调用最多重试约 **19 分钟**。本项目自研了超时（巡检 90s，早期 45s / 深度诊断 15min）、阈值降级、推理让路三层防线，框架重试会绕开这三层：巡检超时只中断"等待"，底层虚拟线程继续重试打 Ollama，每分钟新增一个 ⇒ Ollama 挂 1 小时后 60 个僵尸重试线程同时在打，恢复瞬间被淹没（NUM_PARALLEL=1 时更致命）。`application.yml` 收紧为 `spring.ai.retry.max-attempts: 1` + 秒级退避（初始 1s / 倍率 2 / 上限 10s）。**语义注意（2026-11-14 实证）**：该属性经 `SpringAiRetryAutoConfiguration` 映射为 spring-core 7 `RetryPolicy.maxRetries`，即"初次之外的额外尝试次数"——此前配 2 实际是 3 次尝试（jshell 实测 `maxRetries(N)` = 初次 + N 次）；且读超时异常（`ResourceAccessException`）在框架重试白名单内、每次重试重新计时，配 2 时僵死调用最长 16m×3=48 分钟才终结。取 1 后终结上界收敛为 16m×2=32 分钟（让路宽限 `zombie-grace-minutes` 按该上界配置）。

**Ollama 连接级超时（2026-11-13 补充）**：重试收紧防的是"失败后的重试风暴"，但防不了"僵死后的永久挂起"——自动装配的 OllamaApi 用默认请求工厂，**读超时无限**：Ollama 进程僵死（接受连接但不响应）时 `future.get(90s/15min)` 只中断"等待"，`future.cancel` 断不了底层 HTTP，巡检每分钟超时一次 ⇒ 每分钟泄漏 1 个挂死在线程读取上的虚拟线程，只进不出。`AiConfig#ollamaApi`（自定义 Bean 顶替自动装配）给 REST `.call()` 路径装上连接 10s + 读超时 16m（= 深度诊断 15min 硬超时 + 1min 余量：合法推理绝不截断）。注意卡死调用的终结上界是**读超时 × 框架尝试次数**（读超时异常在重试白名单内、每次重试重新计时；`max-attempts=1` 即初次+1 次重试 ⇒ 最长 ≈32 分钟），而非单次读超时 16 分钟（2026-11-14 实证修正）。流式路径（WebClient/SSE）不设此超时：流式增量返回数据，强行设响应超时会误杀长思考的合法停顿。异步超时实测（2026-11-14）：本栈未配置 `spring.mvc.async.request-timeout` 时不会被"30 秒默认值"切断（连续数据流存活 4 分钟、全静默 5 分钟，零 AsyncRequestTimeout），该默认行为随栈版本可能变化，需钉死时可显式配置。

### 3.2 降级路径

[OpsScheduler.handleDegraded](../src/main/java/com/aiops/aiopscopilot/service/OpsScheduler.java)：

```
catch (TimeoutException | Exception):
  if snapshot != null:
    handleDegraded(snapshot, start, trackUnavailable)  // 走阈值兜底
  else:
    recordInspection("error", ...)   // 指标拉取也失败，本轮完全失败
```

降级路径调用 [fallbackByThreshold](../src/main/java/com/aiops/aiopscopilot/service/OpsScheduler.java) 为每个目标产出与 LLM 等价的判定（`TargetJudgment` 列表，**不是 JSON**），再直接走 [routeJudgments](../src/main/java/com/aiops/aiopscopilot/service/OpsScheduler.java)（`degraded=true`）：
- 仍接入 IncidentStore 状态机去重（同一指纹的 NEW→ACTIVE 流转不变）
- `metricsService.recordInspection("degraded_" + status, ...)` 标记降级路径，便于运维区分
- 第三个参数 `trackUnavailable` 控制"让路轮"是否计入 LLM 失效计数（见 §3.5）

> **历史说明**：本节早期版本描述的"降级路径调用 fallbackByThreshold 构造与 LLM 等价的 JSON，再走 `handleInspectionResult(..., degraded=true)`"是 2026-10 前的实现——当时降级路径复用模型的 JSON 解析通道。现已改为直接产出判定对象，**JSON 解析只发生在 AI 路径**；降级路径因此不会因模型输出格式问题而误入 parse_error 通道。

**推理让路**：深度诊断有 PENDING/RUNNING 任务时，巡检跳过 LLM 直接走阈值兜底（审计 `DEGRADED|reason=diagnosis_running`，实测单轮让路仅耗时 66ms）。动机：本地兜底单 Ollama（CPU 推理且 NUM_PARALLEL=1）下 qwen3 巡检与 r1 深度推理并发会互相拖慢——实测 r1 被拖到 15 分钟硬超时、巡检也曾每轮超时（早期 45s 预算，对应 §6.3 的 530 秒争抢实测）。让路是主动调度不是故障：`handleDegraded` 增加 `trackUnavailable` 参数，让路轮**不计入** `trackLlmUnavailable` 的连续失效计数，避免把"r1 在忙"误报成"Ollama 挂了"。控制台的降级行文案因此写"本轮未走 AI"而非"LLM 不可用"（具体原因看审计的 reason）。远程优先路径下该机制同样保留，用于避免本地兜底并发争抢。

**盲指标前置闸（2026-12-08）**：Prometheus 不可达或查询失败时，快照可能是 `error` 块，或 5 个阈值指标（`cpuUsage` / `blockedThreads` / `heapUsage` / `qpsLast1m` / `gcCountLast5m`）全部是 `-1` 哨兵的块。此时 qwen 没有任何证据，调用只会烧 CPU；r1 同样没有证据，自动升级只会产生注定失败的诊断。`MetricsObservability` 作为唯一口径：**所有目标都不可观测时，直接记 `blind` / `degraded_blind`，跳过 qwen 与 r1，不把盲轮当 normal 归档存量故障，也不冒充 `parse_error` 去误导排查模型/prompt**。只要还有一个目标有可用指标，就不拦截——局部数据仍可能支持深度分析，缺数据的目标在路由层单独判 unknown。
### 3.3 阈值兜底规则

[OpsScheduler.fallbackByThreshold](../src/main/java/com/aiops/aiopscopilot/service/OpsScheduler.java) 的硬阈值判断（优先级：死锁 > OOM > 假死 > GC > CPU）：

| 条件 | 级别 | rootCause 标注 |
|------|------|---------------|
| `blockedThreads > 0` | critical | `规则判定：检测到 N 个线程被阻塞，疑似死锁` |
| `heapUsage > 0.95` | critical | `规则判定：堆内存使用率 X% > 95%` |
| `qpsLast1m == 0 且 cpu >= 0 且最近连续 3 轮有真实流量（10 分钟窗口内）`（连续第 1 轮） | warning | `规则判定：最近 1 分钟请求数为 0（第 1 轮，待确认——可能为空闲低流量，连续 2 轮后升级 critical）` |
| `qpsLast1m == 0 且 cpu >= 0 且最近连续 3 轮有真实流量（10 分钟窗口内）`（连续 ≥ 2 轮） | critical | `规则判定：最近 1 分钟请求数为 0，已连续 N 轮，端口在但无请求，应用可能假死` |
| `gcCountLast5m > 10` | warning（若未达 critical） | `规则判定：5 分钟内垃圾回收 N 次 > 10，疑似内存泄漏` |
| `cpuUsage > 0.90` | warning（若未达 critical） | `规则判定：CPU 使用率 X% > 90%` |

**QPS=0 连续确认（ZERO_QPS_CONFIRM_ROUNDS=2）**：actuator 抓取已从 QPS 基线中扣除，合法空闲/低流量系统每轮 QPS 都是严格 0——单轮 critical 会让空闲环境每分钟误报一次"应用假死"（告警狼来了效应）。改为连续 2 轮确认：第 1 轮 warning"待确认"，QPS 恢复 >0 即归零计数，连续 2 轮才升级 critical。真实假死只多等 1 分钟确认，换来空闲系统零误报（2026-09-30 实测：空闲系统兜底第 1 轮正确输出 warning 待确认）。AI 路径的巡检 Prompt 同步增加了"CPU 极低且无其他异常时 QPS=0 可能为合法空闲"的边界说明，双路径口径一致。兜底路径直接产出判定对象（不拼接、不序列化 JSON），不存在手写 JSON 转义问题。

**QPS=0 基线门控（TrafficBaseline，2026-12-15 修订）**：连续确认之上再加一道——QPS=0 只有在"最近确实有持续流量、随后跌到零"时才构成假死信号。全新启动、单次访问后长期空闲的实例 QPS 恒为 0，没有基线门控时仍会被连续 2 轮确认误判成 critical 假死。旧实现用一次性布尔值 `observedTraffic`，一旦观测到流量就永久武装，导致空闲实例每 5 分钟升级一次 r1 深度诊断、单机 CPU 被反复打满（2026-12-15 实测：58 次自动诊断全部指向同一 ZERO_QPS 指纹，累计推理 454.9 分钟）。现在的口径：每个目标维护 `TrafficBaseline`（连续有流量轮数 / 最后一次流量时刻 / 当前零流量轮数）；**连续 3 轮 QPS≥1（真实流量）才建立基线，距最后一次流量超过 10 分钟自动失效，长时间零流量后必须重新累计**。连续计数的归零仍由两条路径同一口径维护——`fallbackByThreshold` 内零流量轮升计数、其余归零，`routeJudgments` 入口观测到 QPS≠0（>0 有流量 / <0 查询失败）都打断序列："没观测到"不能充当连续假死的一环。

**AI 路径空闲门控（2026-11-14，2026-12-15 对齐时间窗）**：基线门控同时覆盖 AI 路径——模型按巡检 Prompt 第 3 条会对空闲系统的 QPS=0 判"低流量或假死待确认"warning；若放行，空闲环境每次 AI 轮都新增/维持一条 ZERO_QPS 事件。补齐：AI 判 warning 但该目标**不具备最近连续 3 轮真实流量**、且指纹**只剩** `ZERO_QPS`（无死锁/高堆/高 CPU/GC 任一硬信号，复用 `fingerprintOf` 判定）时降为 normal 并记审计（`aiStatus=warning` 如实保留）；被门控压下的 warning 不触发 low-confidence 深度复核。**ZERO_QPS 指纹一律不自动升级深度诊断**（见 §6.4），真实假死仍以 critical 事件保留在状态机与告警里，需要时人工 `POST /api/diagnosis`。

**无指标证据 warning 门控（2026-12-17）**：全部指标有效且观测完整、QPS>0，但模型仍输出 warning 时，若指纹退化为无任何异常特征的 `WARNING|APP=<target>;`（如仅"低流量或假死待确认"），降为 normal 并记审计 `noAnomalySignal`；带 `SLOW_REQ;`/`BLOCKED=..` 等真实特征的 warning 不受影响，指标有 -1 哨兵时保留原判定交给可观测性闸门。

**慢请求排除 SSE 长连接与错误分发（2026-12-17）**：`maxRequestSeconds` 的 PromQL 用 `uri!~"/api/chat/conversations/[^/]+/stream|/api/chat/assets/stream|/error"` 排除两条 SSE 路径与 `/error` 错误分发——SSE 连接保持打开数分钟直到关页，duration max 是连接存活时长而非慢请求，此前会把 105s/1830s 级 SSE 连接（以及断连后继承整条 SSE 连接时长的 `/error`，实测 9045s）误报为 `SLOW_REQ`。

### 3.4 AI 漏报兜底（applyThresholdBackstop）

[OpsScheduler.applyThresholdBackstop](../src/main/java/com/aiops/aiopscopilot/service/OpsScheduler.java) 在 LLM 路径（非降级）中额外加一道兜底：

- **仅当 AI 判 normal 或“判不了”（契约外 status）时介入**（warning/critical 不改判，避免覆盖 AI 的更细致判断）
- normal 但 `blockedThreads > 0` → 强改 critical
- normal 但 `heapUsage > 0.95` → 强改 critical
- normal 但 `cpuUsage > 0.90` → 强改 warning
- rootCause 追加 `[规则判定已介入：warning]`（或 `[规则判定已介入：critical]`）标注，便于事后定位 AI 漏报原因；代码内部仍把这条分类称为"阈值兜底/AI 漏报兜底"

### 3.5 LLM 长期不可用的显式告警（LLM_UNAVAILABLE）

Ollama 长期挂掉时每轮只留下一条 WARN 日志与 `degraded_*` 指标——"AI 瞎了"这样重要的故障不能只活在日志里。设计（`OpsScheduler.trackLlmUnavailable`）：

- **触发**：连续 3 轮降级（`handleDegraded` 被调用）即登记独立指纹 `CRITICAL|LLM_UNAVAILABLE;` 的 critical 事件，复用 5.1 状态机——后续降级轮走 INFO 心跳；偶发 1-2 轮降级（瞬时抖动）不告警
- **恢复**：LLM 正常返回即重置计数；事件由连续 3 轮未降级自动 RESOLVED（不受单个目标长期异常影响——它挂在巡检链路本身，不挂在目标上）
- **配套规则一（盲期不归档）**：降级轮的 normal 只是硬阈值判断、语义置信度低，不调用 `bumpNormalAndResolve`——否则 Ollama 长挂时事件会被"降级 normal"轮错误归档，随后又被下一轮降级登记为 NEW，反复震荡
- **配套规则二（降级不升级）**：降级路径不触发任何 4.3 深度诊断升级——远程与本地兜底都不可用时，输入相同快照排队只会产出一串注定 FAILED 的任务

## 4. 验证

> 两层验证：单测锁定状态机与阈值规则，端到端日志验证真实 Ollama 故障下的去重与降级行为。

### 4.1 单元测试

[IncidentStoreTest](../src/test/java/com/aiops/aiopscopilot/service/IncidentStoreTest.java) 覆盖 17 个用例（与评估集 F1/F3 重复的 2 条兜底用例已于 2026-11-13 去重删除，见 §6.8）：

| 维度 | 用例数 | 关键验证 |
|------|--------|---------|
| IncidentStore 状态机 | 9 | NEW→ACTIVE→RESOLVED 流转、复发重新置 NEW、normal 重置计数、按目标归档隔离（另一目标异常时本目标正常事件仍可归档）、durationOf 用 lastSeen、RESOLVED 超 TTL 清除、并发 record/bump 不丢更新 |
| AI 漏报兜底 | 3 | normal+BLOCKED>0→critical、normal+堆>95→critical、全正常不变 |
| Ollama 降级路径 | 5 | BLOCKED>0→critical、CPU>90→warning、QPS=0 连续 2 轮才 critical（首轮 warning 待确认）、GC>10→warning、全正常→normal |

另见 [故障注入评估手册](aiops-fault-injection-eval.md)：F1-F5 五类故障场景（死锁/内存泄漏/假死/慢接口/瞬时尖峰）的确定性回归由 [FaultInjectionEvaluationTest](../src/test/java/com/aiops/aiopscopilot/service/FaultInjectionEvaluationTest.java) 覆盖，验证指纹构造、阈值兜底与尖峰抑制的状态机行为。

### 4.2 端到端验证

**死锁去重**（[OpsScheduler](../src/main/java/com/aiops/aiopscopilot/service/OpsScheduler.java) 实际运行日志）：

| 轮次 | 行为 | 日志级别 |
|------|------|----------|
| Round 1 baseline | CPU=0、BLOCKED=0 → 正常 | INFO |
| Round 2（NEW） | 发现死锁，全量 ASCII 报告 + 根因 | ERROR |
| Round 3（ACTIVE） | `故障持续中 \| 指纹=CRITICAL\|APP=aiops-copilot;DEADLOCK;BLOCKED=2; \| 已持续 1min` | INFO 心跳 |
| Round 4（ACTIVE） | `已持续 3min` | INFO 心跳 |

**快通道 LLM 降级（历史日志，当时 45s 预算；当前默认 90s，日志模板为 `LLM 推理超过 {}s 未返回`）**（kill ollama 进程后，纯本地场景）：

```
17:48:06 巡检开始
17:48:08 WARN Spring AI Retry count 1
17:48:18 WARN Spring AI Retry count 2
17:48:51 WARN [OpsScheduler] LLM 推理超过 90s 未返回，启用阈值兜底
17:48:51 INFO [AIOps 心跳] 故障持续中 | 指纹=CRITICAL|APP=aiops-copilot;DEADLOCK;BLOCKED=2;  ← fallbackByThreshold 识别死锁
```

降级路径与 LLM 路径生成同一指纹（`CRITICAL|APP=aiops-copilot;DEADLOCK;BLOCKED=2;`），正确合并到同一事件，输出 INFO 心跳而非 ERROR 全量报告。

## 5. 审计日志

> 审计日志独立于业务日志，记录"AI 为什么这么判"的完整证据链，Agent 自身无写接口、不可篡改。

### 5.1 设计原则

[AuditLogger](../src/main/java/com/aiops/aiopscopilot/common/audit/AuditLogger.java) 独立于业务日志，落盘到 `logs/aiops-audit.log`（[logback-spring.xml](../src/main/resources/logback-spring.xml) 配置按天轮转、保留 30 天、200MB/文件、5GB 总上限、gzip 压缩）。

三条原则：
1. **不可被 Agent 篡改**——AuditLogger 不暴露任何写接口给 `@Tool` 层，Agent 无法读写审计记录
2. **独立 appender**——Logger 名 `com.aiops.aiopscopilot.audit`，`additivity=false` 不冒泡控制台，避免运维噪音
3. **结构化文本**——管道分隔格式 `时间|级别|类别|字段1=值1|字段2=值2`，便于 grep 与后续转 JSON

### 5.2 记录的决策点

| 方法 | 触发时机 | 示例输出 |
|------|----------|----------|
| `inspectionStarted()` | 每轮巡检开始 | `巡检\|START` |
| `inspectionFinished()` | 巡检结束 | `巡检\|END\|status=critical\|elapsedMs=3500\|fingerprint=CRITICAL\|APP=aiops-copilot;DEADLOCK;BLOCKED=2;` |
| `degradedPathTriggered()` | LLM 超时/异常/让路降级 | `巡检\|DEGRADED\|reason=llm_timeout\|elapsedMs=45000`（reason 另有 llm_error / inspection_error / diagnosis_running / interactive_active） |
| `backstopTriggered()` | AI 漏报兜底介入 | `巡检\|BACKSTOP\|target=aiops-copilot\|aiStatus=normal\|forcedStatus=warning\|metric=cpuUsage\|value=0.92` |
| `incidentNew()` | 事件首次发现 | `事件\|NEW\|fingerprint=...\|status=critical\|summary=...` |
| `incidentActive()` | 事件持续中心跳 | `事件\|ACTIVE\|fingerprint=...\|durationMin=3` |
| `incidentResolved()` | 事件恢复归档 | `事件\|RESOLVED\|fingerprint=...\|totalDurationMin=5` |
| `fallbackResult()` | 降级路径阈值判断结果 | `巡检\|FALLBACK_RESULT\|status=degraded\|rootCause=...\|snapshot=...` |

审计链闭合保证：每条 `巡检|START` 都有对应的 `巡检|END`——解析失败记 `status=parse_error`（降级路径为 `degraded_parse_error`）、指标拉取/兜底全失败记 `status=error`，不会出现只有 START 的悬空轮次。

## 6. 异步深度诊断与升级路由（白皮书 4.2/4.3）

> 同步等不起 r1 的分钟级推理——本章用"任务队列 + 轮询"把等待从请求线程移走：6.1 讲动机，6.2 数据流，6.3 参数，6.4 升级规则，6.5 深度 Prompt，6.6 审计事件，6.7 渠道边界，6.8 测试覆盖。

### 6.1 为什么必须异步

deepseek-r1:8b 启用思考链后单次推理实测 1.7-6.6 分钟（见白皮书双模型表），是巡检 60 秒预算的 2-7 倍，也远超任何合理的同步 HTTP 超时预算。当前深度通道默认先走远程 glm-4.7-flash(thinking) → glm-4-flash-250414，远程不可用或限流时才回落本地 r1；本地 r1 的长链推理在复合故障与 SOP 决策上有快通道不可替代的价值，但必须避免阻塞同步 HTTP 请求。解法是**任务队列 + 轮询**，把"等待"从请求线程移走。

### 6.2 组件与数据流

```
OpsScheduler（巡检）─4.3 规则命中─┐
                                 ├─→ DiagnosisService.enqueue（有界队列 20）
POST /api/diagnosis（人工）──────┘            │ PENDING
                                             ▼
                          单个虚拟线程 worker（deep-diagnosis-worker）
                                             │ RUNNING：deepChatGateway（远程 glm 思考链 → 本地 deepseek-r1:8b 兜底）
                                             │ 15 分钟硬超时
                                             ▼
                          SUCCEEDED(report) / FAILED(error)
                                             │
                          OpsAlertReporter.logDeepReport（控制台）
                          AuditLogger（深度诊断|END，落盘）
                          GET /api/diagnosis/{taskId}（轮询拉取）
                          POST /api/diagnosis/{taskId}/feedback（人工反馈）
                          GET /api/diagnosis/feedback/summary（反馈汇总）
```

涉及类：

| 类 | 职责 |
|----|------|
| [DiagnosisTask](../src/main/java/com/aiops/aiopscopilot/service/diagnosis/DiagnosisTask.java) | 不可变任务记录，状态 `PENDING→RUNNING→SUCCEEDED/FAILED` 经 with* 派生 |
| [DiagnosisService](../src/main/java/com/aiops/aiopscopilot/service/diagnosis/DiagnosisService.java) | 有界队列、单 worker、防抖、终态淘汰、经 deepChatGateway 调用深度模型与深度 Prompt 组装、状态快照持久化/重启恢复 |
| [DiagnosisController](../src/main/java/com/aiops/aiopscopilot/controller/DiagnosisController.java) | `POST /api/diagnosis` 提交、`GET /api/diagnosis?limit=` 最近任务、`GET /api/diagnosis/{taskId}` 轮询、`POST /api/diagnosis/{taskId}/feedback` 反馈、`GET /api/diagnosis/feedback/summary` 反馈汇总 |
| [SnapshotCollector](../src/main/java/com/aiops/aiopscopilot/service/SnapshotCollector.java) | 对目标列表（self 永远在列）并行采集、每目标 7 条指标 + self 的 BLOCKED>0 死锁二级诊断；巡检与深度诊断共用，保证快照口径一致 |
| [ObservabilitySourcesService](../src/main/java/com/aiops/aiopscopilot/service/ObservabilitySourcesService.java) | 可选只读观测源摘要（Alertmanager 活跃告警、Loki 错误日志、Tempo 最近链路、发布变更），地址留空禁用，默认缓存 15s，由 `GET /api/dashboard/observability` 暴露 |
| [OpsDashboardService](../src/main/java/com/aiops/aiopscopilot/service/OpsDashboardService.java) | 汇总最近巡检、目标指标/历史、事件与统计，由 `GET /api/dashboard/overview` 暴露给前端实时看板 |

### 6.3 队列、超时与防抖参数

| 参数 | 值 | 理由 |
|------|----|------|
| 队列容量 | 20 | r1 串行且单次数分钟，堆积无意义；满了拒绝 + 审计 `REJECTED\|reason=queue_full`，不阻塞巡检线程 |
| worker 数 | 1（虚拟线程） | Ollama 本身串行推理，多 worker 只会排队争抢；99% 时间阻塞在 HTTP 等待，适合虚拟线程 |
| 推理硬超时 | 15 分钟 | r1 独占 Ollama 实测最长 6.6 分钟；2026-09-17 端到端实测 worker 与每分钟巡检 qwen3 并发争抢 Ollama 串行推理时单任务 530 秒（8.8 分钟），15 分钟覆盖争抢场景且不误杀；超时任务标 FAILED |
| 超时后僵尸宽限 | 20 分钟 | `cancel` 断不掉底层 HTTP：任务超时标 FAILED 后，被放弃的 r1 调用仍占着 Ollama 串行推理（上界 ≈ 读超时 16m × 框架尝试次数 − 任务硬超时 ≈ 17 分钟）。宽限期内 `hasInflightTask()` 继续 true、巡检继续让路，避免 qwen3 与僵尸争抢把"让路"要防的场景原样复现 |
| 同指纹防抖窗口 | 10 分钟 | 有 PENDING/RUNNING 在途、或窗口内已升级过 → 拒绝（`reason=dedup_window_or_inflight`）；**手动触发不受防抖限制，但受自动升级预留槽位限流**（2026-11-13：空闲槽位不足容量的 1/4（至少 1）时手动先拒，`reason=manual_reserved_for_auto`——手动旁路无防抖也无预留时，一个脚本可瞬间填满队列，4.3 升级链路被 queue_full 静默饿死；容量为 1 时预留为 0（`reservedAutoSlots` 上限 capacity-1），手动通道仍可用） |
| 同指纹每小时上限 | 1 次/小时 | 防抖只挡 10 分钟，持续故障仍可能每小时唤醒 6 次 r1；`reason=hourly_cap`，0 表示不限 |
| 自动诊断是否禁止回落本地 | 否（可选开启） | 默认和手动诊断一样走完整降级链：`glm-4.7-flash → glm-4-flash-250414 → 本地 deepseek-r1:8b`，远程全部失败时回落本地；若显式设置 `auto-requires-remote=true`，纯本地环境抑制自动诊断（`reason=remote_model_required`），且远程全失败也不回落本地 |
| 终态任务保留 | 最近 100 条 | 持久化到 `data/aiops-state/diagnosis-tasks.json`，内存与快照双保留，超出按 finishedAt 淘汰最旧 |
| 诊断反馈 | 5 类结论 | `POST /api/diagnosis/{taskId}/feedback` 接受 `correct / false_positive / missed / wrong_root_cause / clear`，落 `data/aiops-state/feedback.json` 并累加 `aiops_diagnosis_feedback_total`；`summary` 返回计数与最近 20 条 |

> 表中"值"均为生产默认值，已全部外部化到 `application.yml` 的 `aiops.diagnosis.*`
> （`queue-capacity` / `dedup-window-minutes` / `max-auto-per-fingerprint-per-hour` /
> `auto-requires-remote` / `worker-timeout-minutes` / `max-finished-tasks` / `zombie-grace-minutes`），
> 可用同名大写环境变量 `AIOPS_DIAGNOSIS_*` 覆盖，无需改代码重新打包。
> 抽成可注入参数而非常量的另一个收益：worker 超时分支可用毫秒级 Duration 单测，不必真等 15 分钟。

重启语义：任务经 `AiopsStatePersistence` 持久化（`incidents.json`、`diagnosis-tasks.json`、`feedback.json`）。启动时 RUNNING 任务标记 FAILED（`instance_restarted`），PENDING 任务重新入队（队列满则标记 `restore_queue_full`），终态任务保留供控制台查询；诊断反馈同步恢复。会话与消息仍在进程内存（重启清空），单实例约束与共享状态存储演进方向见白皮书 5.1(b)。

### 6.4 升级触发规则（4.3）

[OpsScheduler.chooseEscalationTrigger](../src/main/java/com/aiops/aiopscopilot/service/OpsScheduler.java) 是纯静态函数（不碰 LLM 与队列），规则与优先级：

| 优先级 | trigger | 条件 |
|--------|---------|------|
| 1（最高） | `critical_write` | NEW + severity=critical + suggestion 含写操作关键词（重启/回滚/停机/下线/kill/restart/rollback） |
| 2 | `persistent` | ACTIVE 且 firstSeen 距今 ≥ 5 分钟 |
| 3 | `low_confidence` | 快通道 JSON 自报 `confidence=low`（含判 normal 时的漏报复核） |
| 旁路 | `parse_fail` | 正常路径（非降级）连续 2 轮 JSON 解析失败；提交后计数归零，防抖窗口兜底 |

> **ZERO_QPS 例外（2026-12-15）**：指纹以 `;ZERO_QPS;` 结尾的事件**不自动升级任何 trigger**（包括 `critical_write` / `persistent` / `low_confidence`）。空闲/低流量是开发环境常态，r1 的 CPU 推理会反过来压低 QPS、拖慢巡检，形成"零流量→深度诊断→更零流量"的自激循环。真实假死仍以 critical 事件保留，需要时人工 `POST /api/diagnosis`。服务层 `DiagnosisService.submitEscalated` 也会再拦一次，防止未来新增入口绕过 `OpsScheduler`。

一轮内每个目标的判定最多各升级一个 trigger（多目标下两个应用可同时各升一个）。降级路径（Ollama 不可用）不触发升级——r1 同样调不动，排队只会全部 FAILED。

巡检 JSON 契约因此新增可选字段：`"confidence":"high|medium|low"`，老输出缺字段时按 `medium` 处理，向后兼容。快通道通道选择支持 `aiops.inspection.use-remote`（默认 true；设 false 固定本地 qwen3），远程失败默认回落本地（受 `aiops.models.local-fallback-enabled` 控制）。

### 6.5 深度 Prompt 结构

自由文本 Markdown（报告给人读，非 JSON），五个固定部分：根因定位（区分现象与根因）、证据链（逐条指标）、影响面与演化风险、处置建议（只读动作与写操作分开，写操作强制标注【需人工审批】）、置信度与不确定性。快照与快通道结论均标注为不可信数据，延续提示注入防御口径。

### 6.6 审计事件

| 方法 | 输出 |
|------|------|
| `inspectionBlind()` | `巡检\|BLIND\|reason=..\|targets=..`——Prometheus 全不可观测时显式留痕，区别于 `parse_error` 与 `degraded_unknown` |
| `deepDiagnosisSuppressed()` | `深度诊断\|SUPPRESSED\|trigger=..\|fingerprint=..\|reason=..`——盲指标/无证据时的保护性拦截，区别于队列满或防抖拒绝 |
| `deepDiagnosisSubmitted()` | `深度诊断\|SUBMITTED\|taskId=..\|trigger=..\|fingerprint=..` |
| `deepDiagnosisFinished()` | `深度诊断\|END\|...\|result=succeeded/failed\|elapsedMs=..` |
| `deepDiagnosisRejected()` | `深度诊断\|REJECTED\|trigger=..\|fingerprint=..\|reason=dedup_window_or_inflight/hourly_cap/queue_full/manual_reserved_for_auto（仅手动）` |
| `deepDiagnosisSuppressed()` | `深度诊断\|SUPPRESSED\|trigger=..\|fingerprint=..\|reason=metrics_unobservable/zero_qps_no_auto_diagnosis/remote_model_required`（最后一项仅严格远程模式下出现） |

### 6.7 送达渠道的边界

当前为 pull 模式（轮询接口 + 实时看板 `/api/dashboard/overview` + 控制台/审计），**不含** push 推送渠道（飞书/钉钉/邮件/Webhook 均未接入）。外部观测源仅作只读辅助摘要（`/api/dashboard/observability`），不承担阈值告警或自动处置。系统能力边界不变：深度模型只产出分析与建议，写操作仍须人工审批。

### 6.8 测试覆盖

核心测试类的用例数与关键验证维度如下（非穷举；超长验证维度用列表展开，避免表格单元格过长）：

| 测试类 | 用例数 |
|--------|--------|
| [DiagnosisServiceTest](../src/test/java/com/aiops/aiopscopilot/service/diagnosis/DiagnosisServiceTest.java) | 31 |
| [EscalationRuleTest](../src/test/java/com/aiops/aiopscopilot/service/EscalationRuleTest.java) | 18 |
| [OpsSchedulerEscalationWiringTest](../src/test/java/com/aiops/aiopscopilot/service/OpsSchedulerEscalationWiringTest.java) | 18 |
| [SnapshotCollectorTest](../src/test/java/com/aiops/aiopscopilot/service/SnapshotCollectorTest.java) | 8 |
| [DiagnosisControllerTest](../src/test/java/com/aiops/aiopscopilot/controller/DiagnosisControllerTest.java) | 13 |
| [DiagnosisFeedbackServiceTest](../src/test/java/com/aiops/aiopscopilot/service/DiagnosisFeedbackServiceTest.java) | 4 |
| [IncidentStoreTest](../src/test/java/com/aiops/aiopscopilot/service/IncidentStoreTest.java) | 18 |
| [FaultInjectionEvaluationTest](../src/test/java/com/aiops/aiopscopilot/service/FaultInjectionEvaluationTest.java) | 5 |
| [OpsDashboardServiceTest](../src/test/java/com/aiops/aiopscopilot/service/OpsDashboardServiceTest.java) | 6 |
| [MetricsObservabilityTest](../src/test/java/com/aiops/aiopscopilot/service/MetricsObservabilityTest.java) | 6 |
| [ApiTokenAuthFilterTest](../src/test/java/com/aiops/aiopscopilot/common/security/ApiTokenAuthFilterTest.java) | 16 |
| [KnowledgeIngesterTest](../src/test/java/com/aiops/aiopscopilot/service/KnowledgeIngesterTest.java) | 13 |
| [KnowledgeDocumentStoreTest](../src/test/java/com/aiops/aiopscopilot/service/KnowledgeDocumentStoreTest.java) | 3 |
| [KnowledgeTextExtractorTest](../src/test/java/com/aiops/aiopscopilot/service/KnowledgeTextExtractorTest.java) | 4 |
| [OpsSchedulerExtractJsonTest](../src/test/java/com/aiops/aiopscopilot/service/OpsSchedulerExtractJsonTest.java) | 12 |
| [OpsSchedulerStatusNormalizeTest](../src/test/java/com/aiops/aiopscopilot/service/OpsSchedulerStatusNormalizeTest.java) | 21 |
| [OpsSchedulerBlindPreflightTest](../src/test/java/com/aiops/aiopscopilot/service/OpsSchedulerBlindPreflightTest.java) | 1 |
| [OpsSchedulerInspectionPromptTest](../src/test/java/com/aiops/aiopscopilot/service/OpsSchedulerInspectionPromptTest.java) | 3 |
| [PrometheusToolTest](../src/test/java/com/aiops/aiopscopilot/tool/PrometheusToolTest.java) | 17 |
| [PrometheusToolSnapshotTest](../src/test/java/com/aiops/aiopscopilot/tool/PrometheusToolSnapshotTest.java) | 13 |
| [TargetsPropertiesTest](../src/test/java/com/aiops/aiopscopilot/config/TargetsPropertiesTest.java) | 10 |
| [OpsAlertReporterTest](../src/test/java/com/aiops/aiopscopilot/service/OpsAlertReporterTest.java) | 5 |
| [DebugControllerWiringTest](../src/test/java/com/aiops/aiopscopilot/controller/DebugControllerWiringTest.java) | 4 |
| [DebugControllerTest](../src/test/java/com/aiops/aiopscopilot/controller/DebugControllerTest.java) | 1 |
| [GlobalExceptionHandlerTest](../src/test/java/com/aiops/aiopscopilot/common/exception/GlobalExceptionHandlerTest.java) | 14 |
| [GlobalExceptionHandlerHttpStatusTest](../src/test/java/com/aiops/aiopscopilot/common/exception/GlobalExceptionHandlerHttpStatusTest.java)（2026-12-05 新增，MockMvc 锁 HTTP 状态码） | 6 |
| [ApiTokenSecurityConfigTest](../src/test/java/com/aiops/aiopscopilot/common/security/ApiTokenSecurityConfigTest.java) | 4 |
| [RequestLimitsTest](../src/test/java/com/aiops/aiopscopilot/common/web/RequestLimitsTest.java) | 5 |
| [HealthCheckControllerTest](../src/test/java/com/aiops/aiopscopilot/controller/HealthCheckControllerTest.java)（2026-12-01 新增，含远程网关跳过 Ollama 检查与错误摘要脱敏） | 8 |
| [ProdSecurityGuardTest](../src/test/java/com/aiops/aiopscopilot/config/ProdSecurityGuardTest.java)（2026-12-01 新增） | 4 |
| [KnowledgeRetrieverTest](../src/test/java/com/aiops/aiopscopilot/service/KnowledgeRetrieverTest.java)（2026-12-01 补全） | 7 |
| [ChatControllerTest](../src/test/java/com/aiops/aiopscopilot/controller/ChatControllerTest.java) | 13 |
| [ChatServiceTest](../src/test/java/com/aiops/aiopscopilot/service/chat/ChatServiceTest.java) | 21 |
| [DeepChatGatewayTest](../src/test/java/com/aiops/aiopscopilot/service/chat/DeepChatGatewayTest.java) | 11 |
| [ConversationTest](../src/test/java/com/aiops/aiopscopilot/service/chat/ConversationTest.java) | 15 |
| [PromptBudgetTest](../src/test/java/com/aiops/aiopscopilot/service/chat/PromptBudgetTest.java) | 6 |
| [AssetServiceTest](../src/test/java/com/aiops/aiopscopilot/service/chat/AssetServiceTest.java) | 2 |
| [AssistantAvatarStoreTest](../src/test/java/com/aiops/aiopscopilot/service/chat/AssistantAvatarStoreTest.java) | 7 |
| [AvatarBackupServiceTest](../src/test/java/com/aiops/aiopscopilot/service/AvatarBackupServiceTest.java)（头像、知识资料与运行状态目录复制，缺失目录跳过与保留份数） | 3 |
| [NetworkExposureGuardTest](../src/test/java/com/aiops/aiopscopilot/config/NetworkExposureGuardTest.java)（2026-12-05 新增，非回环无 token 拒绝启动） | 4 |
| [RequestParamNamesTest](../src/test/java/com/aiops/aiopscopilot/controller/RequestParamNamesTest.java)（控制器请求参数名显式化） | 2 |
| 单元测试合计（41 个测试类，2026-12-21 实测） | **382** |
| integration 集（`AiopsCopilotApplicationTests` + `VirtualThreadVsThreadPoolBenchmarkTest`） | 2 |

**各测试类关键验证维度**：

- **DiagnosisServiceTest（31 个）**
  - 同指纹 PENDING/RUNNING 在途防抖、窗口内终态防抖与窗口过期放行、不同指纹放行；`recentTasks` 倒序/limit 钳制
  - 队列满时自动与手动任务均被拒绝；不可观测快照自动升级被抑制
  - **手动提交限流（2026-11-13）**：手动最多占用 容量 − 预留（1/4、至少 1，但不超过 capacity-1）个槽位，自动升级在预留槽位上照常入队；容量 1 时预留为 0，保证手动入口仍可用
  - **远程优先与本地兜底**：`auto-requires-remote=true` 且只有本地模型时抑制自动升级；远程全部失败时自动升级回落本地；纯本地环境下手动提交仍可用
  - **ZERO_QPS 例外与每小时上限**：`zeroQpsFingerprintIsNeverAutoDiagnosed`；同指纹每小时第 2 次自动升级被 `hourly_cap` 拒绝
  - 15 分钟硬超时按注入阈值快速 FAILED 且 error 标明硬超时；`cancel(true)` 中断挂死调用后 worker 继续消费
  - **Error 级兜底与簿记隔离**：从 process 的 catch(Exception) 之外逃逸的 Error（快照序列化 OOM）→ workerLoop Throwable 兜底收敛 FAILED（worker_error）并继续消费——模型调用路径的 Error 会被 Future 包装成 ExecutionException 走正常 FAILED，兜底只拦真正的逸出；终态后的簿记异常不覆盖成功报告且 worker 存活；硬超时后僵尸宽限期内 `hasInflightTask()` 继续 true、宽限期外恢复
  - 手动提交绕防抖；终态淘汰到上限且不误删在途任务；start/stop 生命周期
  - 成功流转 SUCCEEDED 时 prompt 含五段要素、不可信数据声明、人工审批声明
  - 模型异常流转 FAILED 后 worker 继续消费下一条；get 查询

- **EscalationRuleTest（18 个）**
  - 优先级与边界：critical+写建议→`critical_write`（最高）；持续 5 分钟整（>=）→`persistent`，4 分 59 秒不升级
  - 否定词修饰不算写建议（"无需重启""不建议重启或回滚"），且跨小句不传染（"不要慌，建议重启"仍算）
  - NEW 旧 firstSeen 不走 persistent；ACTIVE critical 写建议超时落到 persistent；critical_write 优先级压过 low
  - severity 大小写不敏感；中英文写关键词与空串
  - low→`low_confidence`；persistent 优先级高于 low；medium/HIGH 不误触发

- **OpsSchedulerEscalationWiringTest（18 个）**
  - 反射调 `handleInspectionResult`/`handleDegraded`：首轮失败不升级、连续 2 轮失败恰好一次 `parse_fail` 且 note 带原始输出
  - 升级后计数归零、成功轮重置计数、原始输出截断 1000 字符
  - 降级路径永不升级（`parse_fail` 与 critical+写建议两条路径都验）
  - **跨路径 QPS 归零统一（2026-11-13）**：降级轮 QPS=0（计数 1）→ AI 轮查询失败 qps=-1 → 降级轮 QPS=0 仍是 warning，残留计数不再跳级 critical 假死
  - 连续 3 轮降级 → `LLM_UNAVAILABLE` 告警 report 一次、后续降级走心跳、降级 normal 轮不 RESOLVED
  - critical 写建议 → `CRITICAL_WRITE` 指纹含 `BLOCKED=2`；normal+low→`LOW_CONFIDENCE`；缺 confidence 默认 medium 不升级
  - 同指纹第二轮走心跳不升级
  - 多目标（2026-11-08）：双目标逐目标路由（APP 前缀指纹隔离）、同异常双目标两条独立指纹、幻觉目标名跳过、旧单对象契约在多目标快照下拒绝
  - **裸数组输出兼容（2026-11-13 实测发现）**：qwen3 偶发省略 `{"targets":...}` 外壳直接输出判定数组——解析层接受，照常进状态机
  - 让路：降级路径的 critical+写建议与 parse_fail 均不升级（r1 调不动）

- **SnapshotCollectorTest（8 个）**：self 兜底在列/不重复、self BLOCKED>0 挂死锁诊断、多目标采集顺序、业务目标不触发 ThreadMXBean（硬边界）、单目标失败隔离、未知语义键 fail-fast、Error 级采集失败降级为 error 块而非 null 目标块（2026-11-13）
- **DiagnosisControllerTest（13 个）**：POST 成功 200 返回 PENDING 视图、空白 message 归一化 null、非空白 trim、队列满 503、最近任务列表保序与 limit/空列表（`GET /api/diagnosis?limit=`）、GET 存在返回终态视图、不存在 404、FAILED 视图带 error；诊断反馈接口（`POST /{taskId}/feedback` 与 `GET /feedback/summary`）覆盖任务不存在 404、反馈服务缺失 503、note trim 与返回映射、汇总服务缺失时的空结果回退及委托。
- **DiagnosisFeedbackServiceTest（4 个）**：非法反馈结论拒绝为 400 且不持久化、合法结论 trim note 后写持久化与指标、汇总覆盖五类结论计数且 recent 截断至 20 条、挂载持久化时加载已有反馈并在新增后写回。
- **ApiTokenAuthFilterTest（16 个）**：MockHttpServletRequest 纯单测——无凭据/错 token→401 且不放行；401 响应显式带 `WWW-Authenticate: Bearer`（2026-12-08）；Bearer（scheme 大小写不敏感、值首尾空白容忍）、X-API-Key、`?token=`（仅 2 类 SSE 路径放行：固定端点 `/api/chat/assets/stream` + `/api/chat/conversations/{id}/stream` 前缀，普通端点拒绝）三种方式；空 Bearer 值→401；**context-path 部署按 servletPath 匹配 SSE 白名单（2026-11-13）**、未设 servletPath 时回退 requestURI、带前缀的非 SSE 路径照样 401
- **KnowledgeIngesterTest（13 个）**：标题提取纯函数（标准标题提取并剥离正文、无标题兜底文件名、文首空行跳过、英文冒号与 trim、单/双引号标题拒绝、空内容兜底）；ingest 原子更新接线（mock VectorStore + 真实语料）：先 add 再按 `indexGeneration != 本代` 清理旧代次（InOrder 校验，不再按 source/scope 清空）、切片继承标题 source/scope/代次、标题不入正文、用户自建资料按所选 scope 一并摄入、add 失败只清本代半成品且不删旧代次（清理失败挂 suppressed）、历史无代次片段经原生客户端 `metadata["indexGeneration"] is null` 限定知识域查主键并删除、连续两次 ingest 代次不同；存储/提取器另有 KnowledgeDocumentStoreTest（3 个：增删查持久化、损坏文件不覆盖原文、非法标题/重复标题校验）与 KnowledgeTextExtractorTest（4 个：TXT/Markdown、PDF 文本层、DOCX、拒绝不支持扩展名与伪造 PDF）
- **OpsSchedulerExtractJsonTest（12 个）**：反射测 `extractJson`——纯 JSON 透传、```json/```围栏剥离、只有开头围栏、**无换行围栏（```json{...}```，2026-11-13）/无语言标记/无换行+空白组合**、`</think>` 残留剥离、思考段+围栏组合、null→空串、散文原样返回（不做花括号扫描）、围栏后空白 trim
- **GlobalExceptionHandlerTest（14 个）+ GlobalExceptionHandlerHttpStatusTest（6 个，2026-12-05 新增、2026-12-01 补全）**：405/406/415 与坏 JSON 请求体 400 各自返回正确业务码，不再落入 500 兜底；**参数字节非 UTF-8（如 GBK 表单）→ 400**（2026-11-14，实测发现该场景曾误报 500"系统内部错误"）；**客户端断开（SSE 中断）静默完成不回写**（2026-11-14 断连实测：此前落 500 兜底产生 ERROR + handler 二次失败双重噪音）；2026-12-01 补全——BusinessException 透传、413 上传超限文案、缺参/类型不匹配 400、静态资源 404、@Valid 校验失败 400、500 兜底不泄露异常细节；2026-12-05 新增 MockMvc 层测试，锁死 `@ResponseStatus` 对应的 HTTP 状态码（此前直接调用 handler 只验证 body.code，注解删掉也不会红）
- **ApiTokenSecurityConfigTest（4 个，2026-11-13 新增）**：TokenConfigured 条件直读 Environment——未配置/纯空白 token 不装配、含单引号的 SpEL 炸弹 token 正常装配、正常 token 装配
- **RequestLimitsTest（5 个，2026-11-13 新增）**：checkMessage 消息长度边界（纯单测）——null/空串放行、恰好等于上限放行、超一个字符拒绝（400 业务码含上限值）；**violationMessage 非抛校验（2026-11-14，SSE 端点专用）**——可接受输入返回 null、超限返回与 checkMessage 同文错误文案；运行时 GET query 会先被 Tomcat 的 8KB header 上限拦截，应用层这道边界只能经 POST form body 触达，故以单测钉死而不依赖容器配置
- **PrometheusToolTest（17 个）**：QPS 减法（正常/基线大于总量钳零/总量缺失哨兵/基线缺失按 0）、`resolvePromql`（默认模板替换 application、覆盖优先且支持占位符、无占位符原样用）、JVM 默认档覆盖除 qpsLast1m 外的全部语义键；反射测 `parseValue`——小数/整数/科学计数法正常解析，NaN（大小写）/空串/脏字符串/null 统一 -1 哨兵（全系统"查询失败"契约）
- **TargetsPropertiesTest（10 个）**：self 自动在列且不重复、重名/重复 application/指纹分隔符/破坏 PromQL 的字符/空白字段拒绝、**用户目标 name 与自动补位 self 重名时 fail-fast（2026-12-01）**、自定义目标保留、metrics 防御性不可变拷贝
- **OpsAlertReporterTest（5 个）**：normal 摘要逐目标列出关键指标（多目标带分隔、单目标无分隔）、缺 targets 块退化为空、error 块透传、root locale 下 null/异常原始输出不炸
- **OpsSchedulerStatusNormalizeTest（21 个，2026-11-13 新增）**：status 白名单归一化（三值白名单 normal/warning/critical，unknown 与大小写/空白、中文同义词及契约外取值统一归为"判不了"）；路由层——契约外 status 与缺失 status 均不报 ERROR 告警、不建事件、不污染状态机；对照组（normal 仍静默、critical 仍照常告警）；"判不了"的目标其存量事件不被误归档（没判出来 ≠ 已恢复）；**判不了但硬信号命中仍由 AI 漏报兜底接住**（BLOCKED>0 → critical、CPU>90% → warning 两条都验；"没说话"不能让死锁漏报一整轮）；全部目标判不了（含兜底未命中）走 parse_error 通道（连续 2 轮升级深度诊断）；部分目标判不了时轮级状态取 unknown；**AI 路径空闲基线门控（2026-11-14）**——AI 判 warning 但从未观测到流量且指纹纯 ZERO_QPS 时降为 normal（不报、不建事件，实测空闲环境曾 9 分钟才自愈），对照组：观测过流量后归零照常告警（防"空闲误报"修复引入"假死漏报"）；门控压下的 warning+low 不唤醒深度诊断（防空闲环境按防抖周期反复唤醒 r1）；**可观测性闸门（2026-12-01）**——指标全 -1 或 error 块时强制 unknown，3 轮 normal 也不得归档存量事件
- **DebugControllerWiringTest（4 个，2026-11-13 新增）**：ApplicationContextRunner 验证 `@Profile("dev")` + `@ConditionalOnProperty(aiops.debug.enabled)` 双重门控的四种组合——dev+开启装配（演练形态）、dev 未开启不装配（默认安全形态）、prod 误开仍不装配、无 profile 误开仍不装配
- **DebugControllerTest（1 个，2026-11-13 新增）**：直接 new 不起 Spring 容器，与 WiringTest 互补（后者锁装配门控，本类锁端点行为）——cpu-spike 入参钳制（seconds 超上限钳到 60）与代数终止（reset 递增 generation 让自旋线程退出，测试 JVM 不留后台自旋线程）；deadlock/slow-request 按设计留作演练手册的人工验证项，不进秒级单测集
- **2026-12-01 新增/补全的测试类**：
  - **HealthCheckControllerTest（8 个，新增）**：JDK 内置 HttpServer 模拟依赖（与 PrometheusToolSnapshotTest 同手法）——远程网关可用时不检查本地 Ollama 直接 UP、模型全在位（含 `:latest` 后缀变体）→ UP、模型缺失 → WARN 且列出缺失清单、/api/tags 非法 JSON → 按全不在位 WARN 而非 500、依赖连接拒绝 → DOWN 不拖垮整个 /check；错误摘要隐藏 URL/主机名、优先使用根因消息、null 消息回退类名并在 200 字截断
  - **ProdSecurityGuardTest（4 个，新增）**：prod 唯一启动期安全防线的 fail-fast 契约——空白 token 拒绝启动、Milvus 出厂默认密码/空白密码拒绝启动、合法配置正常通过
  - **KnowledgeRetrieverTest（7 个）**：原仅上下文硬上限一条；补全——无候选 → null + miss 指标（"未找到"契约）、候选文本全空白等同未命中（不拿空上下文调模型）、命中路径来源去重保序（空白候选不产生来源）与 chunks 指标口径（记实际入上下文片段数而非候选数）、ragUserPrompt 格式契约
  - **PrometheusToolSnapshotTest（13 个，2026-11-13 新增）**：用 JDK 内置 HttpServer 起假 Prometheus（不引新依赖、不需真实基础设施）——默认档 7 条语义键全部回填且 QPS = 总速率 − actuator 基线、每条查询带 application 标签过滤、URL 编码路径未退化（服务端解出的 PromQL 原文含双引号标签值）、显式留空语义记 -1 哨兵且不发查询（qpsLast1m 留空时只发 6 条默认语义、减法子查询一并跳过）、自定义 QPS 走单查询跳过减法、8 条查询并行（注入固定延迟后以墙钟断言钉死，改回串行会立刻红）、**跨实例聚合形态**——CPU/BLOCKED 外层 max、堆分代 max by (id)、actuator 基线 sum(rate(...))、**被动模式查询缓存**——TTL 内重复查询只发一次 HTTP、过期重发且不同 PromQL 互相独立、TTL 从查询完成后起算、容量上限淘汰旧条目而非整体清空
- **其余单测**：OpsDashboardServiceTest（6 个：看板巡检初始 PENDING、指标历史与事件汇总、缺失目标状态 unknown、inspecting 生命周期、历史条数上限、事件排序只读）、DeepChatGatewayTest（11 个：流式首 token 前逐级降级、已输出后不切后端、call 远程→远程→本地、禁用本地兜底等）、MetricsObservabilityTest（6 个：error/空指标块与 -1 哨兵可观测性闸门）、OpsSchedulerInspectionPromptTest（3 个：系统契约/动态快照分离与 90s 代码/config 一致）、OpsSchedulerBlindPreflightTest（1 个）、AssetServiceTest（2 个）等，覆盖实时看板聚合、远程优先降级网关、指标可观测性、巡检提示词稳定性与资产事件。
- **RequestParamNamesTest（2 个）**：反射检查 Diagnosis/Debug 控制器所有 `@RequestParam`/`@PathVariable` 显式声明 name，防止缺 `-parameters` 时 `?message= / ?mb= / ?seconds=` 静默绑定失败。
- **integration 集（2 个，`gradle integrationTest` 触发）**：AiopsCopilotApplicationTests 1（Spring 装配冒烟，**需 Milvus 可达**：客户端 bean 创建即建 gRPC 连接）+ VirtualThreadVsThreadPoolBenchmarkTest 1（虚拟线程演示基准——墙钟断言在负载下偶发红，不进秒级单测集）

> 合计 **382** 个单测（41 个测试类，2026-12-21 `test` 全量全绿）；另 2 个集成用例（`gradle integrationTest` 触发，需本地 Milvus/Ollama 基础设施）；前端 30 个单测（`node --test src/test/frontend/*.test.mjs`）。单测集全部不起容器（反射/动态代理伪 ChatClient/Mockito/真实 record 夹具四种手法），均不依赖外部服务；集成集含需 Milvus 的装配冒烟与不依赖基础设施的演示基准。单测集由 [.github/workflows/ci.yml](../.github/workflows/ci.yml) 在 push/PR 时自动执行；集成集按分层设计不进 CI，见 build.gradle 注释。

