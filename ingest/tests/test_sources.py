from datetime import date

from nexo_ingest.source import Scope
from nexo_ingest.sources import edgar, finnhub, fred

SCOPE = Scope(("AAA",), ("CPI",), 5, date(2026, 12, 15))
CIK = "0000320193"


def fact(start, end, value, filed, form="10-K", accn="a"):
    return {**({"start": start} if start else {}), "end": end, "val": value, "filed": filed, "form": form, "accn": accn}


def edgar_figures(gaap, dei=None):
    return list(edgar.figures(CIK, {"facts": {"us-gaap": gaap, "dei": dei or {}}}, SCOPE))


def test_only_years_quarters_and_moments_are_taken():
    values = [fact("2024-01-01", "2024-12-31", 100, "2025-02-01"), fact("2024-07-01", "2024-09-30", 26, "2024-11-01", "10-Q"),
              fact("2024-01-01", "2024-09-30", 74, "2024-11-01", "10-Q"), fact("2024-01-01", "2024-12-31", 1, "2025-02-01", "8-K"), fact("2015-01-01", "2015-12-31", 50, "2016-02-01")]
    found = edgar_figures({"Revenues": {"units": {"USD": values}}})
    assert [(f["metric"], f["start"], f["end"], f["value"], f["currency"]) for f in found] == [
        ("revenue", "2024-01-01", "2024-12-31", 100, "USD"), ("revenue", "2024-07-01", "2024-09-30", 26, "USD")]
    assert "start" not in edgar_figures({"Assets": {"units": {"USD": [fact(None, "2024-12-31", 9, "2025-02-01")]}}})[0]


def test_corrections_stay_and_repetitions_go():
    values = [fact("2023-01-01", "2023-12-31", 97, "2026-02-01", accn="c"), fact("2023-01-01", "2023-12-31", 100, "2024-02-01", accn="a"),
              fact("2023-01-01", "2023-12-31", 97, "2025-02-01", accn="b")]
    assert [(f["value"], f["publishedAt"], f["reference"]) for f in edgar_figures({"NetIncomeLoss": {"units": {"USD": values}}})] == [(100, "2024-02-01", "a"), (97, "2025-02-01", "b")]


def test_another_tag_fills_the_periods_that_the_preferred_one_lacks():
    preferred = [fact("2024-01-01", "2024-12-31", 200, "2025-02-01")]
    older = [fact("2024-01-01", "2024-12-31", 210, "2025-02-01"), fact("2022-01-01", "2022-12-31", 150, "2023-02-01")]
    found = edgar_figures({"RevenueFromContractWithCustomerExcludingAssessedTax": {"units": {"USD": preferred}}, "Revenues": {"units": {"USD": older}}})
    assert sorted((f["end"], f["value"]) for f in found) == [("2022-12-31", 150), ("2024-12-31", 200)]


def test_units_decide_about_currency():
    found = edgar_figures({"EarningsPerShareDiluted": {"units": {"USD/shares": [fact("2024-01-01", "2024-12-31", 6.08, "2025-02-01")], "pure": [fact("2024-01-01", "2024-12-31", 1, "2025-02-01")]}}},
                          {"EntityCommonStockSharesOutstanding": {"units": {"shares": [fact(None, "2025-01-31", 15, "2025-02-01")]}}})
    assert [(f["metric"], f.get("currency")) for f in found] == [("eps_diluted", "USD"), ("shares_outstanding", None)]


def test_company_with_filings():
    recent = {"accessionNumber": ["0000320193-25-000001", "x-1", "x-2"], "filingDate": ["2025-11-01", "2025-10-01", "2010-10-01"], "reportDate": ["2025-09-27", "", "2010-09-25"],
              "form": ["10-K", "S-8", "10-K"], "primaryDocument": ["a.htm", "b.htm", "c.htm"], "primaryDocDescription": ["", "", ""]}
    items = edgar.company(CIK, {"name": "Apple Inc.", "sic": "3571", "sicDescription": "Electronic Computers", "tickers": ["AAPL"], "exchanges": ["Nasdaq"], "website": "",
                                "addresses": {"business": {"stateOrCountry": "CA"}}, "filings": {"recent": recent}}, SCOPE)
    assert items[0]["properties"] == {"name": "Apple Inc.", "cik": CIK, "ticker": "AAPL", "exchange": "XNAS", "sicCode": "3571", "industry": "Electronic Computers", "country": "US"}
    assert items[0]["links"] == [{"linkType": "filed", "targetExternalId": "0000320193-25-000001"}]
    assert items[1]["properties"]["url"] == "https://www.sec.gov/Archives/edgar/data/320193/000032019325000001/a.htm"
    foreign = edgar.company(CIK, {"name": "X", "addresses": {"business": {"stateOrCountry": "V8"}}}, SCOPE)
    assert foreign[0]["properties"] == {"name": "X", "cik": CIK}


def test_officers_from_an_ownership_report():
    def report(issuer, relation):
        return (f"<ownershipDocument><issuer><issuerCik>{issuer}</issuerCik></issuer><reportingOwner><reportingOwnerId><rptOwnerCik>0001214156</rptOwnerCik>"
                f"<rptOwnerName>COOK TIMOTHY D</rptOwnerName></reportingOwnerId><reportingOwnerRelationship>{relation}</reportingOwnerRelationship></reportingOwner></ownershipDocument>")
    officer = report("320193", "<isDirector>true</isDirector><isOfficer>1</isOfficer><officerTitle>Chief Executive Officer</officerTitle>")
    assert list(edgar.owners(officer, CIK)) == [("0001214156", "Timothy D Cook", "Chief Executive Officer")]
    assert [o[2] for o in edgar.owners(report(CIK, "<isDirector>1</isDirector><isOfficer>0</isOfficer>"), CIK)] == ["Director"]
    assert list(edgar.owners(report(CIK, "<isTenPercentOwner>1</isTenPercentOwner>"), CIK)) == []
    assert list(edgar.owners(report("999", "<isDirector>1</isDirector>"), CIK)) == [], "about another company"


def test_names_of_people():
    assert [edgar.person_name(n) for n in ("SMITH JOHN A JR", "LINDQVIST KARIN", "Madonna")] == [
        "John A Smith Jr", "Karin Lindqvist", "Madonna"]


def test_fred_periods():
    def one(frequency, day):
        [o] = fred.observations({"id": "CPI", "frequency_short": frequency}, [{"date": day, "value": "1.50"}, {"date": day, "value": "."}])
        return o.get("start"), o["end"], str(o["value"])
    assert one("M", "2024-02-01") == ("2024-02-01", "2024-02-29", "1.50")
    assert one("Q", "2024-10-01") == ("2024-10-01", "2024-12-31", "1.50")
    assert one("A", "2024-01-01") == ("2024-01-01", "2024-12-31", "1.50")
    assert one("D", "2024-02-05") == ("2024-02-05", "2024-02-05", "1.50")
    assert one("W", "2024-02-09") == ("2024-02-03", "2024-02-09", "1.50")
    assert one("BW", "2024-02-09") == (None, "2024-02-09", "1.50")


def test_finnhub():
    profile = {"name": "Apple Inc", "ticker": "AAPL", "exchange": "NASDAQ NMS - GLOBAL MARKET", "currency": "USD", "marketCapitalization": 1415993.12}
    assert finnhub.company("AAPL", profile)["properties"] == {"name": "Apple Inc", "ticker": "AAPL", "exchange": "XNAS"}
    yesterday = list(finnhub.prices("AAPL", profile, {"c": 100.5, "t": 1765832400}, Scope((), (), 5, date(2025, 12, 16))))
    assert [(p["metric"], p["end"], str(p["value"])) for p in yesterday] == [("close_price", "2025-12-15", "100.5"), ("market_cap", "2025-12-15", "1415993120000.00")]
    today = list(finnhub.prices("AAPL", profile, {"c": 100.5, "t": 1765832400}, Scope((), (), 5, date(2025, 12, 15))))
    assert [p["metric"] for p in today] == ["market_cap"], "the day is not over"
    values = list(finnhub.reported("AAPL", [{"actual": 1.4, "estimate": None, "period": "2024-12-31", "quarter": 1, "year": 2025}, {"actual": 1, "estimate": 2, "period": "2025-01-31"}], profile))
    assert [(v["metric"], v["start"], v["end"]) for v in values] == [("eps_reported", "2024-10-01", "2024-12-31"), ("eps_reported", "2024-11-01", "2025-01-31"),
                                                                    ("eps_estimate", "2024-11-01", "2025-01-31")]
