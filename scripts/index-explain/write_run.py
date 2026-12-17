"""쓰기 비용 측정. 컨테이너 exp-pg-idx에 템플릿 DB tpl(예약 100만 건)이 있어야 한다.
변형마다 tpl을 복사한 DB를 만들고, 라운드마다 변형을 번갈아 돌린다."""
import subprocess, sys, re, statistics, json, os

C = "exp-pg-idx"
HERE = os.path.dirname(os.path.abspath(__file__))
ROUNDS = int(sys.argv[1]) if len(sys.argv) > 1 else 10
TX = int(sys.argv[2]) if len(sys.argv) > 2 else 5000  # 클라이언트당
OUT = sys.argv[3] if len(sys.argv) > 3 else "write_result.json"
CLIENTS = 2

VARIANTS = {
    "A_baseline": "",
    "B_add_idx_reservation_room": "CREATE INDEX idx_reservation_room ON reservation (room_id);",
    "C_no_idx_reservation_member": "DROP INDEX idx_reservation_member;",
}
OPS = ["insert", "cancel", "reward"]

def sh(cmd, inp=None):
    p = subprocess.run(cmd, input=inp, capture_output=True, text=True)
    if p.returncode != 0:
        print(p.stdout, p.stderr, file=sys.stderr); sys.exit(1)
    return p.stdout

def psql(db, sql):
    return sh(["docker", "exec", "-i", C, "psql", "-U", "postgres", "-d", db, "-At", "-v", "ON_ERROR_STOP=1", "-c", sql]).strip()

def setup():
    for op in OPS:
        sh(["docker", "cp", f"{HERE}/write/{op}.sql", f"{C}:/tmp/{op}.sql"])
    for v, ddl in VARIANTS.items():
        db = v.lower()
        sh(["docker", "exec", C, "psql", "-U", "postgres", "-qc", f"DROP DATABASE IF EXISTS {db}"])
        sh(["docker", "exec", C, "psql", "-U", "postgres", "-qc", f"CREATE DATABASE {db} TEMPLATE tpl"])
        if ddl: psql(db, ddl)
        psql(db, "VACUUM ANALYZE reservation")

def run(db, op):
    psql(db, "CHECKPOINT")
    lsn0 = psql(db, "select pg_current_wal_lsn()")
    out = sh(["docker", "exec", C, "pgbench", "-U", "postgres", "-n", "-c", str(CLIENTS), "-j", str(CLIENTS),
              "-t", str(TX), "-f", f"/tmp/{op}.sql", db])
    wal = float(psql(db, f"select pg_wal_lsn_diff(pg_current_wal_lsn(), '{lsn0}')"))
    tps = float(re.search(r"tps = ([\d.]+)", out).group(1))
    lat = float(re.search(r"latency average = ([\d.]+) ms", out).group(1))
    ntx = int(re.search(r"number of transactions actually processed: (\d+)", out).group(1))
    return {"tps": tps, "lat_ms": lat, "wal_per_tx": wal / ntx}

if __name__ == "__main__":
    setup()
    raw = {v: {op: [] for op in OPS} for v in VARIANTS}
    for rd in range(ROUNDS + 1):  # 0번째 라운드는 워밍업
        for op in OPS:
            for v in VARIANTS:
                r = run(v.lower(), op)
                if rd > 0: raw[v][op].append(r)
        print("round", rd, "done", flush=True)
    res = {}
    for v in VARIANTS:
        db = v.lower()
        res[v] = {"index_sizes": psql(db, "select string_agg(indexrelname||'='||pg_size_pretty(pg_relation_size(indexrelid)), ', ' order by indexrelname) from pg_stat_user_indexes where relname='reservation'"),
                  "rows": int(psql(db, "select count(*) from reservation"))}
        for op in OPS:
            xs = raw[v][op]
            res[v][op] = {k: [round(statistics.median(x[k] for x in xs), 3), round(min(x[k] for x in xs), 3), round(max(x[k] for x in xs), 3)] for k in ("tps", "lat_ms", "wal_per_tx")}
    json.dump({"raw": raw, "summary": res}, open(OUT, "w"), ensure_ascii=False, indent=1)
    print("done")
