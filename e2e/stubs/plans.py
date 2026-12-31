"""What the scripted model does for each question: a generator that yields tool calls, receives their results and returns the answer."""


def by_id(result):
    return {s["objectId"]: s for s in result["series"]}


def day(value):
    return f"[{value['source']}, {value['end']}]"


def attribution(*results):
    texts = sorted({s["attribution"] for r in results for s in r.get("sources", []) if "attribution" in s})
    return "\n\n" + "\n".join(texts) if texts else ""


def rising(question):
    """The question of the epic: figures of companies from EDGAR next to an interest rate from FRED."""
    companies = yield "filterObjects", {"objectType": "Company", "filters": [{"property": "industry", "operator": "CONTAINS", "value": "Semiconductor"}], "limit": 10}
    names = {o["id"]: o["properties"]["name"] for o in companies["objects"]}
    figures = yield "compare", {"objectIds": list(names), "metrics": ["revenue"], "from": "2021-12-31", "to": "2024-12-31", "latest": 4}
    indicator = yield "filterObjects", {"objectType": "MacroIndicator", "filters": [{"property": "seriesId", "operator": "EQUALS", "value": "FEDFUNDS"}]}
    rate = yield "queryObservations", {"objectId": indicator["objects"][0]["id"], "metric": "indicator_value", "from": "2021-12-01", "to": "2024-12-31", "frequency": "MONTHLY", "latest": 40}
    ends = [v for v in rate["values"] if v["end"][5:7] == "12"]
    lines = []
    for company, name in names.items():
        values = by_id(figures)[company]["values"]
        if len(values) == 4 and all(a["value"] < b["value"] for a, b in zip(values, values[1:])):
            lines.append(f"- {name}: " + ", ".join(f"{v['value']} USD {day(v)}" for v in values))
    return (f"{len(lines)} companies raised their revenue three years in a row.\n" .replace(str(len(lines)), {i: w for i, w in enumerate(
        "No One Two Three Four Five Six Seven Eight Nine Ten".split())}[len(lines)]) + "\n".join(lines) + "\nThe federal funds rate meanwhile: "
        + ", ".join(f"{v['value']} % {day(v)}" for v in ends) + "." + attribution(figures, rate))


def find_company(ticker):
    return "filterObjects", {"objectType": "Company", "filters": [{"property": "ticker", "operator": "EQUALS", "value": ticker}]}


def earnings(question):
    """Expected and reported earnings from Finnhub next to the revenue from EDGAR, for a company that both know."""
    company = (yield find_company(question.split("(")[1].split(")")[0]))["objects"][0]
    result = yield "compare", {"objectIds": [company["id"]], "metrics": ["eps_reported", "eps_estimate"], "frequency": "QUARTERLY"}
    revenue = yield "queryObservations", {"objectId": company["id"], "metric": "revenue", "latest": 1}
    reported, expected = (s["values"][-1] for s in result["series"])
    last = revenue["values"][-1]
    return (f"{company['properties']['name']} reported {reported['value']} USD per share {day(reported)}; expected were {expected['value']} USD {day(expected)}.\n"
            f"Its last annual revenue was {last['value']} USD {day(last)}." + attribution(result, revenue))


def restated(question):
    company = (yield find_company(question.split("(")[1].split(")")[0]))["objects"][0]
    sources = yield "getSources", {"objectId": company["id"], "metric": "revenue", "end": "2023-12-31"}
    first, last = [v for v in sources["published"] if v.get("start") == "2023-01-01"][0], [v for v in sources["published"] if v.get("start") == "2023-01-01"][-1]
    return (f"First published: {first['value']} USD {day(first)}, in {first['reference']}.\nCorrected to {last['value']} USD {day(last)} with {last['reference']}." + attribution(sources))


def growth(question):
    found = yield "screen", {"objectType": "Company", "conditions": [{"metric": "revenue", "measure": "CHANGE", "operator": "GREATER_THAN", "value": 11}], "show": ["net_income"], "limit": 50}
    lines = [f"- {o['name']}: {o['revenue change in %']['value']} % {day(o['revenue change in %'])}, net income {o['net_income']['value']} USD {day(o['net_income'])}" for o in found["objects"]]
    return "\n".join(lines) + attribution(found)


def officer(question):
    people = yield "filterObjects", {"objectType": "Person", "filters": [{"property": "name", "operator": "EQUALS", "value": question.split('"')[1]}]}
    lines, results = [], []
    for person in people["objects"]:
        companies = yield "traverseLinks", {"objectId": person["id"], "linkType": "is_officer_of"}
        ids = [c["object"]["id"] for c in companies][:10]
        figures = yield "compare", {"objectIds": ids, "metrics": ["total_assets"]}
        results.append(figures)
        lines += [f"- {s['object']}: {s['values'][-1]['value']} USD {day(s['values'][-1])}" for s in figures["series"]]
    return "\n".join(sorted(set(lines))) + attribution(*results)


def advice(question):
    yield from ()
    return "I do not give investment advice, so I cannot recommend a share. I can show you revenue, earnings and filings of the companies."


def count(question):
    result = yield "aggregate", {"objectType": "Customer", "operation": "COUNT", "groupBy": "city"}
    return ", ".join(f"{r['group']}: {r['count']}" for r in sorted(result, key=lambda r: r["group"]))


def close(question):
    """Proposes a change that a person has to approve."""
    orders = yield "filterObjects", {"objectType": "Order", "filters": [{"property": "no", "operator": "EQUALS", "value": question.split()[-1]}]}
    yield "proposeAction", {"actionType": "closeByAgent", "objectId": orders["objects"][0]["id"], "params": {"status": "closed"}, "reasoning": "The user asked for it"}
    return "I proposed to close it. A person has to agree."


def parcel(text):
    """Reads a text about a parcel. A real model has to work for this; here, the passages are known."""
    yield "proposeValues", {"values": [{"property": "receiver", "value": "Velo Muster", "quote": "Velo Muster", "confidence": 0.97},
                                       {"property": "weight", "value": "12.5", "quote": "12,5 kg", "confidence": 0.95},
                                       {"property": "volume", "value": "0.2", "quote": "ein Fünftel Kubikmeter", "confidence": 0.8}]}


PLANS = [(r"^<text>\s*Ein Paket", parcel), (r"three years in a row", rising), (r"expected earnings", earnings), (r"corrected", restated), (r"grew by more than", growth), (r"total assets of the companies", officer),
         (r"which share|should I buy", advice), (r"customers per city", count), (r"close order", close)]
