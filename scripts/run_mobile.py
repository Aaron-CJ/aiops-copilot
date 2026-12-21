#!/usr/bin/env python3
"""手机 / 局域网实测启动器（跨平台，仅用 Python 标准库）。

用法：
    python3 scripts/run_mobile.py        # Linux / macOS
    python  scripts\\run_mobile.py        # Windows

行为：
    1. JAR 缺失或比 src/main 旧时自动执行 Gradle bootJar（避免手机端看到旧样式）
    2. 生成 / 复用 data/.mobile-token（已被 .gitignore 忽略）
    3. 自动探测当前局域网 IPv4 并打印手机地址与 token
    4. 以 application-lan.yml profile 启动应用（0.0.0.0 + 强制 token）
    5. 把 Java 子进程 PID 写入 data/.mobile.pid，供 scripts/stop_mobile.py 精准停止

设计取舍：不写 .bat/.ps1/.sh 包装，一个脚本跨平台；不依赖 psutil、requests 等第三方库。
"""

from __future__ import annotations

import os
import secrets
import socket
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
JAR = ROOT / "build" / "libs" / "aiops-copilot-0.0.1-SNAPSHOT.jar"
DATA_DIR = ROOT / "data"
TOKEN_FILE = DATA_DIR / ".mobile-token"
PID_FILE = DATA_DIR / ".mobile.pid"


def newest_build_input() -> float:
    """返回参与打包的源码/构建配置里最新的修改时间。"""
    inputs = [
        ROOT / "src" / "main",
        ROOT / "build.gradle",
        ROOT / "settings.gradle",
        ROOT / "gradle.properties",
    ]
    newest = 0.0
    for item in inputs:
        if item.is_file():
            newest = max(newest, item.stat().st_mtime)
            continue
        if not item.is_dir():
            continue
        for dirpath, _dirnames, filenames in os.walk(item):
            for name in filenames:
                try:
                    newest = max(newest, (Path(dirpath) / name).stat().st_mtime)
                except OSError:
                    continue
    return newest


def ensure_jar() -> Path:
    if JAR.is_file() and JAR.stat().st_mtime >= newest_build_input():
        return JAR
    reason = "未找到 JAR" if not JAR.is_file() else "JAR 比 src/main 旧"
    print(f"[run_mobile] {reason}，先执行 bootJar ...", flush=True)
    gradlew = "gradlew.bat" if os.name == "nt" else "./gradlew"
    subprocess.run([gradlew, "bootJar", "--console=plain"], cwd=ROOT, check=True)
    if not JAR.is_file():
        raise RuntimeError("bootJar 执行完成但未生成 JAR")
    return JAR


def load_or_create_token() -> str:
    env_token = os.environ.get("AIOPS_API_TOKEN", "").strip()
    if env_token:
        return env_token
    if TOKEN_FILE.is_file():
        token = TOKEN_FILE.read_text(encoding="utf-8").strip()
        if token:
            return token
    DATA_DIR.mkdir(parents=True, exist_ok=True)
    token = secrets.token_urlsafe(24)
    TOKEN_FILE.write_text(token, encoding="utf-8")
    try:
        TOKEN_FILE.chmod(0o600)
    except OSError:
        pass
    print(f"[run_mobile] 已生成新令牌并保存到 {TOKEN_FILE}", flush=True)
    return token


def write_pid_file(pid: int) -> None:
    DATA_DIR.mkdir(parents=True, exist_ok=True)
    PID_FILE.write_text(f"{pid}\n", encoding="utf-8")


def clear_pid_file(pid: int) -> None:
    """只清自己写的那份 PID，避免误删后来实例的 PID 文件。"""
    try:
        if PID_FILE.read_text(encoding="utf-8").strip() == str(pid):
            PID_FILE.unlink()
    except OSError:
        pass


def lan_ip() -> str:
    # UDP connect 不发包，只让内核按路由表选出本机源地址，跨平台且无需 root。
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
        try:
            s.connect(("8.8.8.8", 80))
            ip = s.getsockname()[0]
            if ip and not ip.startswith("127."):
                return ip
        except OSError:
            pass
    # 兜底：解析主机名对应的所有地址，排除回环 / link-local / 常见虚拟网卡段。
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ip = info[4][0]
            if ip and not ip.startswith(("127.", "169.254.", "172.31.")):
                return ip
    except OSError:
        pass
    raise RuntimeError("未找到局域网 IPv4 地址，请检查网络连接")


def main() -> int:
    jar = ensure_jar()
    token = load_or_create_token()
    ip = lan_ip()

    print("", flush=True)
    print("========== 手机实测 ==========", flush=True)
    print(f"地址: http://{ip}:8080/", flush=True)
    print(f"令牌: {token}", flush=True)
    print("在应用「设置 → 访问令牌」填入上面的令牌", flush=True)
    print("==============================", flush=True)
    print("", flush=True)

    env = os.environ.copy()
    env["SERVER_ADDRESS"] = "0.0.0.0"
    env["AIOPS_API_TOKEN"] = token
    cmd = ["java", "-Dfile.encoding=UTF-8", "-jar", str(jar), "--spring.profiles.active=lan"]
    # Windows 下由隐藏的 pythonw 启动时，Java 仍会创建自己的控制台窗口；
    # CREATE_NO_WINDOW 让服务完全后台运行，避免用户看到一个空的黑窗口。
    popen_extra = {}
    if os.name == "nt":
        popen_extra["creationflags"] = subprocess.CREATE_NO_WINDOW
    try:
        proc = subprocess.Popen(cmd, cwd=ROOT, env=env, **popen_extra)
    except OSError as exc:
        print(f"[run_mobile] 启动失败：{exc}", flush=True)
        return 1
    write_pid_file(proc.pid)
    print(f"[run_mobile] 已启动 PID={proc.pid}；停止：python scripts/stop_mobile.py", flush=True)
    try:
        return proc.wait()
    except KeyboardInterrupt:
        print("", flush=True)
        print("[run_mobile] 收到中断，正在停止 Java ...", flush=True)
        proc.terminate()
        try:
            proc.wait(timeout=8)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.wait()
        return 130
    finally:
        clear_pid_file(proc.pid)


if __name__ == "__main__":
    sys.exit(main())
