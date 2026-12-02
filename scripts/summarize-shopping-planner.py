"""Compare three evaluations with the same case IDs, prompts, fixtures and run counts."""
import argparse
import json
import math
from collections import Counter
from pathlib import Path


def load_runs(paths, cases, repeats):
    runs = {}
    expected = {(case, i) for case in cases for i in range(1, repeats + 1)}
    for path in paths:
        data = json.loads(Path(path).read_text(encoding="utf-8"))
        for run in data["runs"]:
            key = (run["case"], run["repetition"])
            if key not in expected or key in runs:
                raise ValueError(f"Unexpected or duplicate run {key} in {path}")
            case = cases[key[0]]
            prompts = [t["q"] for t in case["turns"]]
            actual = [t["question"] for t in run["turns"]]
            interrupted = any("error" in t for t in run["turns"]) and not run["passed"]
            if (data["fixture"] != case["fixture"] or not actual
                    or actual != prompts[:len(actual)] or (actual != prompts and not interrupted)):
                raise ValueError(f"Fixture or turns differ for {key}")
            runs[key] = run
    if set(runs) != expected:
        raise ValueError(f"Missing {sorted(expected - set(runs))}")
    return runs


def metrics(runs):
    turns = [t for r in runs.values() for t in r["turns"]]
    latency = sorted(t["seconds"] for t in turns)
    decisions = []
    endings = []
    recovered = rejected = unnecessary = 0
    for t in turns:
        events = t.get("plannerEvents", [])
        decisions.extend(e for e in events if e["event"] == "decision")
        end = next((e for e in reversed(events) if e["event"] == "end"), None)
        if end:
            endings.append(end)
        if any(e["event"] == "rejected" for e in events):
            rejected += 1
            recovered += bool(t["passed"] and end and end["actor"] == "model")
        unnecessary += t.get("type") == "clarify" and "clarify" not in t["allowed"]
    metered = [d for d in decisions if d.get("inputTokens") is not None and d.get("outputTokens") is not None]
    priced = [d for d in decisions if d.get("estimatedCny") is not None]
    return dict(passed=sum(r["passed"] for r in runs.values()), tasks=len(runs), turns=len(turns),
                failedTurns=sum(not t["passed"] for t in turns), httpErrors=sum("error" in t for t in turns),
                unnecessaryClarifications=unnecessary,
                directAnswerTurns=sum("clarify" not in t["allowed"] for t in turns),
                p50Seconds=latency[math.ceil(.5 * len(latency))-1],
                p95Seconds=latency[math.ceil(.95 * len(latency))-1],
                structuredEnds=len(endings), finalActors=dict(Counter(e["actor"] for e in endings)),
                routerAndPlannerCallsOnTracedTurns=sum(e["calls"] for e in endings) if endings else None,
                toolCallsOnTracedTurns=sum(e["tools"] for e in endings) if endings else None,
                rejectedTurns=rejected if endings else None, modelRecoveredTurns=recovered if endings else None,
                plannerDecisions=len(decisions), meteredDecisions=len(metered),
                plannerInputTokens=sum(d["inputTokens"] for d in metered) if metered else None,
                plannerOutputTokens=sum(d["outputTokens"] for d in metered) if metered else None,
                estimatedPlannerCny=sum(d["estimatedCny"] for d in priced) if priced and len(priced)==len(decisions) else None)


def compare(bank, groups, repeats):
    cases = {case["id"]: case for case in json.loads(Path(bank).read_text(encoding="utf-8"))}
    stats = {}
    per_case = {key: {} for key in cases}
    for name, paths in groups.items():
        runs = load_runs(paths, cases, repeats)
        for (case, _), run in runs.items():
            for turn, step in zip(run["turns"], cases[case]["turns"]):
                turn["allowed"] = step["types"]
        stats[name] = metrics(runs)
        for case in cases:
            per_case[case][name] = sum(r["passed"] for (key, _), r in runs.items() if key == case)
    return dict(repeats=repeats, metrics=stats, passedByCase=per_case)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cases", type=Path, required=True)
    for name in ("fixed", "old", "planner"):
        parser.add_argument("--"+name, nargs="+", type=Path, required=True)
    parser.add_argument("--repeats", type=int, default=3)
    parser.add_argument("--output", type=Path, default=Path("target/agent-eval.json"))
    args = parser.parse_args()
    report = compare(args.cases, {name: getattr(args, name) for name in ("fixed","old","planner")}, args.repeats)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(report, ensure_ascii=False, indent=2)+"\n", encoding="utf-8")
