"""A small finance dataset with invented companies, so that expected answers are stable and nobody's terms apply."""

YEARS = range(2020, 2025)
SOURCE = "reports"

# id, name, ticker, industry, country, currency, revenue 2020 in millions, growth per year in tenths of a percent, margin in tenths of a percent
COMPANIES = [
    ("0009000001", "Aurelia Energy Inc", "AURE", "Electric services", "US", "USD", 4120, [61, 82, -14, 127], 118),
    ("0009000002", "Borealis Foods Corp", "BORF", "Food products", "US", "USD", 9870, [22, 31, 45, 18], 64),
    ("0009000003", "Cobalt Semiconductor Inc", "COBS", "Semiconductors", "US", "USD", 2210, [214, 187, 342, 268], 231),
    ("0009000004", "Dunmore Logistics PLC", "DUNL", "Trucking", "GB", "GBP", 1530, [57, -38, 26, 41], 37),
    ("0009000005", "Estrella Pharma Corp", "ESTP", "Pharmaceuticals", "US", "USD", 6640, [48, 73, 91, 112], 187),
    ("0009000006", "Fjordbank ASA", "FJOR", "Banks", "NO", "NOK", 21400, [12, 64, 118, 57], 262),
    ("0009000007", "Granite Building Supplies Inc", "GRAN", "Building materials", "US", "USD", 3380, [93, 121, -67, -21], 72),
    ("0009000008", "Halcyon Software Inc", "HALC", "Software", "US", "USD", 980, [312, 287, 241, 198], 154),
]
OFFICERS = [("0009100001", "Marta Quintero", "0009000001", "Chief Executive Officer"), ("0009100002", "Jonas Birkeland", "0009000006", "Chief Executive Officer"),
            ("0009100003", "Priya Raman", "0009000003", "Chief Financial Officer"), ("0009100004", "Marta Quintero", "0009000008", "Director")]
INFLATION = [("2024-0%d" % m, v) for m, v in zip(range(1, 10), ["308.417", "310.326", "312.332", "313.548", "314.069", "314.175", "314.540", "314.796", "315.301"])]


def objects():
    items = [{"objectType": "Company", "externalId": cik, "properties": {"name": name, "cik": cik, "ticker": ticker, "exchange": "XNYS", "industry": industry, "country": country}}
             for cik, name, ticker, industry, country, *_ in COMPANIES]
    items += [{"objectType": "Person", "externalId": cik, "properties": {"name": name, "cik": cik},
               "links": [{"linkType": "is_officer_of", "targetExternalId": company, "properties": {"role": role}}]} for cik, name, company, role in OFFICERS]
    items.append({"objectType": "MacroIndicator", "externalId": "CPIX", "properties": {"seriesId": "CPIX", "name": "Consumer price index", "unitName": "Index 1982-1984=100",
                                                                                       "frequency": "MONTHLY"}})
    return items


def _period(company, metric, start, end, value, published, reference, currency=None):
    item = {"objectType": "Company", "externalId": company, "metric": metric, "end": end, "value": value, "publishedAt": published, "reference": reference}
    if start:
        item["start"] = start
    if currency:
        item["currency"] = currency
    return item


def observations():
    items = []
    for index, (cik, _, _, _, _, currency, base, growth, margin) in enumerate(COMPANIES):
        revenue = base * 1_000_000
        for year in YEARS:
            if year > 2020:
                revenue = revenue * (1000 + growth[year - 2021]) // 1000
            published, reference, start, end = f"{year + 1}-02-{10 + index}", f"annual report {year}", f"{year}-01-01", f"{year}-12-31"
            income = revenue * (margin + 7 * (year - 2020)) // 1000
            for metric, value, begin in (("revenue", revenue, start), ("net_income", income, start), ("total_assets", revenue * (17 + index) // 10, None)):
                items.append(_period(cik, metric, begin, end, value, published, reference, currency))
            items.append(_period(cik, "employees", None, end, 1200 * (index + 2) + 137 * (year - 2020), published, reference))
        for quarter, (begin, end) in enumerate((("01-01", "03-31"), ("04-01", "06-30"), ("07-01", "09-30"), ("10-01", "12-31"))):
            items.append(_period(cik, "revenue", f"2024-{begin}", f"2024-{end}", revenue * (23 + quarter) // 100, "2025-02-20", f"quarter {quarter + 1} 2024", currency))
    # Borealis corrected its revenue for 2022 a year later
    corrected = next(i for i in items if i["externalId"] == "0009000002" and i["metric"] == "revenue" and i["end"] == "2022-12-31")
    items.append({**corrected, "value": corrected["value"] - 214_000_000, "publishedAt": "2024-02-11", "reference": "annual report 2023, note 2"})
    for month, value in INFLATION:
        items.append({"objectType": "MacroIndicator", "externalId": "CPIX", "metric": "indicator_value", "end": f"{month}-01", "value": float(value), "publishedAt": f"{month}-28"})
    return items
