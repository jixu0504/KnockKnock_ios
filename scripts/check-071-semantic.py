"""Run after macosArm64Test. Report only counts, never the native runner's raw output."""
from pathlib import Path
import re
import subprocess

binary = Path(__file__).resolve().parents[1] / "shared/build/bin/macosArm64/debugTest/test.kexe"
run = subprocess.run([binary, "--ktest_filter=*SemanticRecallAuditTest*"],
                     capture_output=True, text=True, timeout=240)
if run.returncode:
    raise SystemExit("Semantic benchmark failed to execute")
for mode in ("partial", "indirect"):
    rows = re.findall(rf"semantic071 mode={mode} n=(\d+) top1=(\d+) top4=(\d+)", run.stdout)
    if len(rows) != 1:
        raise SystemExit("Incomplete semantic benchmark")
    n, one, four = map(int, rows[0])
    if not (n == 12 and 0 <= one <= four <= n):
        raise SystemExit("Invalid sample count")
    print(f"{mode} n={n} top1={one} top4={four} recall@4={four/n:.1%}")
noise = re.findall(r"semantic071 unrelated=4 false_hits=(\d+)", run.stdout)
if len(noise) != 1 or int(noise[0]) > 4:
    raise SystemExit("Incomplete unrelated-query set")
print(f"unrelated n=4 false_hits={noise[0]}")
for line in run.stdout.splitlines():
    if re.fullmatch(r"(semantic071 first_ms=\d+ p95_ms=\d+|held071 hybrid=(true|false) top4=\d+/12 false_hits=\d+/8 total_ms=\d+)", line):
        print(line)
for mode in ("false","true"):
    row = re.findall(rf"new071 hybrid={mode} top4=(\d+)/12 false_hits=(\d+)/8",run.stdout)
    if len(row) != 1:
        raise SystemExit("Incomplete unseen-topic set")
    print(f"new071 hybrid={mode} top4={row[0][0]}/12 false_hits={row[0][1]}/8")
for pattern in (r"blind071 hybrid=(?:false|true) top4=\d+/12 false_hits=\d+/8", r"private071 top3=\d+/12 false_hits=\d+/8"):
    rows = re.findall(pattern, run.stdout)
    if len(rows) != (2 if pattern.startswith("blind") else 1):
        raise SystemExit("Incomplete blind or private benchmark")
    print(*rows, sep="\n")

# Freeze the current floor separately from the release target. A ranker change
# must not trade away accuracy or inject more irrelevant context to beat it.
floors = (
    (r"new071 hybrid=true top4=(\d+)/12 false_hits=(\d+)/8", 5, 0),
    (r"blind071 hybrid=true top4=(\d+)/12 false_hits=(\d+)/8", 6, 1),
    (r"private071 top3=(\d+)/12 false_hits=(\d+)/8", 6, 1),
)
for pattern, minimum_hits, maximum_noise in floors:
    matches = re.findall(pattern, run.stdout)
    if len(matches) != 1:
        raise SystemExit("Missing or duplicate semantic regression sample")
    hits, noise = map(int, matches[0])
    if not minimum_hits <= hits <= 12 or not 0 <= noise <= maximum_noise:
        raise SystemExit(f"Semantic regression: hits={hits}/12 false_hits={noise}/8")
