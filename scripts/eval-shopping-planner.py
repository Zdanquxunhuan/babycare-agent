"""Run independent shopping conversations against an isolated, already running demo store."""
import argparse
import contextlib
import json
import os
import re
import runpy
import time
import uuid
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
Session = runpy.run_path(str(ROOT / "scripts/eval-guide.py"))["Session"]


def planner_events(log, message_id):
    if log is None:
        return []
    events = []
    for line in log:
        _, marker, payload = line.partition("shoppingPlanner=")
        if not marker:
            continue
        try:
            event = json.loads(payload)
        except ValueError:
            continue
        if event.get("turnId") != message_id:
            continue
        # Keep timing, usage, action names and validation outcomes, excluding prompts/tool data.
        fields = ("model", "modelMs", "inputTokens", "outputTokens", "estimatedCny", "priceVersion",
                  "action", "observation", "error", "reason", "calls", "tools", "toolMs")
        detail = event.get("details", {})
        events.append(dict(step=event["stepId"], actor=event["actor"], event=event["event"],
                           operation=event.get("operation"), **{k: detail[k] for k in fields if k in detail}))
    return events


def evaluate(args, log=None):
    bank = json.loads(Path(args.cases).read_text(encoding="utf-8"))
    session = Session(args.url, "direct", os.environ["BABYCARE_DEMO_PASSWORD"])
    if args.only:
        bank = [case for case in bank if re.search(args.only, case["id"])]
    runs = []
    for repetition in range(args.repeats):
        for case in bank:
            if args.fixture != case["fixture"]:
                continue
            chat = session.call("/api/conversations", {})
            result = dict(case=case["id"], repetition=repetition + 1, passed=True, turns=[])
            runs.append(result)
            for step in case["turns"]:
                message = str(uuid.uuid4())
                start = time.monotonic()
                try:
                    if step.get("refresh"):
                        chat = session.call("/api/conversations/" + chat["id"])
                    chat = session.call("/api/conversations/" + chat["id"] + "/messages",
                                        dict(text=step["q"], messageId=message, version=chat["version"]))
                    reply = chat["turns"][-1]["reply"]
                    skus = [row["sku"] for row in reply["products"]]
                    passed = (reply["type"] in step["types"] and
                              all(x in reply["text"] for x in step.get("contains", [])) and
                              all(x not in reply["text"] for x in step.get("excludes", [])) and
                              skus == step.get("skus", skus) and
                              len(skus) == step.get("count", len(skus)) and
                              reply.get("quantity") == step.get("quantity", reply.get("quantity")))
                    obs = dict(type=reply["type"], text=reply["text"], skus=skus, trace=reply["trace"])
                except (OSError, ValueError, KeyError) as exc:
                    passed, obs = False, dict(error=str(exc))
                if log is not None:
                    obs["plannerEvents"] = planner_events(log, message)
                result["turns"].append(dict(question=step["q"], messageId=message, passed=passed,
                                            seconds=round(time.monotonic()-start, 3), **obs))
                result["passed"] &= passed
                if "error" in obs:
                    break
            output = Path(args.output)
            output.parent.mkdir(parents=True, exist_ok=True)
            output.write_text(json.dumps(dict(fixture=args.fixture, runs=runs), ensure_ascii=False, indent=2), encoding="utf-8")
            print(case["id"], "PASS" if result["passed"] else "FAIL", flush=True)
    return bool(runs) and all(r["passed"] for r in runs)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--url", default="http://127.0.0.1:8080")
    parser.add_argument("--cases", default=ROOT / "docs/evaluations/shopping-planner-cases.json")
    parser.add_argument("--fixture", choices=["normal", "shortage"], required=True)
    parser.add_argument("--only", help="Select case IDs by regular expression")
    parser.add_argument("--repeats", type=int, default=1)
    parser.add_argument("--output", default=ROOT / "target/shopping-planner-eval.json")
    parser.add_argument("--trace-log", type=Path, help="Server log of this isolated instance")
    args = parser.parse_args()
    if args.repeats < 1:
        parser.error("--repeats must be positive")
    with (args.trace_log.open(encoding="utf-8") if args.trace_log else contextlib.nullcontext()) as log:
        if log:
            log.seek(0, 2)
        raise SystemExit(0 if evaluate(args, log) else 1)
