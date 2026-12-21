# aiops-copilot：给 Spring Boot 应用配一个“AI 值班运维工程师”

> 产品界面名：**AIOps Copilot · 智能运维工作台**。知识库问答、自由对话、运维问答与智能客服四种模式共用同一个会话入口，支持为每种模式单独设置助手头像。

每 60 秒主动拉取 Prometheus 核心指标喂给快通道大模型（默认智谱 glm-4.7-flash → glm-4-flash-250414，本地 qwen3:8b / deepseek-r1:8b 兜底），输出“状态 / 根因 / 建议”结构化诊断；
同一故障经事件状态机去重，只打扰人一次；复杂故障自动升级给深度模型做异步深度诊断；
另有 `/api/chat` 会话型入口（自由对话 / RAG / 运维问答 / 智能客服四模式，支持分模式助手头像）、
RAG 知识库问答与 Function Calling 交互排障能力。

**能力边界（先建立正确预期）**：

- 是“自治诊断”，不是“自愈”——系统只输出诊断与建议，重启/回滚等写操作必须人工执行；
- 事件库、深度诊断任务与反馈记录落本地 JSON 快照（`data/aiops-state/`，重启可恢复；诊断中任务重启标记失败，排队任务重入队）；会话与消息仍在进程内存。单用户展示项目仍按**单实例部署**设计；多实例部署前需引入共享状态存储（如 PostgreSQL/Redis）与主节点租约。

## 架构一图

```text
Prometheus ──抓取── /actuator/prometheus（自指监控：AI 能查到自己报过几次告警）
     ▲ 查询 API（每条查询带 application 标签过滤）
     │
SnapshotCollector（每 60s：对目标列表并行采集 7 条核心指标/目标；self 的
                   BLOCKED>0 时 ThreadMXBean 死锁二级诊断；self 永远在列）
     ▼
OpsScheduler ── 快通道 LLM：默认远程 glm-4.7-flash → glm-4-flash-250414 → 本地 qwen3:8b（默认 90s 超时）── 严格 JSON：逐目标 status/rootCause/suggestion
     ├─ LLM 超时/挂掉 → 硬阈值降级兜底（连续 3 轮 → 显式 LLM_UNAVAILABLE 告警）
     ├─ 深度诊断运行 → 主动让路（跳过 LLM 走兜底，不计时失效）
     ├─ normal → 该目标事件连续 3 轮 normal 自动 RESOLVED 归档
     └─ warning/critical → IncidentStore 状态机（NEW 全量报告 / ACTIVE 心跳 / RESOLVED）
             └─ 命中升级规则 → DiagnosisService 有界队列 → 深度通道：默认远程 glm-4.7-flash(thinking) → glm-4-flash-250414 → 本地 deepseek-r1:8b（15min 硬超时）

旁路：POST /api/chat/conversations（会话：自由对话 / RAG / 运维问答 / 智能客服，消息走 `POST /api/chat/conversations/{id}/messages`）· POST /api/ai/ingest（Ollama bge-m3 向量化 + Milvus 摄入）· POST /api/diagnosis（人工触发）
```

**多目标**：巡检默认只监控自己；要纳管其它应用，两步接入（Prometheus 抓到哪就能看到哪，语言无关——非 JVM 目标经指标映射接入）：

```yaml
# ① docker/prometheus.yml：为目标加抓取任务
scrape_configs:
  - job_name: 'order-service'
    static_configs:
      - targets: ['host.docker.internal:8081']

# ② 应用 application.yml：把目标加入巡检列表
aiops:
  targets:
    list:
      - name: 订单服务
        application: order-service   # 目标应用需配置 management.metrics.tags.application=<同值>
      - name: 支付网关                # 非 JVM 目标：metrics 覆盖映射接入（配什么 PromQL 得什么值）
        application: payment-gateway
        metrics:
          qpsLast1m: 'sum(rate(http_server_requests_seconds_count{application="pay"}[1m]))'
```

纳管前提：目标应用需暴露 Prometheus 指标端点（Spring Boot 加 actuator + micrometer 即可；非 JVM 用 exporter/javaagent），并配置同名 `application` 标签。

## 快速开始

前置：JDK 21、Docker Desktop、Ollama。

```powershell
# 1. 起 Milvus 栈（milvus + etcd + minio + attu 共 4 个容器）
docker compose -f docker/milvus-standalone-docker-compose.yml up -d
#    Prometheus 不在该 compose 内：可用仓库自带配置起独立容器（默认 http://localhost:9090；
#    加入 compose 的 milvus 网络以解析 prometheus.yml 中的 standalone:9091）
docker run -d --name aiops-prometheus -p 9090:9090 --network milvus `
  --add-host=host.docker.internal:host-gateway `
  -v "${PWD}/docker/prometheus.yml:/etc/prometheus/prometheus.yml" `
  prom/prometheus:v3.13.3
#    也可执行幂等脚本确保容器存在、restart=unless-stopped 且健康就绪：
python scripts/ensure_prometheus_restart.py

# 2. 拉三个本地兜底模型（未配置智谱 Key 或远程不可用时使用）
ollama pull qwen3:8b ; ollama pull deepseek-r1:8b ; ollama pull bge-m3
#    可选：复制 config/application-local.yml.example 为 config/application-local.yml 并填 aiops.models.zhipu.api-key
#    启用远程优先；未配置时自动走纯本地 Ollama。
# 3. 启动应用（默认 dev profile；Milvus 与 Ollama 必须先就位——Milvus 客户端 bean 创建即建 gRPC 连接，RAG 检索还要先过 bge-m3 向量化）
./gradlew bootRun              # Windows: .\gradlew.bat bootRun
# 4. 首次灌知识库
curl -X POST http://localhost:8080/api/ai/ingest
# 5. 一键自检（模型运行态：远程优先，或 Ollama 三模型 / Milvus / Prometheus / 巡检 / 队列 / JVM / 磁盘）
curl http://localhost:8080/api/health/check
```

> **Windows 控制台中文日志乱码？** 不是应用 bug。JDK 18+ 起 JVM 默认以 UTF-8 输出（JEP 400），
> 而中文 Windows 的 cmd / PowerShell 5 默认代码页是 936（GBK），会把 UTF-8 字节按 GBK 解释成乱码。
> 任选其一解决：① 改用 Windows Terminal / VS Code / IDEA 内置终端（默认 UTF-8，推荐）；
> ② 当前窗口执行 `chcp 65001`，PowerShell 5 再补 `[Console]::OutputEncoding=[Text.Encoding]::UTF8`；
> ③ 让日志跟随终端编码：启动前设 `LOGGING_CHARSET_CONSOLE=GBK`（PowerShell 用 `$env:LOGGING_CHARSET_CONSOLE='GBK'`）。
> 审计日志文件固定 UTF-8，不受该开关影响（文件需与 Docker / CI 保持一致）。

## 测试

```powershell
./gradlew test              # 382 个单元测试，零基础设施依赖（CI 自动执行：.github/workflows/ci.yml）
./gradlew integrationTest   # 2 个集成测试：Spring 装配冒烟（需 Milvus 在线）+ 虚拟线程演示基准
node --test src/test/frontend/*.test.mjs   # 30 个前端单测（Node 22 内置 test runner，无 npm 依赖）
```

测试分层见 [build.gradle](build.gradle)：`test` 排除 `@Tag("integration")`，干净 CI 不会因缺 Milvus 而红。

## 运维脚本

| 脚本 | 用途 |
|---|---|
| [scripts/run_mobile.py](scripts/run_mobile.py) | 以 `pythonw` 后台启动应用（含手机/局域网访问所需配置），见下文“手机实测标准方式” |
| [scripts/stop_mobile.py](scripts/stop_mobile.py) | 停止由 `run_mobile.py` 启动的应用进程 |
| [scripts/ensure_prometheus_restart.py](scripts/ensure_prometheus_restart.py) | 幂等确保本地 Prometheus 容器存在、重启策略为 `unless-stopped` 且健康就绪 |
| [scripts/milvus_health_check.py](scripts/milvus_health_check.py) | 检查 Milvus 各 collection 加载状态并对 `NotLoaded` 自动补加载（需 `pymilvus`） |
| [scripts/milvus_drop_collection.py](scripts/milvus_drop_collection.py) | 切换 embedding 模型导致向量维度变化时删除 `aiops_knowledge` collection（默认仅演练，带 `--yes` 才物理删除，需 `pymilvus`） |

## 文档地图

| 文档 | 内容 |
|---|---|
| [docs/aiops-copilot-whitepaper.md](docs/aiops-copilot-whitepaper.md) | 顶层设计：五层架构、双模型路由、评估体系、演进路线 |
| [docs/aiops-reliability-design.md](docs/aiops-reliability-design.md) | 事件状态机、降级兜底、异步深度诊断的详细设计 |
| [docs/aiops-fault-injection-eval.md](docs/aiops-fault-injection-eval.md) | 故障注入评估手册：5 类注入端点 + 用例表 + 度量口径 |
| [docs/aiops-ops-agent-prometheus-tool.md](docs/aiops-ops-agent-prometheus-tool.md) | PrometheusTool 双路径（被动 @Tool / 主动预拉）设计说明 |

## 常用端点

| 端点 | 说明 |
|---|---|
| `POST /api/ai/ingest` | 重新整理知识库：内置资料与用户自建资料统一切片并写入 Milvus（首次部署或增删资料后执行） |
| `/api/ai/knowledge/documents` | 知识资料管理：`GET` 列表、`POST` 添加文字资料、`POST /upload` 上传 PDF / Word / TXT / Markdown（单文件不超过 10MB，PDF 最多 80 页、TXT/Markdown 不超过 2MB）、`DELETE /{id}` 删除；最多 50 份、单份正文 10 万字、总计 50 万字；增删后需调用 `/api/ai/ingest` 才会更新向量 |
| `/api/chat/**` | 会话型入口：自由对话 / RAG / 运维问答 / 智能客服四模式（运维问答走模型自主工具调用；智能客服固定快通道，仅检索客服知识域 `scope=cs`，不会召回员工制度/内部机密；未命中直接转人工建议、不调用模型）。支持会话与消息 CRUD、停止 / 重新生成 / 截断 / 恢复、会话内切换快/深通道，以及四种模式独立的助手头像（`GET /api/chat/assistant/avatars/meta`、`GET/POST/DELETE /api/chat/assistant/avatars/{rag\|chat\|ops\|cs}`）。会话 SSE 流 `/api/chat/conversations/{id}/stream` 与资产 SSE 流 `/api/chat/assets/stream` 支持 `?token=` 鉴权 |
| `POST /api/diagnosis` | 手动提交深度诊断；`GET /api/diagnosis?limit=` 最近任务列表；`GET /api/diagnosis/{taskId}` 轮询结果 |
| `POST /api/diagnosis/{taskId}/feedback` | 提交诊断结果反馈：`correct / false_positive / missed / wrong_root_cause / clear` |
| `GET /api/diagnosis/feedback/summary` | 诊断反馈汇总与最近反馈列表 |
| `GET /api/dashboard/overview` | 实时看板数据：最近一轮巡检、统计、目标指标与历史、事件列表（供前端首页看板） |
| `GET /api/dashboard/observability` | 外部观测源只读摘要（Alertmanager 活跃告警、Loki 最近错误日志、Tempo 最近链路、可选发布变更清单；地址留空即禁用） |
| `POST /api/admin/backup` | 手动触发本地数据备份：助手头像 + 用户自建知识资料 + AIOps 运行状态（需 token） |
| `GET /api/health/check` | 依赖与运行状态自检：Ollama/远程模型、Milvus、Prometheus、巡检、aiRuntime、诊断队列、可选观测源、JVM 与磁盘 |
| `GET /api/debug/*` | 故障注入夹具与运行时自检（`/vthread` 确认 Tomcat 请求线程已虚拟化），dev profile + `AIOPS_DEBUG_ENABLED=true` 双重门控，默认关；生产 404。用例见评估手册 |

## 生产部署要点

- 环境变量：`SPRING_PROFILES_ACTIVE=prod`、`AIOPS_API_TOKEN`（必填）、`MILVUS_PASSWORD`（不得为空或出厂默认
  `milvus`）——缺失、为空或为默认值时 **拒绝启动**（`ProdSecurityGuard` fail-fast 自检）；评估演练才需要
  `AIOPS_DEBUG_ENABLED=true`（故障注入端点默认关）。全部可调参数见
  [application.yml](src/main/resources/application.yml) 注释；完整环境变量模板见 [.env.example](.env.example)；
- 状态持久化目录：`AIOPS_STATE_DIR`（默认 `data/aiops-state`），保存事件、诊断任务与反馈快照；
- API 鉴权：配置 `AIOPS_API_TOKEN` 后 `/api/**` 需 `Authorization: Bearer` 或 `X-API-Key`；401 响应显式带 `WWW-Authenticate: Bearer`（RFC 7235），便于标准 HTTP 客户端/网关识别；
- 单实例约束：单用户展示分支不做分布式锁与主节点选举，横向扩容前需引入共享状态存储（如 PostgreSQL/Redis）与主节点租约；
- 镜像构建：仓库根目录 `Dockerfile`（多阶段构建，非 root 运行，`docker/volumes/` 与日志不入镜像）。

### 可调参数速查（节选，完整注释见 `application.yml`）

| 配置键 | 默认值 | 环境变量 |
|---|---|---|
| `aiops.models.local-fallback-enabled` | `true` | `AIOPS_MODELS_LOCAL_FALLBACK_ENABLED` |
| `aiops.models.zhipu.timeout` | `5m` | —（`config/application-local.yml`） |
| `aiops.inspection.use-remote` | `true` | `AIOPS_INSPECTION_USE_REMOTE` |
| `aiops.inspection.llm-timeout-seconds` | `90` | `AIOPS_INSPECTION_LLM_TIMEOUT_SECONDS` |
| `aiops.inspection.interactive-yield-seconds` | `120` | `AIOPS_INSPECTION_INTERACTIVE_YIELD_SECONDS` |
| `aiops.chat.fast-timeout-seconds` | `180` | `AIOPS_CHAT_FAST_TIMEOUT_SECONDS` |
| `aiops.chat.deep-timeout-seconds` | `600` | `AIOPS_CHAT_DEEP_TIMEOUT_SECONDS` |
| `aiops.chat.avatar-dir` | `data/assistant-avatars` | `AIOPS_AVATAR_DIR` |
| `aiops.backup.enabled` | `true` | `AIOPS_BACKUP_ENABLED` |
| `aiops.backup.dir` | `data/backups` | `AIOPS_BACKUP_DIR` |
| `aiops.backup.retain` | `7` | `AIOPS_BACKUP_RETAIN` |
| `aiops.backup.cron` | `0 17 3 * * *` | `AIOPS_BACKUP_CRON` |
| `aiops.state-dir` | `data/aiops-state` | `AIOPS_STATE_DIR` |
| `aiops.knowledge.dir` | `data/knowledge-docs` | `AIOPS_KNOWLEDGE_DIR` |
| `aiops.diagnosis.queue-capacity` | `20` | `AIOPS_DIAGNOSIS_QUEUE_CAPACITY` |
| `aiops.diagnosis.dedup-window-minutes` | `10` | `AIOPS_DIAGNOSIS_DEDUP_WINDOW_MINUTES` |
| `aiops.diagnosis.max-auto-per-fingerprint-per-hour` | `1` | `AIOPS_DIAGNOSIS_MAX_AUTO_PER_FINGERPRINT_PER_HOUR` |
| `aiops.diagnosis.auto-requires-remote` | `false` | `AIOPS_DIAGNOSIS_AUTO_REQUIRES_REMOTE` |
| `aiops.diagnosis.worker-timeout-minutes` | `15` | `AIOPS_DIAGNOSIS_WORKER_TIMEOUT_MINUTES` |
| `aiops.diagnosis.max-finished-tasks` | `100` | `AIOPS_DIAGNOSIS_MAX_FINISHED_TASKS` |
| `aiops.diagnosis.zombie-grace-minutes` | `20` | `AIOPS_DIAGNOSIS_ZOMBIE_GRACE_MINUTES` |
| `aiops.observability.alertmanager-url` | 空（禁用） | `AIOPS_OBSERVABILITY_ALERTMANAGER_URL` |
| `aiops.observability.loki-url` | 空（禁用） | `AIOPS_OBSERVABILITY_LOKI_URL` |
| `aiops.observability.tempo-url` | 空（禁用） | `AIOPS_OBSERVABILITY_TEMPO_URL` |
| `aiops.observability.changes-url` | 空（禁用） | `AIOPS_OBSERVABILITY_CHANGES_URL` |
| `aiops.observability.cache-seconds` | `15` | `AIOPS_OBSERVABILITY_CACHE_SECONDS` |
| `server.address` | `127.0.0.1` | `SERVER_ADDRESS` |
| `aiops.security.allow-lan-without-token` | `false` | `AIOPS_ALLOW_LAN_WITHOUT_TOKEN` |
| `spring.servlet.multipart.max-file-size` | `13MB` | — |
| `spring.servlet.multipart.max-request-size` | `16MB` | — |
| `management.endpoints.web.exposure.include` | `health,info,prometheus` | — |
| `spring.web.resources.cache.cachecontrol.no-cache` | `true` | — |

**运行时数据**：会话与消息保存在进程内存（重启后清空，前端自动回新对话）；事件、深度诊断任务与诊断反馈持久化在 `data/aiops-state/`（`incidents.json`、`diagnosis-tasks.json`、`feedback.json`，临时文件 + 原子重命名写回）；用户自建知识资料保存在 `data/knowledge-docs/documents.json`（同样原子写回，是本地唯一副本，已纳入备份）；四种工作模式的助手头像按 `assistant-<mode>.png` 存于 `data/assistant-avatars/`，统一按无损 PNG 保存：居中裁成 1:1、最大 256px，带内容哈希版本、ETag 与增删改审计。告警输出仅写本地日志与审计日志，不接入外部推送渠道。

**备份**：默认每天 03:17 把助手头像（`data/assistant-avatars`）、用户自建知识资料（`data/knowledge-docs`）与 AIOps 运行状态（`data/aiops-state`）备份到 `data/backups/backup-<时间戳>/` 下同名子目录（`assistant-avatars/`、`knowledge-docs/`、`aiops-state/`；源目录不存在则跳过），保留最近 7 份；可手动 `POST /api/admin/backup` 触发（需 token）。`AIOPS_BACKUP_ENABLED=false` 可关定时，`AIOPS_BACKUP_CRON` 改 cron，`AIOPS_BACKUP_DIR` / `AIOPS_BACKUP_RETAIN` 改目录与份数。恢复时停应用，把备份里的 `assistant-avatars`、`knowledge-docs`、`aiops-state` 三个目录分别复制回 `data/assistant-avatars`、`data/knowledge-docs`、`data/aiops-state` 即可（若自定义过 `AIOPS_AVATAR_DIR` / `AIOPS_KNOWLEDGE_DIR` / `AIOPS_STATE_DIR`，复制回对应目录）；知识资料恢复后调用一次 `POST /api/ai/ingest` 与向量库对齐。

**网络与鉴权**：`server.address` 默认 `127.0.0.1`，本机零配置即可用；手机/局域网访问必须设 `SERVER_ADDRESS=0.0.0.0`，且必须同时设 `AIOPS_API_TOKEN`，否则 `NetworkExposureGuard` 会在启动完成时拒绝运行（受信任局域网临时调试可显式设 `AIOPS_ALLOW_LAN_WITHOUT_TOKEN=true`）。生产务必 `SPRING_PROFILES_ACTIVE=prod` + 强 token + 非默认 Milvus 密码，`ProdSecurityGuard` 会 fail-fast。

**手机实测标准方式**：不要手动拼环境变量，直接用 Python 标准库启动器（Windows / Linux / macOS 通用）：

```powershell
python scripts\run_mobile.py
```

```bash
python3 scripts/run_mobile.py
```

脚本会在 JAR 缺失或比 `src/main` 旧时自动 `bootJar`（改完前端直接重启即可，不会沿用旧包）、生成/复用 `data/.mobile-token`（被 `.gitignore` 忽略）、自动探测当前网卡 IP、打印手机地址与 token，并以 `application-lan.yml` profile 启动（缺 token 直接启动失败）。在手机浏览器打开打印的地址，应用「系统设置 → 访问令牌」填入打印的 token 即可。换 WiFi / 热点后重新运行脚本会打印新 IP。

停止：另开一个终端执行对应的停止脚本（Windows / Linux / macOS 通用）：

```powershell
python scripts\stop_mobile.py
```

```bash
python3 scripts/stop_mobile.py
```

`run_mobile.py` 会把 Java 子进程 PID 写入 `data/.mobile.pid`；`stop_mobile.py` 优先按 PID 停止，PID 文件失效时回退扫描命令行，只结束「本项目 JAR + lan profile」的 Java 进程，不会误杀 Gradle daemon 或 IDE。要回到仅本机模式，直接普通 `java -jar ...` 启动即可。
