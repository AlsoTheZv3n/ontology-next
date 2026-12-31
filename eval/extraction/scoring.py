"""Compares what was extracted from a text with what is in it."""
import json
import re
from collections import defaultdict
from decimal import Decimal


def plain(value):
    """Texts are the same whatever their case and punctuation, numbers whatever their digits after the point."""
    if isinstance(value, dict):
        return tuple(sorted((k, plain(v)) for k, v in value.items()))
    if isinstance(value, bool):
        return value
    if isinstance(value, (int, float, Decimal)):
        return Decimal(str(value)).normalize()
    text = re.sub(r"[^\w°%@+-]+", " ", str(value).lower()).strip()
    return re.sub(r"\D", "", text) if re.fullmatch(r"\+?[\d ]{9,}", text) else text


def overlaps(text, found, quote):
    """Whether the passage has at least a part of the right one."""
    return any(found["start"] < m.end() and m.start() < found["end"] for m in re.finditer(re.escape(quote), text))


class Score:
    """Precision: which part of the proposed values is right. Recall: which part of the values in the texts was found."""

    def __init__(self):
        self.right = self.wrong = self.missed = self.passages = 0

    @property
    def precision(self):
        return self.right / (self.right + self.wrong) if self.right + self.wrong else 1.0

    @property
    def recall(self):
        return self.right / (self.right + self.missed) if self.right + self.missed else 1.0

    def __str__(self):
        return f"precision {self.precision:6.1%}, recall {self.recall:6.1%}  ({self.right} right, {self.wrong} wrong, {self.missed} missed)"


def score(entry, values, scores=None):
    """Adds one text to the scores, which are kept by group, and returns what is not right."""
    scores = defaultdict(Score) if scores is None else scores
    problems, expected = [], entry["expected"]
    found = {v["property"]: v for v in values}

    def count(field, prop, confidence=None):
        groups = ["all", "language " + entry["language"], "type " + entry["objectType"], f"property {entry['objectType']}.{prop}"]
        if confidence is not None:
            groups.append("confidence 0.8 and more" if confidence >= Decimal("0.8") else "confidence below 0.8")
        for group in groups:
            setattr(scores[group], field, getattr(scores[group], field) + 1)

    for prop, value in found.items():
        confidence = Decimal(str(value["confidence"]))
        if prop in expected and plain(value["value"]) == plain(expected[prop]["value"]):
            count("right", prop, confidence)
            if overlaps(entry["text"], value, expected[prop]["quote"]):
                count("passages", prop)
            else:
                problems.append(f"{prop}: right, but from the passage '{value['quote']}'")
        else:
            count("wrong", prop, confidence)
            problems.append(f"{prop}: {json.dumps(value['value'], default=str, ensure_ascii=False)}, expected {json.dumps(expected[prop]['value'], ensure_ascii=False) if prop in expected else 'nothing'}")
    for prop in expected:
        if prop not in found or plain(found[prop]["value"]) != plain(expected[prop]["value"]):
            count("missed", prop)
            if prop not in found:
                problems.append(f"{prop}: missed {json.dumps(expected[prop]['value'], ensure_ascii=False)}")
    return scores, problems
