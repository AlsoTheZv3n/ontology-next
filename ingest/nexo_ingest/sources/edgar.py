"""SEC EDGAR: companies, their officers, filings and the figures of their reports."""
from __future__ import annotations

import re
from collections import defaultdict
from datetime import date, timedelta
from typing import Any, Callable, Iterable, Iterator, Optional

from defusedxml import ElementTree

from ..http import Fetcher, NotFound, SourceError
from ..source import Batch, Scope, Source

DATA = "https://data.sec.gov"
ARCHIVES = "https://www.sec.gov/Archives/edgar/data"
TICKERS = "https://www.sec.gov/files/company_tickers.json"

EXCHANGES = {"nasdaq": "XNAS", "nyse": "XNYS", "nyse american": "XASE", "nyse arca": "ARCX", "cboebzx": "BATS"}
STATES = set("AL AK AZ AR CA CO CT DE DC FL GA HI ID IL IN IA KS KY LA ME MD MA MI MN MS MO MT NE NV NH NJ NM NY NC ND OH OK OR PA RI SC SD TN TX UT VT VA WA WV WI WY".split())

# Metric -> tags of the US GAAP taxonomy, the preferred one first. The same table is in docs/templates/finance.md.
TAGS: dict[str, tuple[str, ...]] = {
    "revenue": ("RevenueFromContractWithCustomerExcludingAssessedTax", "Revenues", "SalesRevenueNet"),
    "gross_profit": ("GrossProfit",),
    "operating_income": ("OperatingIncomeLoss",),
    "net_income": ("NetIncomeLoss",),
    "eps_diluted": ("EarningsPerShareDiluted",),
    "dividend_per_share": ("CommonStockDividendsPerShareDeclared",),
    "operating_cash_flow": ("NetCashProvidedByUsedInOperatingActivities",),
    "capital_expenditure": ("PaymentsToAcquirePropertyPlantAndEquipment",),
    "total_assets": ("Assets",),
    "total_liabilities": ("Liabilities",),
    "stockholders_equity": ("StockholdersEquity",),
    "long_term_debt": ("LongTermDebtNoncurrent", "LongTermDebt"),
    "cash": ("CashAndCashEquivalentsAtCarryingValue",),
}
REPORTS = {"10-K", "10-K/A", "10-Q", "10-Q/A", "20-F", "20-F/A", "40-F", "40-F/A", "10-KT"}
FILINGS = REPORTS | {"8-K", "DEF 14A"}
OWNERSHIP = {"3", "4", "5"}
MAX_FILINGS, MAX_OWNERSHIP = 40, 12


class Edgar(Source):
    name = "edgar"
    display_name = "SEC EDGAR"
    attribution = "Source: U.S. Securities and Exchange Commission, EDGAR"
    terms_url = "https://www.sec.gov/os/accessing-edgar-data"
    terms_checked = date(2026, 12, 27)
    expected_interval_hours = 48
    priority = 10
    per_second = 8.0   # 10 are allowed
    required = ("SEC_USER_AGENT",)

    def headers(self) -> dict[str, str]:
        agent = self.environment["SEC_USER_AGENT"]
        if not re.search(r"\S+@\S+\.\S+", agent):
            raise SourceError("SEC_USER_AGENT has to contain your company and an e-mail address, such as: Example AG data@example.com")
        return {"User-Agent": agent, "Accept-Encoding": "gzip, deflate"}

    async def load(self, fetcher: Fetcher, scope: Scope, problem: Callable[[str], None]):
        for cik in await self._numbers(fetcher, scope.companies, problem):
            try:
                submissions = await fetcher.json(f"{DATA}/submissions/CIK{cik}.json")
                officers = await self._officers(fetcher, cik, submissions, problem)
                yield Batch(objects=company(cik, submissions, scope, officers))
            except SourceError as e:
                problem(str(e))
                continue
            try:
                facts = await fetcher.json(f"{DATA}/api/xbrl/companyfacts/CIK{cik}.json")
            except NotFound:
                problem(f"{submissions.get('name', cik)} has no figures in machine-readable form")
                continue
            yield Batch(observations=list(figures(cik, facts, scope)))

    async def _numbers(self, fetcher: Fetcher, companies: tuple[str, ...], problem: Callable[[str], None]) -> list[str]:
        known: dict[str, str] = {}
        if any(not c.isdigit() for c in companies):
            listed = await fetcher.json(TICKERS)
            known = {row["ticker"].upper(): str(row["cik_str"]).zfill(10) for row in listed.values()}
        numbers = []
        for name in companies:
            number = name.zfill(10) if name.isdigit() else known.get(name.upper().replace(".", "-"))
            if number is None:
                problem(f"There is no company with the ticker {name}")
            elif number not in numbers:
                numbers.append(number)
        return numbers

    async def _officers(self, fetcher: Fetcher, cik: str, submissions: dict[str, Any], problem: Callable[[str], None]) -> list[tuple[str, str, str]]:
        """Number, name and role. People report their role when they trade shares of the company; the latest reports name the current ones."""
        roles: dict[str, tuple[str, str]] = {}
        reports = [f for f in filings(submissions) if f["form"] in OWNERSHIP][:MAX_OWNERSHIP]
        for report in reports:
            document = report["primaryDocument"].rsplit("/", 1)[-1]   # in front of it stands the style sheet for browsers
            try:
                text = await fetcher.text(f"{ARCHIVES}/{int(cik)}/{report['accessionNumber'].replace('-', '')}/{document}")
            except NotFound:
                continue
            try:
                for owner, name, role in owners(text, cik):
                    roles.setdefault(owner, (name, role))
            except ElementTree.ParseError:
                problem(f"The report {report['accessionNumber']} cannot be read")
        return [(owner, name, role) for owner, (name, role) in sorted(roles.items())]


def owners(text: str, issuer: str) -> Iterator[tuple[str, str, str]]:
    """Number, name and role of the officers and directors in an ownership report."""
    root = ElementTree.fromstring(text)
    if (root.findtext("issuer/issuerCik") or "").strip().zfill(10) != issuer:
        return   # the company itself reported about another one
    for owner in root.iter("reportingOwner"):
        relation = owner.find("reportingOwnerRelationship")
        number, name = owner.findtext("reportingOwnerId/rptOwnerCik"), owner.findtext("reportingOwnerId/rptOwnerName")
        if relation is None or not number or not name:
            continue
        officer, director = ((relation.findtext(tag) or "").strip().lower() in ("1", "true") for tag in ("isOfficer", "isDirector"))
        role = (relation.findtext("officerTitle") or "").strip() if officer else ""
        if officer and not role:
            role = "Officer"
        if role or director:
            yield number.strip().zfill(10), person_name(name), role or "Director"


def person_name(name: str) -> str:
    """The register writes the surname first: ``COOK TIMOTHY D`` becomes ``Timothy D Cook``."""
    words = name.replace(",", " ").split()
    if len(words) < 2:
        return name.strip().title()
    suffix = [words.pop()] if words[-1].upper().rstrip(".") in ("JR", "SR", "II", "III", "IV") and len(words) > 2 else []
    ordered = words[1:] + words[:1]
    return " ".join([w if w != w.upper() else w.capitalize() for w in ordered] + [s.upper() if s.upper().startswith("I") else s.capitalize() for s in suffix])


def filings(submissions: dict[str, Any]) -> list[dict[str, str]]:
    """The columns of the recent filings as rows, newest first."""
    recent = submissions.get("filings", {}).get("recent", {})
    names = ("accessionNumber", "filingDate", "reportDate", "form", "primaryDocument", "primaryDocDescription")
    columns = [recent.get(n, []) for n in names]
    return [dict(zip(names, row)) for row in zip(*columns)]


def company(cik: str, submissions: dict[str, Any], scope: Scope, officers: Iterable[tuple[str, str, str]] = ()) -> list[dict[str, Any]]:
    """The company with its officers and its filings of the last years."""
    tickers, exchanges = submissions.get("tickers") or [], submissions.get("exchanges") or []
    exchange = EXCHANGES.get((exchanges[0] or "").lower()) if exchanges else None
    state = ((submissions.get("addresses") or {}).get("business") or {}).get("stateOrCountry")
    properties = {"name": submissions["name"], "cik": cik, "ticker": tickers[0] if tickers else None, "exchange": exchange, "sicCode": submissions.get("sic"),
                  "industry": submissions.get("sicDescription"), "country": "US" if state in STATES else None, "website": submissions.get("website")}
    items: list[dict[str, Any]] = []
    links: list[dict[str, Any]] = []
    for number, name, role in officers:
        items.append({"objectType": "Person", "externalId": number, "properties": {"name": name, "cik": number}})
        # At the company and not at the person, who can have a role at several ones: the links of an item replace its earlier ones
        links.append({"linkType": "is_officer_of", "incoming": True, "targetExternalId": number, "properties": {"role": role}})
    first = scope.today.replace(year=scope.today.year - scope.years, day=1).isoformat()
    for f in [f for f in filings(submissions) if f["form"] in FILINGS and f["filingDate"] >= first][:MAX_FILINGS]:
        number = f["accessionNumber"]
        items.append({"objectType": "Filing", "externalId": number, "properties": present({
            "accessionNumber": number, "formType": f["form"], "filedAt": f["filingDate"], "periodEnd": f["reportDate"], "title": f["primaryDocDescription"] or f["form"],
            "url": f"{ARCHIVES}/{int(cik)}/{number.replace('-', '')}/{f['primaryDocument']}" if f["primaryDocument"] else None})})
        links.append({"linkType": "filed", "targetExternalId": number})
    return [{"objectType": "Company", "externalId": cik, "properties": present(properties), "links": links}] + items


def figures(cik: str, facts: dict[str, Any], scope: Scope) -> Iterator[dict[str, Any]]:
    """Figures of full years, single quarters and at the end of a period, with every correction that was published."""
    gaap = facts.get("facts", {}).get("us-gaap", {})
    first = (scope.today - timedelta(days=366 * (scope.years + 1))).isoformat()
    for metric, tags in TAGS.items():
        taken: set[tuple[Optional[str], str, str]] = set()
        for tag in tags:
            for unit, values in gaap.get(tag, {}).get("units", {}).items():
                currency, _, per = unit.partition("/")
                if not re.fullmatch(r"[A-Z]{3}", currency) or per not in ("", "shares"):
                    continue
                periods = defaultdict(list)
                for v in values:
                    if v.get("form") in REPORTS and v["end"] >= first and usual_length(v.get("start"), v["end"]):
                        periods[(v.get("start"), v["end"], currency)].append(v)
                for period, published in periods.items():
                    if period not in taken:   # a period is described by one tag only
                        yield from corrections(metric, cik, period, published)
                taken |= periods.keys()
    for v in facts.get("facts", {}).get("dei", {}).get("EntityCommonStockSharesOutstanding", {}).get("units", {}).get("shares", []):
        if v["end"] >= first and v.get("form") in REPORTS:
            yield {"objectType": "Company", "externalId": cik, "metric": "shares_outstanding", "end": v["end"], "value": v["val"], "publishedAt": v["filed"], "reference": v["accn"]}


def corrections(metric: str, cik: str, period: tuple[Optional[str], str, str], published: list[dict[str, Any]]) -> Iterator[dict[str, Any]]:
    """Later reports repeat the figures of earlier years. Only the first publication of each value counts."""
    start, end, currency = period
    last = None
    for v in sorted(published, key=lambda v: (v["filed"], v["accn"])):
        if v["val"] == last:
            continue
        last = v["val"]
        item = {"objectType": "Company", "externalId": cik, "metric": metric, "end": end, "value": v["val"], "currency": currency, "publishedAt": v["filed"], "reference": v["accn"]}
        if start:
            item["start"] = start
        yield item


def usual_length(start: Optional[str], end: str) -> bool:
    if start is None:
        return True
    days = (date.fromisoformat(end) - date.fromisoformat(start)).days
    return 80 <= days <= 100 or 350 <= days <= 380


def present(values: dict[str, Any]) -> dict[str, Any]:
    return {k: v for k, v in values.items() if v not in (None, "")}
