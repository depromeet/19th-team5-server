import subprocess, sys, re, statistics, json

DB = ["docker", "exec", "-i", "exp-pg-idx", "psql", "-U", "postgres", "-d", __import__("os").environ.get("EXPDB", "exp"),"-v", "ON_ERROR_STOP=1", "-q"]
ROOM = 1000
OVERLAP_FROM, OVERLAP_TO = "2026-01-10 00:00+00", "2026-01-10 00:30+00"

def queries():
    qs = []
    for label, m in [("m=10건", 1), ("m=100건", 2), ("m=t3건", 3), ("m=일반(~5건)", 1000)]:
        qs.append((f"ticketBalance {label}", f"""SELECT 2 - count(*) FILTER (WHERE role='INTERVIEWEE' AND status<>'CANCELED') + count(*) FILTER (WHERE rewarded_at IS NOT NULL) FROM reservation WHERE member_id={m}"""))
        qs.append((f"existsOverlapping {label}", f"""SELECT EXISTS (SELECT 1 FROM reservation v JOIN interview_room r ON r.id=v.room_id WHERE v.member_id={m} AND v.status<>'CANCELED' AND r.starts_at > '{OVERLAP_FROM}' AND r.starts_at < '{OVERLAP_TO}')"""))
        qs.append((f"findAllWithRoom {label}", f"""SELECT v.*, r.* FROM reservation v, interview_room r WHERE r.id=v.room_id AND v.member_id={m} AND v.status IN ('RESERVED','ATTENDED','NO_SHOW')"""))
    qs.append(("countTaken (room)", f"""SELECT count(*) FROM reservation v JOIN member m ON m.id=v.member_id WHERE v.room_id={ROOM} AND v.role='INTERVIEWEE' AND v.status<>'CANCELED' AND m.status<>'WITHDRAWN'"""))
    qs.append(("seatCounts (room 20개)", f"""SELECT v.room_id, v.role, count(*) FROM reservation v JOIN member m ON m.id=v.member_id WHERE v.room_id IN ({','.join(str(ROOM+i) for i in range(20))}) AND v.status<>'CANCELED' AND m.status<>'WITHDRAWN' GROUP BY v.room_id, v.role"""))
    qs.append(("findRoomFacts (room, 취소 포함)", f"""SELECT v.room_id, v.member_id, v.role, v.status, m.status FROM reservation v, member m WHERE v.room_id={ROOM} AND m.id=v.member_id"""))
    return qs

def run_variant(name, setup, qs, reps=10):
    body = "CREATE TEMP TABLE qs(name text, sql text);\n"
    for n, s in qs:
        body += f"INSERT INTO qs VALUES ($n${n}$n$, $q${s}$q$);\n"
    body += """DO $do$
DECLARE r record; j json; i int; nodes text; idxs text;
BEGIN
  FOR r IN SELECT * FROM qs LOOP
    FOR i IN 0..%d LOOP
      EXECUTE 'EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) ' || r.sql INTO j;
      SELECT string_agg(DISTINCT x[1], '+') INTO nodes FROM regexp_matches(j::text, '"Node Type": "([^"]+)"', 'g') x;
      SELECT coalesce(string_agg(DISTINCT x[1], '+'), '-') INTO idxs FROM regexp_matches(j::text, '"Index Name": "([^"]+)"', 'g') x;
      RAISE NOTICE 'RES|%%|%%|%%|%%|%%|%%', r.name, i, (j->0->>'Execution Time'),
        coalesce((j->0->'Plan'->>'Shared Hit Blocks')::int,0) + coalesce((j->0->'Plan'->>'Shared Read Blocks')::int,0), nodes, idxs;
    END LOOP;
  END LOOP;
END $do$;
""" % reps
    sql = f"BEGIN;\n{setup}\n{body}\nROLLBACK;\n"
    p = subprocess.run(DB, input=sql, capture_output=True, text=True)
    if p.returncode != 0:
        print(p.stderr, file=sys.stderr); sys.exit(1)
    rows = {}
    for line in p.stderr.splitlines():
        m = re.search(r"RES\|(.*)", line)
        if not m: continue
        qn, i, t, buf, nodes, idxs = m.group(1).split("|")
        if int(i) == 0: continue  # warm-up
        d = rows.setdefault(qn, {"t": [], "buf": [], "nodes": nodes, "idx": idxs})
        d["t"].append(float(t)); d["buf"].append(int(buf))
    out = {}
    for qn, d in rows.items():
        out[qn] = {"median_ms": round(statistics.median(d["t"]), 3), "min_ms": round(min(d["t"]), 3),
                   "max_ms": round(max(d["t"]), 3), "buffers": d["buf"][0], "nodes": d["nodes"], "idx": d["idx"]}
    return out

if __name__ == "__main__":
    t3 = sys.argv[1]
    variants = {
        "A_baseline": "",
        "B_no_idx_reservation_member": "DROP INDEX idx_reservation_member;",
        "C_add_idx_reservation_room": "CREATE INDEX idx_reservation_room ON reservation (room_id);",
    }
    qs = [(n.replace("t3", t3), s) for n, s in queries()]
    res = {v: run_variant(v, s, qs) for v, s in variants.items()}
    json.dump(res, open(sys.argv[2], "w"), ensure_ascii=False, indent=1)
    print("done", sys.argv[2])
