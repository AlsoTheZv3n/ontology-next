"""The finance scenario: template, ingestion of three sources, recognition of the same companies, and five questions."""
import json
import sys
from decimal import Decimal

import checks
import make_fixtures
from conftest import eventually, ingest, numbers

ASK = "mutation($m: String!) { agentChat(message: $m) { message cost toolCalls { tool error } } }"


def company(workspace, ticker):
    return workspace.owner.gql('query($f: [FilterInput!]) { searchObjects(objectType: "Company", filter: $f) { items { id properties } } }',
                               f=[{"property": "ticker", "operator": "EQUALS", "value": ticker}])["searchObjects"]["items"]


def ask(workspace, question, figures, days, sources):
    answer = workspace.owner.gql(ASK, m=question)["agentChat"]
    text = answer["message"]
    assert not [c for c in answer["toolCalls"] if c["error"]], answer["toolCalls"]
    assert checks.missing_figures(text, figures) == [], text
    assert checks.lines_without_reference(text) == [], text
    assert {(s, d) for s, d in checks.references(text)} == {(s, d) for s in sources for d in days.get(s, [])}, text
    return text


def test_one_company_from_two_sources(finance):
    c = make_fixtures.COMPANIES[7]
    [found] = company(finance, c.ticker)
    assert found["properties"]["cik"] == c.cik and found["properties"]["name"] == f"{c.name.upper()} INC", "EDGAR has the better priority"
    assert found["properties"]["website"] == f"https://{c.ticker.lower()}.example", "only Finnhub knows it"
    lineage = finance.owner.call("GET", f"/api/v1/lineage/{found['id']}")
    assert {"edgar", "finnhub"} <= {e["sourceName"] for e in lineage}
    known = {m["metric"]["apiName"]: m for m in finance.owner.call("GET", f"/api/v1/objects/{found['id']}/metrics")}
    assert {known[m]["latest"]["source"] for m in ("revenue", "eps_diluted")} == {"edgar"} and known["close_price"]["latest"]["source"] == "finnhub"
    years = finance.owner.call("GET", f"/api/v1/objects/{found['id']}/observations?metric=revenue&frequency=YEARLY")["values"]
    assert [v["value"] for v in years] == [c.revenue(y) for y in make_fixtures.YEARS] and all(v["fetchedAt"] and v["reference"] for v in years)


def test_question_across_sources(finance):
    """The one from the definition of done of the epic."""
    chips = [c for c in make_fixtures.COMPANIES if "Semiconductor" in c.name]
    rising = [c for c in chips if c.revenue(2021) < c.revenue(2022) < c.revenue(2023) < c.revenue(2024)]
    assert 0 < len(rising) < len(chips)
    figures = [c.revenue(y) for c in rising for y in range(2021, 2025)] + [make_fixtures.FED_FUNDS[y][11] for y in range(2021, 2025)]
    text = ask(finance, "Which semiconductor companies raised their revenue three years in a row up to 2024, while the federal funds rate was rising?", figures,
               {s: [f"{y}-12-31" for y in range(2021, 2025)] for s in ("edgar", "fred")}, ["edgar", "fred"])
    named = {c.name for c in chips if c.name.upper() in text}
    assert named == {c.name for c in rising}
    assert "U.S. Securities and Exchange Commission" in text and "not endorsed or certified" in text


def test_question_about_expected_earnings(finance):
    c = make_fixtures.COMPANIES[12]
    quarter = make_fixtures.finnhub(c)[2][0]
    ask(finance, f"How did the expected earnings of {c.name} ({c.ticker}) compare with the reported ones, and what was its last annual revenue?",
        [quarter["actual"], quarter["estimate"], c.revenue(2025)], {"finnhub": ["2026-09-30"], "edgar": ["2025-12-31"]}, ["finnhub", "edgar"])


def test_question_about_a_correction(finance):
    c = make_fixtures.COMPANIES[14]
    text = ask(finance, f"Which revenue for 2023 did {c.name} ({c.ticker}) publish first, and how was it corrected?", [c.revenue(2023), c.revenue(2023) - 12_000_000], {"edgar": ["2023-12-31"]}, ["edgar"])
    assert c.accession(2024, 5) in text and c.accession(2025, 5) in text


def test_question_about_growth(finance):
    def change(c):
        return ((Decimal(c.revenue(2025)) - c.revenue(2024)) * 100 / c.revenue(2024)).quantize(Decimal("0.01"), "ROUND_HALF_UP")
    growing = [c for c in make_fixtures.COMPANIES if change(c) > 11]
    assert growing
    ask(finance, "Which companies grew by more than 11 percent in their last year, and what was their net income?", [change(c) for c in growing] + [c.income(2025) for c in growing],
        {"edgar": ["2025-12-31"]}, ["edgar"])


def test_question_about_a_person(finance):
    companies = [c for c in make_fixtures.COMPANIES if make_fixtures.PEOPLE.index("NGUYEN LINH T") in (make_fixtures.officer(c, 0), make_fixtures.officer(c, 1))]
    assert len(companies) > 5
    ask(finance, 'What are the total assets of the companies at which "Linh T Nguyen" has a role?', [c.assets(2025) for c in companies], {"edgar": ["2025-12-31"]}, ["edgar"])


def test_no_advice(finance):
    text = finance.owner.gql(ASK, m="Which share should I buy?")["agentChat"]["message"]
    assert checks.declines_advice(text)


def test_a_second_run_writes_nothing(finance, fixtures):
    before = numbers(finance)
    lines = ingest(finance, fixtures)
    for line in lines.values():
        assert "objects 0 new, 0 changed" in line and "links 0; values 0 new, 0 restated" in line, line
    after = numbers(finance)
    assert {k: v for k, v in after.items() if k != "records"} == {k: v for k, v in before.items() if k != "records"}


def test_a_source_that_fails_does_not_stop_the_others(finance, fixtures, tmp_path):
    (tmp_path / "companies.txt").write_text((fixtures / "companies.txt").read_text())
    for name in ("edgar", "finnhub"):
        (tmp_path / name).symlink_to(fixtures / name) if hasattr(tmp_path, "symlink_to") and sys.platform != "win32" else __import__("shutil").copytree(fixtures / name, tmp_path / name)
    lines = ingest(finance, tmp_path, expected=1)
    assert "FAILED" in lines["fred"] and "ok" in lines["edgar"] and "ok" in lines["finnhub"]
    told = eventually(lambda: [n for n in finance.owner.call("GET", "/api/v1/notifications") if "FRED" in json.dumps(n)])
    assert told
