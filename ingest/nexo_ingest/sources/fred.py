"""FRED: economic indicators of the Federal Reserve Bank of St. Louis."""
from __future__ import annotations

import calendar
from datetime import date, timedelta
from decimal import Decimal
from typing import Any, Callable, Iterator

from ..http import Fetcher, SourceError
from ..source import Batch, Scope, Source

API = "https://api.stlouisfed.org/fred"
FREQUENCIES = {"D": "DAILY", "W": "WEEKLY", "M": "MONTHLY", "Q": "QUARTERLY", "A": "ANNUAL"}
MONTHS = {"MONTHLY": 1, "QUARTERLY": 3, "ANNUAL": 12}


class Fred(Source):
    name = "fred"
    display_name = "FRED"
    attribution = "This product uses the FRED® API but is not endorsed or certified by the Federal Reserve Bank of St. Louis."
    terms_url = "https://fred.stlouisfed.org/docs/api/terms_of_use.html"
    terms_checked = date(2026, 12, 27)
    expected_interval_hours = 48
    priority = 10
    per_second = 2.0   # no number is published
    required = ("FRED_API_KEY",)

    async def load(self, fetcher: Fetcher, scope: Scope, problem: Callable[[str], None]):
        key = {"api_key": self.environment["FRED_API_KEY"], "file_type": "json"}
        first = date(scope.today.year - scope.years, 1, 1).isoformat()
        for series_id in scope.series:
            try:
                info = (await fetcher.json(f"{API}/series", {"series_id": series_id, **key}))["seriess"][0]
                if "copyright" in (info.get("notes") or "").lower():
                    problem(f"{series_id} belongs to a third party that has to agree to its use; it was left out")
                    continue
                values = await fetcher.json(f"{API}/series/observations", {"series_id": series_id, "observation_start": first, **key})
                yield Batch(objects=[indicator(info)], observations=list(observations(info, values["observations"])))
            except (SourceError, KeyError, IndexError) as e:
                problem(str(e) if isinstance(e, SourceError) else f"The answer for {series_id} has an unexpected form")


def indicator(info: dict[str, Any]) -> dict[str, Any]:
    properties = {"seriesId": info["id"], "name": info["title"], "unitName": info.get("units"), "seasonalAdjustment": info.get("seasonal_adjustment"),
                  "frequency": FREQUENCIES.get(info.get("frequency_short", ""))}
    return {"objectType": "MacroIndicator", "externalId": info["id"], "properties": {k: v for k, v in properties.items() if v}}


def observations(info: dict[str, Any], values: list[dict[str, str]]) -> Iterator[dict[str, Any]]:
    frequency = FREQUENCIES.get(info.get("frequency_short", ""))
    for v in values:
        if v["value"] == ".":   # no value for this period
            continue
        first = date.fromisoformat(v["date"])
        item = {"objectType": "MacroIndicator", "externalId": info["id"], "metric": "indicator_value", "end": last_day(first, frequency).isoformat(), "value": Decimal(v["value"]),
                "reference": info["id"]}
        if frequency:
            item["start"] = (first - timedelta(days=6) if frequency == "WEEKLY" else first).isoformat()   # weeks are named by their last day
        yield item


def last_day(first: date, frequency: str | None) -> date:
    """FRED names a period by its first day."""
    if frequency not in MONTHS:
        return first
    month = first.month - 1 + MONTHS[frequency] - 1
    year, month = first.year + month // 12, month % 12 + 1
    return date(year, month, calendar.monthrange(year, month)[1])
