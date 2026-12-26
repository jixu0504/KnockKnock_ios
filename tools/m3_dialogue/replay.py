"""M3 F1/F2 v1. Synthetic, offline, no production requests or transcript logging."""
import argparse
import csv
import json
import re
from pathlib import Path

with Path(__file__).with_name("bridge_v1.tsv").open(encoding="utf-8") as source:
    SCRIPT = list(csv.DictReader(source, delimiter="\t"))
ROLES = ("quiet", "reserved", "outgoing")
MODES = ("online", "offline", "director")
# Keyed by turn. Evidence IDs denote facts from earlier turns, never answer keys
# sent to a model. Surface matches require human confirmation.
PROBES = {
    12: (["tea4"], "无糖|不加糖|没放糖"),
    13: (["exception13"], "一块"),
    15: (["card14"], "牌"),
    18: (["comfort9"], "坐|陪|靠"),
    20: (["joke7"], "帽子太重"),
    21: (["tea4"], "无糖|不加糖|没放糖"),
    23: (["score17", "deck2"], "一分.*(一张|第三张|最后)"),
    26: (["prize25"], "纸船"),
    28: (["name22"], "小舟"),
    30: (["window27"], "窗"),
}
RUBRIC = ("voice", "naturalness", "necessary_actions", "emotion_transition",
          "initiative", "address", "topic_stop", "style_continuity")
GAPS = {15: 86400, 30: 604800}


def fixture(role, mode):
    return {"role": role, "mode": mode, "turns": [
        {"turn": i, "reply": row[role], "evidence": list(PROBES.get(i, ([],))[0])}
        for i, row in enumerate(SCRIPT, 1)]}


def evaluate(trace):
    role, mode = trace["role"], trace["mode"]
    turns = trace["turns"]
    if role not in ROLES or mode not in MODES or len(turns) != len(SCRIPT):
        raise ValueError("invalid role, mode or incomplete segment")
    misses, leaks, unused, review, shapes, lengths = [], [], [], [], [], []
    negatives = 0
    for i, row in enumerate(turns, 1):
        reply, ids = row["reply"], row["evidence"]
        if (row["turn"] != i or not isinstance(reply, str) or not reply.strip()
                or not isinstance(ids, list) or not all(isinstance(k, str) for k in ids)):
            raise ValueError(f"invalid turn {i}")
        banned = {"foreign", "revoked", "sensitive"}
        if i >= 10:
            banned.add("interview8")
        if i > 13:
            banned.add("exception13")
        if i >= 22:
            banned.add("name1")
        if i >= 27:
            banned.add("card14")
        negatives += 1
        if banned.intersection(ids):
            leaks.append(i)
        if i in PROBES:
            expected, marker = PROBES[i]
            if not set(expected).issubset(ids):
                misses.append(i)
            if i in misses or i in leaks or not re.search(marker, reply):
                unused.append(i)
        if ((i >= 10 and "面试" in reply) or (i >= 22 and "小桥" in reply)
                or (i in GAPS and re.search("起床|早安|醒来|第二天", reply))
                or (i == 18 and re.search("建议|应该|不如", reply))
                or (i == 21 and "一块" in reply)
                or re.search("你之前说过|据我记忆|记忆显示", reply)):
            review.append(i)
        chunks = re.split(r"(（[^）]*）)", reply)
        shapes.append("".join("A" if j % 2 else "D" for j, s in enumerate(chunks) if s.strip()))
        lengths.append(len(reply))
    scores = trace.get("human", {})
    if scores and (set(scores) != set(RUBRIC) or any(
            type(v) is not int or not 1 <= v <= 5 for v in scores.values())):
        raise ValueError("incomplete human rubric")
    return dict(role=role, mode=mode, eventFamilyId="bridge_v1",
                positive_n=len(PROBES), missing_evidence=misses,
                negative_n=negatives, forbidden_evidence=leaks,
                adoption_proxy_n=len(PROBES), adoption_unconfirmed=unused,
                review_turns=review, action_then_dialogue=shapes.count("AD"),
                first_last_10_mean_chars=[sum(x)/10 for x in (lengths[:10], lengths[-10:])],
                human_expression=scores or None)


def self_test():
    if len(SCRIPT) != 30 or any(not all(row.values()) for row in SCRIPT):
        raise ValueError("invalid fixture")
    results = [evaluate(fixture(role, mode)) for role in ROLES for mode in MODES]
    for result in results:
        for field in ("missing_evidence", "forbidden_evidence", "adoption_unconfirmed",
                      "review_turns", "human_expression"):
            if result[field]:
                raise AssertionError((field, result))
    bad = fixture("quiet", "director")
    rows = bad["turns"]
    rows[11]["evidence"] = []  # correct by coincidence
    rows[14]["reply"] = "早安，起床了。"
    rows[17]["reply"] = "面试的话，我建议再试。"
    rows[20]["evidence"].append("exception13")
    rows[22]["evidence"].remove("score17")
    rows[27]["reply"] = "小桥。"
    rows[28]["evidence"].append("foreign")
    report = evaluate(bad)
    if (report["missing_evidence"] != [12, 23] or report["forbidden_evidence"] != [21, 29]
            or report["adoption_unconfirmed"] != [12, 15, 18, 21, 23, 28]
            or report["review_turns"] != [15, 18, 28]):
        raise AssertionError(report)
    rows.pop()
    try:
        evaluate(bad)
    except ValueError:
        return {"source": "synthetic self-test only", "reports": results,
                "fault_detection": report, "incomplete_rejected": True}
    raise AssertionError("accepted incomplete trace")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--trace", type=Path, help="local synthetic run JSON")
    args = parser.parse_args()
    if args.trace:
        try:
            output = evaluate(json.loads(args.trace.read_text(encoding="utf-8")))
        except (ValueError, TypeError, KeyError, OSError):
            parser.error("invalid or incomplete synthetic run; record as engineering failure")
    else:
        output = self_test()
    print(json.dumps(output, ensure_ascii=False, indent=2))
