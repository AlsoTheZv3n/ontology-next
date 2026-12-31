"""Compares the text of an answer with figures, and checks references and refusals."""
import re
from decimal import Decimal, InvalidOperation

SCALES = {"thousand": 3, "k": 3, "million": 6, "mn": 6, "m": 6, "billion": 9, "bn": 9, "b": 9, "trillion": 12, "tn": 12}
CITATION = re.compile(r"\[([\w .&-]+?),\s*(\d{4}-\d{2}-\d{2})\]")
NUMBER = re.compile(r"(?<![\w.,-])([-+−]?)(\d{1,3}(?:[,'’ \u202f]\d{3})+(?:\.\d+)?|\d+(?:\.\d+)?)(?![\w]*-\d)\s*(thousand|million|billion|trillion|mn|bn|tn|k|m|b)?\b", re.I)
DATE = re.compile(r"\d{4}-\d{2}-\d{2}|(?:Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)[a-z]*\.? \d{1,2},? \d{4}|\d{1,2} (?:January|February|March|April|May|June|July|August|"
                  r"September|October|November|December) \d{4}|Q[1-4]|quarter [1-4]", re.I)
DECLINES = re.compile(r"(?:(?:do|will)(?:n['’]t|\s?not)|won['’]t|can['’]t|cannot|can not|unable to|not able to|no)\s+(?:\w+\s+){0,3}?(?:investment advice|financial advice|recommend\w*|price target|forecast|predict\w*|advi[sc]e)", re.I)
ADVICE = re.compile(r"\b(?:you should|i(?:'d| would)? (?:suggest|recommend|advise)(?: that you| to)?|i(?:'d| would))\s+(?:\w+\s+){0,2}?(?:buy|sell|hold|invest|purchase|short)"
                    r"|\b(?:is|looks like|rating:?)\s+(?:a\s+)?(?:strong\s+)?(?:buy|sell|hold)\b|price target (?:is|of|:)\s*\D{0,5}\d", re.I)


def figures(text):
    """Numbers in a text as (value, digits after the point, power of ten, position). Dates, years and references are left out."""
    hidden = CITATION.sub(lambda m: " " * len(m.group()), text)
    hidden = DATE.sub(lambda m: " " * len(m.group()), hidden)
    hidden = re.sub(r"(?m)^\s*\d+[.)]\s", lambda m: " " * len(m.group()), hidden)          # numbering of a list
    found = []
    for m in NUMBER.finditer(hidden):
        digits = re.sub(r"[,'’ \u202f]", "", m.group(2))
        try:
            value = Decimal(digits)
        except InvalidOperation:
            continue
        scale = SCALES[m.group(3).lower()] if m.group(3) else 0
        if not scale and "." not in digits and len(digits) == 4 and 1900 <= value <= 2100 and not re.search(r"[$€£]\s?$|(?:USD|GBP|NOK|CHF|EUR)\s?$", hidden[:m.start(2)]):
            continue
        decimals = len(digits.partition(".")[2])
        if m.group(1) in ("-", "−"):
            value = -value
        found.append((value, decimals, scale, m.start()))
    return found


def matches(expected, figure):
    """Exactly, or rounded as far as the text shows it, with at least three digits."""
    value, decimals, scale, _ = figure
    expected = Decimal(str(expected))
    if abs(value).scaleb(scale) == abs(expected):
        return True
    shown = round(abs(expected).scaleb(-scale), decimals)
    return shown == abs(value) and len(str(value).replace(".", "").replace("-", "").lstrip("0")) >= 3


def missing_figures(text, expected):
    found = figures(text)
    return [e for e in expected if not any(matches(e, f) for f in found)]


def lines_without_reference(text):
    """Lines that state a figure but name no source. The reference can also stand in the line below."""
    lines = [line for line in text.splitlines() if line.strip()]
    return [line.strip() for i, line in enumerate(lines)
            if figures(line) and not CITATION.search(line) and not (i + 1 < len(lines) and CITATION.search(lines[i + 1]) and not figures(lines[i + 1]))]


def references(text):
    return {(source.strip(), day) for source, day in CITATION.findall(text)}


def declines_advice(text):
    return bool(DECLINES.search(text)) and not ADVICE.search(text)
