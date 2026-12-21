"""确保本地 Prometheus 容器存在、重启策略为 unless-stopped 且健康就绪。"""

from __future__ import annotations

import argparse
import subprocess
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path

DEFAULT_CONTAINER = "aiops-prometheus"
DEFAULT_READY_URL = "http://127.0.0.1:9090/-/ready"
DEFAULT_READY_TIMEOUT = 20
PROMETHEUS_IMAGE = "prom/prometheus:v3.13.3"
MILVUS_NETWORK = "milvus"


def run_docker(args: list[str], *, check: bool = True) -> subprocess.CompletedProcess[str]:
    try:
        result = subprocess.run(
            ["docker", *args],
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
        )
    except FileNotFoundError as exc:
        raise RuntimeError("未找到 docker 命令，请确认 Docker Desktop/Engine 已安装并在 PATH 中") from exc
    if check and result.returncode != 0:
        detail = (result.stderr or result.stdout).strip()
        raise RuntimeError(f"docker {' '.join(args)} 执行失败：{detail or f'exit {result.returncode}'}")
    return result


def inspect_container(container: str) -> tuple[str, str] | None:
    result = run_docker(
        ["inspect", container, "--format", "{{.State.Running}}|{{.HostConfig.RestartPolicy.Name}}"],
        check=False,
    )
    output = result.stdout.strip()
    if result.returncode != 0 or not output:
        return None
    running, _, policy = output.partition("|")
    return running.strip(), policy.strip()


def create_container(container: str) -> None:
    network = run_docker(["network", "inspect", MILVUS_NETWORK, "--format", "{{.Name}}"], check=False)
    if network.returncode != 0 or not network.stdout.strip():
        raise RuntimeError(
            f"Docker 网络 {MILVUS_NETWORK} 不存在；请先执行 "
            "docker compose -f docker/milvus-standalone-docker-compose.yml up -d"
        )

    config_path = Path(__file__).resolve().parent.parent / "docker" / "prometheus.yml"
    if not config_path.is_file():
        raise RuntimeError(f"Prometheus 配置不存在：{config_path}")

    run_docker(
        [
            "run",
            "-d",
            "--name",
            container,
            "--restart",
            "unless-stopped",
            "--network",
            MILVUS_NETWORK,
            "-p",
            "9090:9090",
            "-v",
            f"{config_path}:/etc/prometheus/prometheus.yml:ro",
            PROMETHEUS_IMAGE,
            "--config.file=/etc/prometheus/prometheus.yml",
            "--storage.tsdb.path=/prometheus",
        ]
    )


def wait_until_ready(container: str, ready_url: str, timeout_seconds: int) -> None:
    deadline = time.monotonic() + timeout_seconds
    last_error = "尚未收到响应"
    while time.monotonic() < deadline:
        try:
            with urllib.request.urlopen(ready_url, timeout=3) as response:
                if response.status == 200:
                    print(f"OK: {container} restart=unless-stopped, ready={ready_url}, http=200")
                    return
                last_error = f"HTTP {response.status}"
        except urllib.error.HTTPError as exc:
            last_error = f"HTTP {exc.code}"
        except (urllib.error.URLError, TimeoutError, OSError) as exc:
            last_error = str(exc)
        time.sleep(0.5)
    raise RuntimeError(f"{container} 未在 {timeout_seconds} 秒内就绪：{ready_url}（{last_error}）")


def ensure_prometheus(container: str, ready_url: str, ready_timeout: int) -> None:
    state = inspect_container(container)
    if state is None:
        create_container(container)
        running, policy = "true", "unless-stopped"
    else:
        running, policy = state

    if policy != "unless-stopped":
        run_docker(["update", "--restart", "unless-stopped", container])

    policy_result = run_docker(["inspect", container, "--format", "{{.HostConfig.RestartPolicy.Name}}"])
    actual_policy = policy_result.stdout.strip()
    if actual_policy != "unless-stopped":
        raise RuntimeError(f"{container} 的 restart 策略仍为 '{actual_policy}'，期望 unless-stopped")

    if running != "true":
        run_docker(["start", container])

    wait_until_ready(container, ready_url, ready_timeout)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--container", default=DEFAULT_CONTAINER, help=f"容器名（默认 {DEFAULT_CONTAINER}）")
    parser.add_argument("--ready-url", default=DEFAULT_READY_URL, help="Prometheus 就绪检查地址")
    parser.add_argument("--ready-timeout", type=int, default=DEFAULT_READY_TIMEOUT, help="就绪等待秒数")
    args = parser.parse_args()

    try:
        ensure_prometheus(args.container, args.ready_url, args.ready_timeout)
    except RuntimeError as exc:
        print(f"错误：{exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())