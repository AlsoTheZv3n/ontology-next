"""Answers of SEC EDGAR, FRED and Finnhub for 50 invented companies, in the format of the real ones.

    python make_fixtures.py <directory>          then: nexo-ingest --replay <directory>

Real answers can be recorded with ``nexo-ingest --record <directory>``. They are not part of this repository: EDGAR wants to know
who asks, and FRED and Finnhub need personal keys. The scenario therefore uses invented figures with known results.
"""
from __future__ import annotations

import calendar
import json
import sys
from datetime import date, timedelta
from pathlib import Path

from nexo_ingest.http import recording_name

YEARS = range(2020, 2026)          # financial years with a report
TODAY = date(2026, 12, 15)
FIRST = ["Alder", "Birch", "Cedar", "Dogwood", "Elm", "Fir", "Ginkgo", "Hazel", "Ironwood", "Juniper"]
SECOND = [("Energy", "4911", "Electric Services"), ("Foods", "2000", "Food & Kindred Products"), ("Semiconductor", "3674", "Semiconductors & Related Devices"),
          ("Health", "2834", "Pharmaceutical Preparations"), ("Logistics", "4213", "Trucking (No Local)")]
PEOPLE = ["NGUYEN LINH T", "OKAFOR CHIDI", "SMITH JOHN A JR", "LINDQVIST KARIN", "MORALES DIEGO R", "TANAKA YUKI", "WEBER ANNA", "PATEL ROHAN K"]
#: Monthly, in percent. It rises from 2022 to 2023 and falls from the end of 2024 on.
FED_FUNDS = {2020: [1.58, 1.58, 0.65] + [0.05] * 4 + [0.10] + [0.09] * 4, 2021: [0.09, 0.08, 0.07, 0.07, 0.06, 0.08, 0.10, 0.09, 0.08, 0.08, 0.08, 0.08],
             2022: [0.08, 0.08, 0.20, 0.33, 0.77, 1.21, 1.68, 2.33, 2.56, 3.08, 3.78, 4.10], 2023: [4.33, 4.57, 4.65, 4.83, 5.06, 5.08, 5.12] + [5.33] * 5,
             2024: [5.33] * 8 + [5.13, 4.83, 4.64, 4.48], 2025: [4.33] * 8 + [4.22, 4.09, 3.88, 3.72], 2026: [3.64] * 11}
SERIES = {"FEDFUNDS": ("Federal Funds Effective Rate", "Percent", "M"), "CPIAUCSL": ("Consumer Price Index for All Urban Consumers", "Index 1982-1984=100", "M"),
          "UNRATE": ("Unemployment Rate", "Percent", "M"), "GDPC1": ("Real Gross Domestic Product", "Billions of Chained 2017 Dollars", "Q"), "DGS10": ("10-Year Treasury Yield", "Percent", "D"),
          "DGS2": ("2-Year Treasury Yield", "Percent", "D"), "PAYEMS": ("All Employees, Total Nonfarm", "Thousands of Persons", "M"), "INDPRO": ("Industrial Production: Total Index", "Index 2017=100", "M"),
          "M2SL": ("M2", "Billions of Dollars", "M"), "HOUST": ("New Privately-Owned Housing Units Started", "Thousands of Units", "M")}


class Company:
    def __init__(self, i: int) -> None:
        self.i = i
        kind, self.sic, self.sic_text = SECOND[i % 5]
        self.name = f"{FIRST[i // 5]} {kind}"
        self.ticker = FIRST[i // 5][:2].upper() + kind[:2].upper()
        self.cik = f"{90_000_001 + i:010}"
        self.nasdaq = i % 2 == 0

    def revenue(self, year: int) -> int:
        """Every third company grows in each year, the others have one weaker year."""
        value = (400 + 37 * self.i) * 1_000_000
        for y in range(2021, year + 1):
            shrinks = self.i % 3 != 0 and y == 2021 + self.i % 5
            value = value * (955 if shrinks else 1040 + (self.i * 7 + y) % 90) // 1000
        return value

    def income(self, year: int) -> int:
        return self.revenue(year) * (45 + self.i * 11 % 170) // 1000

    def assets(self, year: int) -> int:
        return self.revenue(year) * (12 + self.i % 9) // 10

    def accession(self, year: int, number: int) -> str:
        return f"{self.cik}-{year % 100:02}-{number:06}"


COMPANIES = [Company(i) for i in range(50)]


def submissions(c: Company) -> dict:
    rows = []
    for year in YEARS:
        rows.append((c.accession(year + 1, 5), f"{year + 1}-02-{10 + c.i % 15}", f"{year}-12-31", "10-K", f"{c.ticker.lower()}-{year}1231.htm", "10-K"))
        for q, month in enumerate((5, 8, 11)):
            end = date(year, month - 2, 1) - timedelta(days=1)
            rows.append((c.accession(year, 20 + q), f"{year}-{month:02}-05", end.isoformat(), "10-Q", f"{c.ticker.lower()}-q{q + 1}.htm", "10-Q"))
    for n in range(2):
        rows.append((c.accession(2026, 40 + n), f"2026-1{n}-03", f"2026-1{n}-01", "4", "xslF345X05/form4.xml", "PRIMARY DOCUMENT"))
    rows.sort(key=lambda r: r[1], reverse=True)
    columns = ("accessionNumber", "filingDate", "reportDate", "form", "primaryDocument", "primaryDocDescription")
    return {"cik": c.cik, "entityType": "operating", "sic": c.sic, "sicDescription": c.sic_text, "name": f"{c.name.upper()} INC", "tickers": [c.ticker],
            "exchanges": ["Nasdaq" if c.nasdaq else "NYSE"], "website": "", "fiscalYearEnd": "1231", "addresses": {"business": {"stateOrCountry": "CA"}}, "formerNames": [],
            "filings": {"recent": {name: [r[i] for r in rows] for i, name in enumerate(columns)}, "files": []}}


def officer(c: Company, n: int) -> int:
    """The person who wrote report number n of the company. A person of the same name at the second half of the companies is someone else."""
    return (c.i + 3 * n) % len(PEOPLE)


def ownership(c: Company, n: int) -> str:
    person = officer(c, n)
    relation = "<isDirector>1</isDirector>" if n else "<isDirector>0</isDirector><isOfficer>1</isOfficer><officerTitle>Chief Executive Officer</officerTitle>"
    return f"""<?xml version="1.0"?>
<ownershipDocument><documentType>4</documentType><periodOfReport>2026-1{n}-01</periodOfReport>
<issuer><issuerCik>{c.cik}</issuerCik><issuerName>{c.name.upper()} INC</issuerName><issuerTradingSymbol>{c.ticker}</issuerTradingSymbol></issuer>
<reportingOwner><reportingOwnerId><rptOwnerCik>{91_000_000 + 10 * person + c.i // 25:010}</rptOwnerCik><rptOwnerName>{PEOPLE[person]}</rptOwnerName></reportingOwnerId>
<reportingOwnerRelationship>{relation}</reportingOwnerRelationship></reportingOwner></ownershipDocument>"""


def facts(c: Company) -> dict:
    flow = {"revenue": [], "income": [], "eps": []}
    assets, shares = [], []
    count = 50_000_000 + c.i * 3_000_000
    for year in YEARS:
        for report in range(year, min(year + 3, 2026)):            # each annual report repeats the two years before
            common = {"accn": c.accession(report + 1, 5), "fy": report, "fp": "FY", "form": "10-K", "filed": f"{report + 1}-02-{10 + c.i % 15}"}
            period = {"start": f"{year}-01-01", "end": f"{year}-12-31"}
            corrected = c.i % 10 == 4 and year == 2023 and report > 2023      # five companies restated 2023 a year later
            flow["revenue"].append({**period, "val": c.revenue(year) - (12_000_000 if corrected else 0), **common})
            flow["income"].append({**period, "val": c.income(year), **common})
            flow["eps"].append({**period, "val": round(c.income(year) / count, 2), **common})
            assets.append({"end": f"{year}-12-31", "val": c.assets(year), **common})
        for q, (start, end, filed) in enumerate((("01-01", "03-31", "05-05"), ("04-01", "06-30", "08-05"), ("07-01", "09-30", "11-05"))):
            common = {"accn": c.accession(year, 20 + q), "fy": year, "fp": f"Q{q + 1}", "form": "10-Q", "filed": f"{year}-{filed}"}
            flow["revenue"].append({"start": f"{year}-{start}", "end": f"{year}-{end}", "val": c.revenue(year) * (23 + q) // 100, **common})
            if q:   # from the beginning of the year; has to be left out
                flow["revenue"].append({"start": f"{year}-01-01", "end": f"{year}-{end}", "val": c.revenue(year) * (47 if q == 1 else 72) // 100, **common})
        shares.append({"end": f"{year + 1}-01-31", "val": count, "accn": c.accession(year + 1, 5), "fy": year, "fp": "FY", "form": "10-K", "filed": f"{year + 1}-02-{10 + c.i % 15}"})
    old = [v for v in flow["revenue"] if v["end"] < "2021-01-01"]        # an older tag for the first year
    tag = "RevenueFromContractWithCustomerExcludingAssessedTax"
    gaap = {tag: {"units": {"USD": [v for v in flow["revenue"] if v not in old]}}, "Revenues": {"units": {"USD": old}}, "NetIncomeLoss": {"units": {"USD": flow["income"]}},
            "EarningsPerShareDiluted": {"units": {"USD/shares": flow["eps"]}}, "Assets": {"units": {"USD": assets}}}
    return {"cik": int(c.cik), "entityName": f"{c.name.upper()} INC", "facts": {"dei": {"EntityCommonStockSharesOutstanding": {"units": {"shares": shares}}}, "us-gaap": gaap}}


def fred(series: str) -> tuple[dict, dict]:
    title, units, frequency = SERIES[series]
    values, day, i = [], date(2021, 1, 1), 0
    while day < date(2026, 12, 1):
        if series == "FEDFUNDS":
            value = f"{FED_FUNDS[day.year][day.month - 1]:.2f}"
        else:
            value = f"{100 + len(title) + i * 0.13 + (i * 7 % 11) * 0.05:.3f}"
        if frequency != "D" or day.weekday() < 5:
            values.append({"realtime_start": TODAY.isoformat(), "realtime_end": TODAY.isoformat(), "date": day.isoformat(), "value": "." if frequency == "D" and day.month == 12 and day.day == 25 else value})
        i += 1
        if frequency == "D":
            day += timedelta(days=1)
        else:
            month = day.month - 1 + (3 if frequency == "Q" else 1)
            day = date(day.year + month // 12, month % 12 + 1, 1)
    info = {"id": series, "title": title, "units": units, "frequency_short": frequency, "seasonal_adjustment": "Not Seasonally Adjusted", "notes": "Invented values"}
    return {"seriess": [info]}, {"units": "lin", "count": len(values), "observations": values}


def finnhub(c: Company) -> tuple[dict, dict, list]:
    closed = calendar.timegm((2026, 12, 14, 21, 0, 0))
    price = round(20 + c.i * 1.37, 2)
    profile = {"country": "US", "currency": "USD", "exchange": "NASDAQ NMS - GLOBAL MARKET" if c.nasdaq else "NEW YORK STOCK EXCHANGE, INC.", "finnhubIndustry": SECOND[c.i % 5][0],
               "name": f"{c.name} Inc.", "ticker": c.ticker, "marketCapitalization": round(price * (50 + c.i * 3), 3), "shareOutstanding": 50 + c.i * 3, "weburl": f"https://{c.ticker.lower()}.example"}
    earnings = [{"actual": round(0.4 + c.i * 0.02 + q * 0.01, 2), "estimate": round(0.39 + c.i * 0.02, 2), "period": end, "quarter": q, "year": 2026, "symbol": c.ticker}
                for q, end in ((3, "2026-09-30"), (2, "2026-06-30"), (1, "2026-03-31"))]
    return profile, {"c": price, "pc": round(price * 0.99, 2), "t": closed}, earnings


def write(root: Path) -> None:
    def save(source: str, url: str, content: object) -> None:
        (root / source).mkdir(parents=True, exist_ok=True)
        (root / source / recording_name(url)).write_text(content if isinstance(content, str) else json.dumps(content, separators=(",", ":")), encoding="utf-8")

    save("edgar", "https://www.sec.gov/files/company_tickers.json", {str(c.i): {"cik_str": int(c.cik), "ticker": c.ticker, "title": c.name} for c in COMPANIES})
    for c in COMPANIES:
        save("edgar", f"https://data.sec.gov/submissions/CIK{c.cik}.json", submissions(c))
        save("edgar", f"https://data.sec.gov/api/xbrl/companyfacts/CIK{c.cik}.json", facts(c))
        for n in range(2):
            save("edgar", f"https://www.sec.gov/Archives/edgar/data/{int(c.cik)}/{c.accession(2026, 40 + n).replace('-', '')}/form4.xml", ownership(c, n))
        for path, answer in zip(("stock/profile2", "quote", "stock/earnings"), finnhub(c)):
            save("finnhub", f"https://finnhub.io/api/v1/{path}?symbol={c.ticker}", answer)
    for series in SERIES:
        info, values = fred(series)
        save("fred", f"https://api.stlouisfed.org/fred/series?series_id={series}&api_key=x&file_type=json", info)
        save("fred", f"https://api.stlouisfed.org/fred/series/observations?series_id={series}&observation_start={TODAY.year - 5}-01-01&api_key=x&file_type=json", values)
    (root / "companies.txt").write_text("\n".join(c.ticker for c in COMPANIES) + "\n", encoding="utf-8")


if __name__ == "__main__":
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    write(Path(sys.argv[1]))
