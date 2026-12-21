# 多阶段构建：构建阶段用 JDK 21，运行阶段只需 JRE 21，镜像体积减半。
# 固定大版本（21）而非 latest；21.0.x 补丁版本随 Temurin 发布滚动（需完全钉死请改用 digest）。

# ===== 阶段 1：构建 JAR =====
FROM eclipse-temurin:21-jdk AS builder

WORKDIR /build

# 先复制 gradle wrapper 和 build 脚本，利用 Docker 缓存层加速构建
COPY gradle/ ./gradle/
COPY gradlew build.gradle settings.gradle gradle.properties ./
RUN chmod +x gradlew

# 复制源码
COPY src/ ./src/

# 构建 fat JAR（跳过测试，测试在 CI 流水线单独跑）
# 容器内没有 ~/.gradle/gradle.properties，build.gradle 的 localM2 本地仓库开关自动跳过，
# 依赖走 aliyun / mavenCentral
RUN ./gradlew bootJar -x test --no-daemon

# ===== 阶段 2：运行 JRE 镜像 =====
FROM eclipse-temurin:21-jre

WORKDIR /app

# 从构建阶段复制 JAR
COPY --from=builder /build/build/libs/*.jar app.jar

# 审计日志与运行时数据（logs/aiops-audit.log、data/aiops-state 状态快照、data/assistant-avatars 助手头像等）的持久化挂载点。
# 非 root 运行是容器逃逸的纵深防御：这两个目录必须先 chown，否则 USER app 后无写权限；
# 头像目录初始化失败时上传接口会报错，问题会表现为“重启丢头像/上传不可用”。
RUN mkdir -p /app/logs /app/data \
    && useradd -r -u 1001 app \
    && chown -R app:app /app/logs /app/data
USER app
VOLUME /app/logs
VOLUME /app/data

# 暴露应用端口
EXPOSE 8080

# 容器内存感知：JVM 默认能读 cgroup 上限（UseContainerSupport），显式把堆压到 75%
# 防止误配时堆过大与宿主 Ollama 抢内存。健康检查由部署编排层负责（compose/k8s
# healthcheck 调 /actuator/health），镜像内不装 curl/wget 保持体积
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75.0"

# JVM 崩溃日志与堆转储落盘（2026-11-13 B13）：/app 其余目录属 root 不可写，
# 默认的启动工作目录 hs_err 文件会静默丢失；/app/logs 是 VOLUME 且属 app 用户，
# 崩溃现场（hs_err / OOM 堆转储）与审计日志落在同一持久卷，重启不丢证据
ENTRYPOINT ["java", \
  "-XX:ErrorFile=/app/logs/hs_err_pid%p.log", \
  "-XX:+HeapDumpOnOutOfMemoryError", "-XX:HeapDumpPath=/app/logs", \
  "-jar", "/app/app.jar"]

# 部署约束：单实例设计——事件状态机（IncidentStore）、深度诊断任务队列（DiagnosisService）
# 与反馈记录落本地 JSON 快照（data/aiops-state，重启可恢复，但不跨实例共享）；会话与消息在进程内存，
# 审计日志在本地卷。横向扩多副本会导致重复告警、诊断队列与会话不同步、审计分散；
# 需要多实例时必须先引入共享状态存储并改造这些部分，再考虑扩容。

# 环境变量声明（方便 docker run -e 注入）：
#   SPRING_PROFILES_ACTIVE=prod         生产 profile（关闭 DebugController 等故障注入夹具；
#                                       ProdSecurityGuard 会校验 AIOPS_API_TOKEN/Milvus 密码，缺失拒绝启动）
#   AIOPS_API_TOKEN=你的强随机令牌         /api/** 鉴权令牌（prod 必填，缺失启动即失败）
#   OLLAMA_BASE_URL=http://宿主机IP:11434 Ollama 服务地址（Docker 内不能用 localhost）
#   PROMETHEUS_BASE_URL=http://宿主机IP:9090  Prometheus API 地址
#   MILVUS_HOST=宿主机IP  Milvus gRPC 地址
#   MILVUS_PASSWORD=你的强密码  Milvus 凭据（生产必须改，默认值 milvus 会被启动自检拒绝）
#   AIOPS_DIAGNOSIS_WORKER_TIMEOUT_MINUTES=15  深度诊断可调参数（队列容量/防抖窗口/超时/保留条数，见 application.yml）
