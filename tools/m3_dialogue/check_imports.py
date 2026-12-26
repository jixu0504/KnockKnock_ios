"""Offline smoke gate. Run after :shared:linkDebugTestMacosArm64 from the same tree."""
import re
import subprocess
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
NATIVE = ROOT / "shared/build/bin/macosArm64/debugTest/test.kexe"
VIEW = ROOT / "ios/KnockKnock/Features/Memory/MemoryBundleImportView.swift"


def check_swift():
    # Compile the real Foundation-only target policy, without SwiftUI or a device.
    source = VIEW.read_text(encoding="utf-8")
    policy = source[source.index("private struct MemoryBundleTarget"):source.index("private struct MemoryBundleItem")]
    cases = """
for (id, name, manual) in [
    ("role-a", "A", false), (" role-a ", " A ", false),
    ("role-b", "A", true), ("role-a", "B", true),
    (nil, "A", true), ("role-a", nil, false)
] as [(String?, String?, Bool)] {
    let target = MemoryBundleTarget(ownerType: "operator", ownerId: id, operatorName: name, privacy: nil)
    precondition(target.needsManualSelection(id: "role-a", name: "A") == manual)
}
"""
    with tempfile.TemporaryDirectory() as cache:
        subprocess.run(["swift", "-module-cache-path", cache, "-"], cwd=ROOT, check=True,
                       input="import Foundation\n" + policy + cases, text=True)
    print("Swift target selection: 6 checks passed")


def check_native():
    suites = {
        "MemoryBundleImportScopeTest": 5,
        "MemoryBundleImportEvidenceTest": 4,
        "ChatImportGoldenTestMacos": 13,
        "ChatImportGoldenTestIos": 13,
        "MarkdownChatImportExecutionTestMacos": 11,
        "PrivateChatHistoryNativeTest": 1,
    }
    target = "reviewedMemoryBundleImportIsRecallableOnlyInItsTargetPrivateChat"
    filters = [f"*{suite}.*" for suite in suites if suite != "PrivateChatHistoryNativeTest"]
    filters.append("*PrivateChatHistoryNativeTest." + target)
    result = subprocess.run([str(NATIVE), "--ktest_filter=" + ":".join(filters)], cwd=ROOT,
                            text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    names = set(re.findall(r"^\[ +OK \] (\S+)", result.stdout, re.MULTILINE))
    missing = [suite for suite, minimum in suites.items()
               if sum(f".{suite}." in name for name in names) < minimum]
    if result.returncode or missing:
        raise SystemExit(f"Native import gate failed: exit={result.returncode}, incomplete={missing}")
    print(f"Native import gate: {len(names)} checks passed")


if __name__ == "__main__":
    check_swift()
    check_native()
