#!/usr/bin/env python3
"""手机 / 局域网实测停止器（跨平台，仅用 Python 标准库）。

配套 scripts/run_mobile.py 使用：
    python3 scripts/stop_mobile.py        # Linux / macOS
    python  scripts\\stop_mobile.py        # Windows

停止顺序：
    1. 优先读 data/.mobile.pid（run_mobile.py 启动时写入的 Java 子进程 PID）；
    2. PID 文件缺失或已失效时，回退扫描 java 进程，按本项目 JAR 的绝对路径匹配；
    3. 只结束命令行确实包含本项目 JAR 且带 lan profile 的 Java 进程，
       不会误杀 Gradle daemon、IDE 或其它 Java 应用。

Windows 下用 taskkill /T /F 结束进程树；Unix 下先 SIGTERM，超时后再 SIGKILL。
"""

from __future__ import annotations

import argparse
import json
import os
import signal
import subprocess
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
JAR = ROOT / "build" / "libs" / "aiops-copilot-0.0.1-SNAPSHOT.jar"
PID_FILE = ROOT / "data" / ".mobile.pid"


def _powershell_json(script: str) -> str:
    """用系统 PowerShell 执行只读查询；失败返回空串，由调用方回退。"""
    cmd = [
        "powershell.exe", "-NoProfile", "-NonInteractive", "-Command",
        "[Console]::OutputEncoding=[System.Text.Encoding]::UTF8;" + script,
    ]
    try:
        proc = subprocess.run(
            cmd, capture_output=True, text=True, encoding="utf-8",
            errors="replace", timeout=20, check=False,
        )
    except (OSError, subprocess.TimeoutExpired):
        return ""
    return proc.stdout.strip() if proc.returncode == 0 else ""


def _list_windows_java() -> list[tuple[int, str]]:
    raw = _powershell_json(
        'Get-CimInstance Win32_Process -Filter "name=\'java.exe\'" '
        "| Select-Object ProcessId,CommandLine | ConvertTo-Json -Compress"
    )
    if not raw:
        return []
    try:
        data = json.loads(raw)
    except json.JSONDecodeError:
        return []
    if isinstance(data, dict):
        data = [data]
    rows: list[tuple[int, str]] = []
    for item in data:
        if not isinstance(item, dict):
            continue
        try:
            pid = int(item.get("ProcessId") or 0)
        except (TypeError, ValueError):
            continue
        cmdline = str(item.get("CommandLine") or "")
        if pid > 0 and cmdline:
            rows.append((pid, cmdline))
    return rows


def _list_unix_java() -> list[tuple[int, str]]:
    rows: list[tuple[int, str]] = []
    proc_root = Path("/proc")
    if proc_root.is_dir():
        for entry in proc_root.iterdir():
            if not entry.name.isdigit():
                continue
            try:
                raw = (entry / "cmdline").read_bytes()
            except OSError:
                continue
            cmdline = raw.replace(b"\x00", b" ").decode("utf-8", "replace").strip()
            if "java" in cmdline:
                rows.append((int(entry.name), cmdline))
        return rows
    try:
        out = subprocess.run(
            ["ps", "-axo", "pid=,command="], capture_output=True,
            text=True, errors="replace", timeout=15, check=False,
        ).stdout
    except (OSError, subprocess.TimeoutExpired):
        return []
    for line in out.splitlines():
        parts = line.strip().split(maxsplit=1)
        if len(parts) == 2 and parts[0].isdigit() and "java" in parts[1]:
            rows.append((int(parts[0]), parts[1]))
    return rows


def list_java_processes() -> list[tuple[int, str]]:
    if os.name == "nt":
        return _list_windows_java()
    return _list_unix_java()


def _is_target(cmdline: str) -> bool:
    """只认本项目 JAR + lan profile，避免误杀其它 Java 进程。"""
    if "java" not in cmdline.lower():
        return False
    if "--spring.profiles.active=lan" not in cmdline:
        return False
    target = str(JAR)
    if os.name == "nt":
        # Windows 命令行里的路径大小写、斜杠方向都可能有差异
        return target.lower() in cmdline.replace("/", "\\").lower()
    return target in cmdline


def _read_pid_file() -> int | None:
    try:
        text = PID_FILE.read_text(encoding="utf-8").strip()
    except OSError:
        return None
    return int(text) if text.isdigit() and int(text) > 0 else None


def _clear_pid_file() -> None:
    try:
        PID_FILE.unlink()
    except OSError:
        pass


def _kill(pid: int, timeout: float) -> bool:
    """结束单个进程；返回是否已确认退出。"""
    if os.name == "nt":
        try:
            proc = subprocess.run(
                ["taskkill", "/PID", str(pid), "/T", "/F"],
                capture_output=True, text=True, errors="replace", timeout=15,
                check=False,
            )
        except (OSError, subprocess.TimeoutExpired):
            return False
        # 0 = 成功；128 = 进程已不存在（视作已停止）；其余为失败
        if proc.returncode in (0, 128):
            return True
        message = (proc.stderr or proc.stdout or "").strip()
        if message:
            print(f"[stop_mobile] taskkill: {message}", flush=True)
        return False

    try:
        os.kill(pid, signal.SIGTERM)
    except ProcessLookupError:
        return True
    except OSError:
        return False
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            os.kill(pid, 0)
        except ProcessLookupError:
            return True
        except OSError:
            break
        time.sleep(0.2)
    try:
        os.kill(pid, signal.SIGKILL)
    except ProcessLookupError:
        return True
    except OSError:
        return False
    for _ in range(10):
        try:
            os.kill(pid, 0)
        except ProcessLookupError:
            return True
        except OSError:
            break
        time.sleep(0.2)
    return False


def main() -> int:
    parser = argparse.ArgumentParser(description="停止 scripts/run_mobile.py 启动的手机实测实例")
    parser.add_argument("--timeout", type=float, default=10.0, help="Unix 下等待进程退出的秒数（默认 10）")
    parser.add_argument("--dry-run", action="store_true", help="只列出将要结束的进程，不实际结束")
    args = parser.parse_args()

    java_rows = [(pid, cmd) for pid, cmd in list_java_processes() if _is_target(cmd)]
    by_pid = {pid: cmd for pid, cmd in java_rows}
    pid_from_file = _read_pid_file()

    targets: list[tuple[int, str]] = []
    if pid_from_file:
        if pid_from_file in by_pid:
            targets.append((pid_from_file, by_pid[pid_from_file]))
        else:
            print(f"[stop_mobile] PID 文件已失效（{pid_from_file}），改为扫描进程", flush=True)
    for pid, cmd in java_rows:
        if all(pid != existing for existing, _ in targets):
            targets.append((pid, cmd))

    if not targets:
        if not args.dry_run:
            _clear_pid_file()
        print("[stop_mobile] 没有发现正在运行的手机实测实例", flush=True)
        return 0

    if args.dry_run:
        for pid, cmd in targets:
            jar_arg = next((part for part in cmd.split() if JAR.name in part), JAR.name)
            print(f"[stop_mobile] 将结束 PID={pid}  {jar_arg}", flush=True)
        print(f"[stop_mobile] 发现 {len(targets)} 个实例（dry-run，不执行停止）", flush=True)
        return 0

    for pid, cmd in targets:
        jar_arg = next((part for part in cmd.split() if JAR.name in part), JAR.name)
        print(f"[stop_mobile] 结束 PID={pid}  {jar_arg}", flush=True)
        if not _kill(pid, args.timeout):
            print(f"[stop_mobile] PID={pid} 结束失败，请手动检查", flush=True)
            return 1

    _clear_pid_file()
    print(f"[stop_mobile] 已停止 {len(targets)} 个实例", flush=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())
