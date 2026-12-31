import json
import unittest
from collections import Counter
from pathlib import Path

from scoring import plain, score

DATA = json.loads((Path(__file__).parent / "texts.json").read_text(encoding="utf-8"))


def found(entry, **values):
    return [{"property": p, "value": v, "confidence": 0.9, "start": entry["text"].index(q), "end": entry["text"].index(q) + len(q), "quote": q} for p, (v, q) in values.items()]


class ScoringTest(unittest.TestCase):

    def test_the_texts_fit_the_object_types(self):
        types = {t["apiName"]: {p["apiName"]: p for p in t["properties"]} for t in DATA["objectTypes"]}
        self.assertEqual(50, len(DATA["texts"]))
        self.assertGreaterEqual(min(Counter(t["language"] for t in DATA["texts"]).values()), 20)
        self.assertEqual(50, len({t["text"] for t in DATA["texts"]}))
        for entry in DATA["texts"]:
            for prop, expected in entry["expected"].items():
                definition = types[entry["objectType"]][prop]
                self.assertIn(expected["quote"], entry["text"])
                if definition["dataType"] == "ENUM":
                    self.assertIn(expected["value"], definition["enumValues"])

    def test_values_are_compared_by_what_they_mean(self):
        for a, b in ((1284.30, 1284.3), (640, 640.0), ("Alder AG", "alder ag."), ("+41 62 555 01 10", "+41625550110"), ({"value": 96, "unit": "°C"}, {"unit": "°C", "value": 96.0})):
            self.assertEqual(plain(a), plain(b))
        for a, b in ((1, 10), (True, False), ("Alder", "Alder AG"), ({"value": 96, "unit": "°C"}, {"value": 96, "unit": "°F"}), ("2026-01-02", "2026-02-01")):
            self.assertNotEqual(plain(a), plain(b))

    def test_precision_and_recall(self):
        entry = {"objectType": "Company", "language": "en", "text": "Alder AG in Bern, 12 people, 1998", "expected": {
            "name": {"value": "Alder AG", "quote": "Alder AG"}, "city": {"value": "Bern", "quote": "Bern"}, "employees": {"value": 12, "quote": "12 people"}}}
        scores, problems = score(entry, found(entry, name=("Alder AG", "Alder AG in Bern"), employees=(1998, "1998"), revenue=(12, "12")))
        total = scores["all"]
        self.assertEqual((1, 2, 2, 1), (total.right, total.wrong, total.missed, total.passages))
        self.assertAlmostEqual(1 / 3, total.precision)
        self.assertAlmostEqual(1 / 3, total.recall)
        self.assertEqual(3, len(problems))
        scores, problems = score(entry, found(entry, name=("Alder AG", "1998")))
        self.assertEqual((1, 0), (scores["all"].right, scores["all"].passages))
        scores, _ = score({**entry, "expected": {}}, [])
        self.assertEqual(0, len(scores))


if __name__ == "__main__":
    unittest.main()
