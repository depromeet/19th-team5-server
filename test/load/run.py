#!/usr/bin/env python3
"""2코어로 제한한 전체 스택을 띄우고 부하 시나리오를 돌린 뒤 지운다.

사용법: test/load/run.py [부하 발생기 플래그...]
예:     test/load/run.py -lobby 120 -rooms 30
"""

import json
import os
import subprocess
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
COMPOSE = ["docker", "compose", "--progress", "quiet", "-p", "moing-load", "-f", "compose.yaml", "-f", "test/load/compose.yaml"]
MAX_MEMBERS = 2000
SERVERS = ["caddy", "realtime", "core", "postgres"]

# 개발자 .env의 설정(공용 서버 주소, 실제 S3·메일 키)이 섞이지 않게 읽지 않는다.
# -voice_public_ip는 command에서 이 변수로 들어간다.
ENV = {
    **os.environ,
    "COMPOSE_DISABLE_ENV_FILE": "1",
    "REALTIME_PUBLIC_IP": "172.31.77.10",
}


def output(*args):
    return subprocess.run(args, cwd=ROOT, env=ENV, check=True, capture_output=True, text=True).stdout.strip()


def sample(socket, containers):
    """컨테이너별 (시각, 누적 CPU 초, 메모리 MiB)와 realtime의 누적 UDP 수신 버퍼 넘침 수."""
    usage = {}
    for name, cid in containers.items():
        url = f"http://localhost/containers/{cid}/stats?stream=false&one-shot=true"
        stats = json.loads(output("curl", "-fsS", "--unix-socket", socket, url))
        memory = stats["memory_stats"]["stats"]
        usage[name] = (
            time.monotonic(),
            stats["cpu_stats"]["cpu_usage"]["total_usage"] / 1e9,
            (memory["anon"] + memory["sock"]) / 2**20,
        )
    # realtime 이미지에는 셸이 없어 네트워크를 공유하는 컨테이너에서 읽는다
    snmp = output("docker", "run", "--rm", "--network", f"container:{containers['realtime']}", "caddy:2", "cat", "/proc/net/snmp")
    names, values = [line.split() for line in snmp.splitlines() if line.startswith("Udp:")]
    return usage, int(dict(zip(names, values))["RcvbufErrors"])


def print_usage(phase, before, after):
    cores = {n: (after[0][n][1] - before[0][n][1]) / (after[0][n][0] - before[0][n][0]) for n in SERVERS}
    memory = {n: after[0][n][2] for n in SERVERS}
    print(f"{phase} CPU cores: total={sum(cores.values()):.2f}/2", *(f"{n}={v:.2f}" for n, v in cores.items()))
    print(f"{phase} memory MiB: total={sum(memory.values()):.0f}", *(f"{n}={v:.0f}" for n, v in memory.items()))
    print(f"{phase} realtime UDP receive buffer drops: {after[1] - before[1]}")


def insert_members():
    subprocess.run(
        [*COMPOSE, "exec", "-T", "postgres", "psql", "-q", "-U", "core", "-d", "core",
         "-v", "ON_ERROR_STOP=1", "-v", f"count={MAX_MEMBERS}"],
        cwd=ROOT, env=ENV, check=True, stdin=(ROOT / "test/load/members.sql").open(),
    )


def run_load(flags):
    socket = output("docker", "context", "inspect", "-f", "{{.Endpoints.docker.Host}}").removeprefix("unix://")
    containers = {n: output(*COMPOSE, "ps", "-q", n) for n in SERVERS}
    load = subprocess.Popen(
        [*COMPOSE, "run", "--rm", "-T", "load", "-insecure", *flags],
        cwd=ROOT, env=ENV, stdout=subprocess.PIPE, text=True,
    )
    samples = {}
    for line in load.stdout:
        if not line.startswith("PHASE "):
            print(line, end="", flush=True)
            continue
        phase = line.split()[1]
        samples[phase] = sample(socket, containers)
        if phase == "steady":
            print_usage("ramp  ", samples["ramp"], samples["steady"])
        elif phase == "done":
            print_usage("steady", samples["steady"], samples["done"])
    return load.wait()


def main():
    try:
        subprocess.run([*COMPOSE, "--profile", "load", "build", "-q"], cwd=ROOT, env=ENV, check=True)
        subprocess.run([*COMPOSE, "up", "-d", "--wait", "--quiet-pull"], cwd=ROOT, env=ENV, check=True)
        insert_members()
        return run_load(sys.argv[1:])
    finally:
        # 프로젝트 이름이 달라 개발용 스택의 컨테이너와 DB는 지우지 않는다
        subprocess.run([*COMPOSE, "--profile", "load", "down", "-v"], cwd=ROOT, env=ENV, check=True)


if __name__ == "__main__":
    sys.exit(main())
