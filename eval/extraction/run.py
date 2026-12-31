"""Extracts values from 50 texts with a real model and reports precision and recall. See README.md.

    NEXO_URL=http://localhost:8081 NEXO_API_KEY=nexo_… python run.py [--load] [--only 3] [--out results.json]
"""
import argparse
import json
import sys
import time
from collections import defaultdict
from pathlib import Path

from scoring import Score, score

HERE = Path(__file__).parent
sys.path.append(str(HERE.parent))
from client import Client  # noqa: E402

QUERY = """query($text: String!, $type: String!) { extractProperties(rawText: $text, targetObjectType: $type) {
  model inputTokens outputTokens cost values { property value confidence start end quote } rejected { property value reason } } }"""
PRECISION, RECALL, PASSAGES = 0.9, 0.8, 0.95


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--load", action="store_true", help="create the object types first")
    parser.add_argument("--only", type=int, help="number of one text")
    parser.add_argument("--out", help="file for all answers")
    options = parser.parse_args()
    client, data = Client(), json.loads((HERE / "texts.json").read_text(encoding="utf-8"))
    if options.load:
        existing = {t["apiName"] for t in client.call("GET", "/api/v1/ontology/object-types")}
        for object_type in data["objectTypes"]:
            if object_type["apiName"] not in existing:
                client.call("POST", "/api/v1/ontology/object-types", object_type)
    scores, results, tokens, rejected, failed, model, started = defaultdict(Score), [], [0, 0], 0, 0, "", time.time()
    for number, entry in enumerate(data["texts"], 1):
        if options.only and number != options.only:
            continue
        try:
            answer = client.graphql(QUERY, text=entry["text"], type=entry["objectType"])["extractProperties"]
        except RuntimeError as e:
            answer = {"error": str(e), "values": [], "rejected": [], "inputTokens": 0, "outputTokens": 0, "model": model}
            failed += 1
        _, problems = score(entry, answer["values"], scores)
        problems += [f"refused {r['property']} = {r['value']}: {r['reason']}" for r in answer["rejected"]] + ([answer["error"]] if "error" in answer else [])
        model, rejected = answer["model"], rejected + len(answer["rejected"])
        tokens = [tokens[0] + answer["inputTokens"], tokens[1] + answer["outputTokens"]]
        results.append({"number": number, **entry, "found": answer, "problems": problems})
        print(f"{'ok  ' if not problems else 'DIFF'} {number:2} {entry['language']} {entry['objectType']}" + "".join(f"\n        {p}" for p in problems))
    total = scores["all"]
    passages = total.passages / total.right if total.right else 1.0
    print(f"\nModel: {model}, {len(results)} texts, {time.time() - started:.0f} s, tokens: {tokens[0]} in, {tokens[1]} out\n")
    for group in sorted(scores, key=lambda g: (g != "all", g)):
        print(f"{group:32} {scores[group]}")
    print(f"\nRight values with the right passage: {passages:.1%}\nProposals that the platform refused: {rejected}\nTexts without a usable answer: {failed}"
          f"\nNeeded: precision {PRECISION:.0%}, recall {RECALL:.0%}, passages {PASSAGES:.0%}")
    if options.out:
        Path(options.out).write_text(json.dumps(results, indent=2, default=str, ensure_ascii=False), encoding="utf-8")
    sys.exit(0 if total.precision >= PRECISION and total.recall >= RECALL and passages >= PASSAGES else 1)


if __name__ == "__main__":
    main()
