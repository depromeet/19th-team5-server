#!/usr/bin/env python3
"""예약 실험 원본(samples.csv)을 실행·상황·방식별 요약 CSV로 만든다.

사용법: scripts/summarize-reservation-experiment.py <runs 폴더> <출력 csv>
  runs 폴더 아래 fixed-1, fixed-2 ... 폴더마다 samples.csv가 있어야 한다.
워밍업(round=0)은 제외한다. 백분위수는 오름차순 ⌈p×N⌉번째 값이다. 시간 단위는 ms다.
"""
import csv
import math
import statistics
import sys
from collections import defaultdict
from pathlib import Path


def pct(sorted_values, p):
    return sorted_values[math.ceil(p * len(sorted_values)) - 1]


def main(runs_dir, out_path):
    runs = sorted(
        (d for d in Path(runs_dir).glob("fixed-*") if (d / "samples.csv").exists()),
        key=lambda d: int(d.name.split("-")[1]),
    )
    if not runs:
        sys.exit("fixed-N/samples.csv를 찾지 못했다")
    with open(out_path, "w", newline="") as out:
        w = csv.writer(out)
        w.writerow(["run", "scenario", "mode", "n", "mean_ms", "p50_ms", "p95_ms", "p99_ms", "max_ms"])
        for d in runs:
            groups = defaultdict(list)
            with open(d / "samples.csv") as f:
                for r in csv.DictReader(f):
                    if r["round"] != "0":
                        groups[(r["scenario"], r["mode"])].append(int(r["elapsed"]) / 1e6)
            for (scenario, mode), v in sorted(groups.items()):
                v.sort()
                w.writerow([d.name, scenario, mode, len(v), f"{statistics.mean(v):.2f}",
                            f"{pct(v, 0.5):.2f}", f"{pct(v, 0.95):.2f}", f"{pct(v, 0.99):.2f}", f"{v[-1]:.2f}"])


if __name__ == "__main__":
    if len(sys.argv) != 3:
        sys.exit(__doc__)
    main(sys.argv[1], sys.argv[2])
