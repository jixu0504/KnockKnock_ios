"""Run after :shared:macosArm64Test. Read only aggregate measurements."""
from pathlib import Path
import re
import subprocess

binary = Path(__file__).resolve().parents[1] / "shared/build/bin/macosArm64/debugTest/test.kexe"
pattern = re.compile(r"prompt_assembly scenario=(private-offline|group-offline) engine=(legacy|v2) n=40 p50_us=(\d+) p95_us=(\d+) estimated_content_tokens=(\d+)")
failed = False
for trial in range(1, 4):
    result = subprocess.run([binary, "--ktest_filter=*measureLocalAssemblyAndEstimatedContentTokens"],
                            capture_output=True, text=True, timeout=90, check=True)
    rows = {}
    for match in pattern.finditer(result.stdout):
        key = match[1], match[2]
        if key in rows:
            raise SystemExit("Duplicate sample")
        rows[key] = tuple(map(int, match.groups()[2:]))
    if len(rows) != 4:
        raise SystemExit("Incomplete benchmark")
    for scenario in ("private-offline", "group-offline"):
        old, new = (rows[scenario, engine] for engine in ("legacy", "v2"))
        valid = all(0 < p50 <= p95 and count > 0 for p50, p95, count in (old, new))
        passed = valid and new[1] <= min(15000, old[1] + 5000) and new[2]*10 <= old[2]*11
        print(trial, scenario, old, new, "PASS" if passed else "FAIL")
        failed |= not passed
raise SystemExit(int(failed))
