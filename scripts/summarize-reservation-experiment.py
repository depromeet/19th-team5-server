#!/usr/bin/env python3
"""예약 실험 원본(samples.csv)을 요약 CSV 세 개로 만든다.

사용법: scripts/summarize-reservation-experiment.py <runs 폴더> <출력 접두사>
  runs 폴더 아래 fixed-1, fixed-2 ... 폴더마다 samples.csv가 있어야 한다.
  <출력 접두사>-summary.csv  실행·상황·방식별 지표
  <출력 접두사>-checks.csv   실행·방식별 검증(시간 중복·정원·문서·잔액) 호출 수와 호출당 평균
  <출력 접두사>-batches.csv  실행·상황·회차·방식별 배치 소요 시간
워밍업(round=0)은 제외한다. 백분위수는 오름차순 ⌈p×N⌉번째 값이다. 시간 단위는 ms다.
"""
import csv
import math
import statistics
import sys
from collections import defaultdict
from pathlib import Path

CHECKS = ["overlap", "full", "docs", "balance"]


def pct(sorted_values, p):
    return sorted_values[math.ceil(p * len(sorted_values)) - 1]


def mean_ms(rows, key):
    return statistics.mean(int(r[key]) for r in rows) / 1e6


def main(runs_dir, prefix):
    runs = sorted(
        (d for d in Path(runs_dir).glob("fixed-*") if (d / "samples.csv").exists()),
        key=lambda d: int(d.name.split("-")[1]),
    )
    if not runs:
        sys.exit("fixed-N/samples.csv를 찾지 못했다")
    with open(f"{prefix}-summary.csv", "w", newline="\n") as fs, \
         open(f"{prefix}-checks.csv", "w", newline="\n") as fc, \
         open(f"{prefix}-batches.csv", "w", newline="\n") as fb:
        ws, wc, wb = csv.writer(fs, lineterminator="\n"), csv.writer(fc, lineterminator="\n"), csv.writer(fb, lineterminator="\n")
        ws.writerow(["run", "scenario", "mode", "n", "mean_ms", "p50_ms", "p95_ms", "p99_ms", "max_ms",
                     "sql", "enter_ms", "member_ms", "room_ms", "hold_ms", "req_per_s"])
        wc.writerow(["run", "mode", "check", "calls", "mean_ms"])
        wb.writerow(["run", "scenario", "round", "mode", "batch_ms"])
        for d in runs:
            groups, by_mode, batches = defaultdict(list), defaultdict(list), {}
            with open(d / "samples.csv") as f:
                for r in csv.DictReader(f):
                    if r["round"] == "0":
                        continue
                    groups[(r["scenario"], r["mode"])].append(r)
                    by_mode[r["mode"]].append(r)
                    batches[(r["scenario"], r["round"], r["mode"])] = int(r["batchNs"])
            for (scenario, mode), rows in sorted(groups.items()):
                v = sorted(int(r["elapsed"]) / 1e6 for r in rows)
                total_s = sum(b for (s, _, m), b in batches.items() if s == scenario and m == mode) / 1e9
                ws.writerow([d.name, scenario, mode, len(v), f"{statistics.mean(v):.2f}", f"{pct(v, .5):.2f}",
                             f"{pct(v, .95):.2f}", f"{pct(v, .99):.2f}", f"{v[-1]:.2f}",
                             f"{statistics.mean(int(r['sql']) for r in rows):.2f}",
                             f"{mean_ms(rows, 'begin'):.2f}", f"{mean_ms(rows, 'member'):.2f}",
                             f"{mean_ms(rows, 'room'):.2f}", f"{mean_ms(rows, 'hold'):.2f}",
                             f"{len(rows) / total_s:.0f}"])
            for mode, rows in sorted(by_mode.items()):
                for c in CHECKS:
                    ran = [int(r[c]) for r in rows if int(r[c]) > 0]
                    wc.writerow([d.name, mode, c, len(ran), f"{statistics.mean(ran) / 1e6:.3f}" if ran else ""])
            for (scenario, rnd, mode), b in sorted(batches.items()):
                wb.writerow([d.name, scenario, rnd, mode, f"{b / 1e6:.2f}"])


if __name__ == "__main__":
    if len(sys.argv) != 3:
        sys.exit(__doc__)
    main(sys.argv[1], sys.argv[2])
