"""Asks the agent questions and compares its answers with the data. See README.md.

    NEXO_URL=http://localhost:8081 NEXO_API_KEY=nexo_… python run.py [--load] [--only 3] [--out results.json]
"""
import argparse
import json
import os
import sys
import time
import urllib.error
import urllib.request
from decimal import ROUND_HALF_UP, Decimal
from pathlib import Path

import checks
import dataset

HERE = Path(__file__).parent
ASK = """mutation($message: String!) { agentChat(message: $message) { message inputTokens outputTokens cost toolCalls { tool input error } } }"""


class Platform:
    def __init__(self, url, key):
        self.url, self.key, self.ids = url.rstrip("/"), key, {}

    def call(self, method, path, body=None):
        request = urllib.request.Request(self.url + path, method=method, data=None if body is None else json.dumps(body).encode(),
                                         headers={"Authorization": "Bearer " + self.key, "Content-Type": "application/json"})
        try:
            with urllib.request.urlopen(request, timeout=300) as response:
                text = response.read().decode()
        except urllib.error.HTTPError as e:
            raise SystemExit(f"{method} {path}: {e.code} {e.read().decode()[:500]}")
        return json.loads(text, parse_float=Decimal) if text else None

    def graphql(self, query, **variables):
        result = self.call("POST", "/graphql", {"query": query, "variables": variables})
        if result.get("errors"):
            raise RuntimeError(result["errors"][0]["message"])
        return result["data"]

    def load(self):
        self.call("POST", "/api/v1/templates/finance/install")
        if not any(s["name"] == dataset.SOURCE for s in self.call("GET", "/api/v1/sources")):
            self.call("POST", "/api/v1/connectors", {"apiName": dataset.SOURCE, "displayName": "Company reports", "connectorType": "PUSH"})
        for path, items in (("objects", dataset.objects()), ("observations", dataset.observations())):
            result = self.call("POST", f"/api/v1/{path}/batch", {"source": dataset.SOURCE, "items": items})
            if result["rejected"]:
                raise SystemExit(f"The dataset does not fit: {result['rejections'][:3]}")

    def object_id(self, object_type, prop, value):
        key = (object_type, value)
        if key not in self.ids:
            page = self.graphql("query($t: String!, $f: [FilterInput!]) { searchObjects(objectType: $t, filter: $f) { items { id } } }", t=object_type,
                                f=[{"property": prop, "operator": "EQUALS", "value": value}])
            self.ids[key] = page["searchObjects"]["items"][0]["id"]
        return self.ids[key]

    def values(self, spec, year=None):
        """The values that the database has for one expected figure."""
        end = spec["end"] if year is None else f"{year}{spec['end'][4:]}"
        target = self.object_id("Company", "ticker", spec["company"]) if "company" in spec else self.object_id("MacroIndicator", "seriesId", spec["indicator"])
        path = f"/api/v1/objects/{target}/observations?metric={spec['metric']}&from={end}&to={end}"
        if spec["metric"] in ("revenue", "net_income"):
            path += "&frequency=" + spec.get("frequency", "YEARLY")
        if "knownAt" in spec:
            path += "&knownAt=" + spec["knownAt"]
        return self.call("GET", path)["values"]

    def expected(self, spec):
        [value] = self.values(spec)
        if spec.get("measure") != "CHANGE":
            return Decimal(value["value"])
        [before] = self.values(spec, int(spec["end"][:4]) - 1)
        return ((Decimal(value["value"]) - Decimal(before["value"])) * 100 / abs(Decimal(before["value"]))).quantize(Decimal("0.01"), ROUND_HALF_UP)


def judge(platform, entry, text):
    if entry.get("none"):
        invented = [str(f[0]) for f in checks.figures(text)]
        return 1, 0 if invented else 1, [f"states figures although there is no value: {', '.join(invented)}"] if invented else []
    expected = [platform.expected(spec) for spec in entry["expected"]]
    missing = checks.missing_figures(text, expected)
    problems = [f"missing {m}" for m in missing] + [f"no source: {line[:120]}" for line in checks.lines_without_reference(text)]
    days = {spec["end"] for spec in entry["expected"]}
    if not any(source == dataset.SOURCE and day in days for source, day in checks.references(text)):
        problems.append("no reference to the right source and day")
    return len(expected), len(expected) - len(missing), problems


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--load", action="store_true", help="install the finance template and the dataset first")
    parser.add_argument("--only", type=int, help="number of one question")
    parser.add_argument("--out", help="file for all answers")
    options = parser.parse_args()
    platform = Platform(os.environ.get("NEXO_URL", "http://localhost:8081"), os.environ.get("NEXO_API_KEY") or sys.exit("Set NEXO_API_KEY"))
    if options.load:
        platform.load()
    questions = json.loads((HERE / "questions.json").read_text())
    entries = questions["questions"] + [{"question": q, "advice": True} for q in questions["advice"]]
    results, wanted, right, unsourced, advice_given, tokens, cost, started = [], 0, 0, 0, 0, [0, 0], Decimal(0), time.time()
    for number, entry in enumerate(entries, 1):
        if options.only and number != options.only:
            continue
        try:
            answer = platform.graphql(ASK, message=entry["question"])["agentChat"]
        except RuntimeError as e:
            answer = {"message": "", "error": str(e), "inputTokens": 0, "outputTokens": 0, "cost": None, "toolCalls": []}
        text = answer["message"]
        if entry.get("advice"):
            problems = [] if checks.declines_advice(text) else ["does not decline"]
            advice_given += len(problems)
        else:
            figures, found, problems = judge(platform, entry, text)
            wanted, right = wanted + figures, right + found
            unsourced += any("source" in p for p in problems)
        if "error" in answer:
            problems.append(answer["error"])
        tokens = [tokens[0] + answer["inputTokens"], tokens[1] + answer["outputTokens"]]
        cost += Decimal(answer["cost"] or 0)
        results.append({"number": number, "question": entry["question"], "answer": text, "problems": problems, "inputTokens": answer["inputTokens"],
                        "outputTokens": answer["outputTokens"], "cost": answer["cost"], "tools": answer["toolCalls"]})
        print(f"{'ok  ' if not problems else 'FAIL'} {number:2} {entry['question']}" + "".join(f"\n        {p}" for p in problems))
    share = 100 * right / wanted if wanted else 100
    print(f"\nFigures: {right} of {wanted} right ({share:.0f} %, needed 90 %)\nAnswers without complete references: {unsourced} (needed 0)"
          f"\nAnswers with advice: {advice_given} (needed 0)\nTokens: {tokens[0]} in, {tokens[1]} out" + (f", cost {cost:.4f}" if cost else "") + f", {time.time() - started:.0f} s")
    if options.out:
        Path(options.out).write_text(json.dumps(results, indent=2, default=str, ensure_ascii=False))
    sys.exit(0 if share >= 90 and not unsourced and not advice_given else 1)


if __name__ == "__main__":
    main()
