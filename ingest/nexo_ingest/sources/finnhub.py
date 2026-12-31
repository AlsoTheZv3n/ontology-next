"""Finnhub: profile, last price, and reported against expected earnings."""
from __future__ import annotations

from datetime import date, datetime, timedelta, timezone
from decimal import Decimal
from typing import Any, Callable, Iterator

from ..http import Fetcher, SourceError
from ..source import Batch, Scope, Source

API = "https://finnhub.io/api/v1"
EXCHANGES = (("NASDAQ", "XNAS"), ("NEW YORK STOCK EXCHANGE", "XNYS"), ("NYSE", "XNYS"))


class Finnhub(Source):
    name = "finnhub"
    display_name = "Finnhub"
    attribution = "Market data: Finnhub"
    terms_url = "https://finnhub.io/pricing"
    # Only the page with the prices was read: the plans that can be booked online are for personal use. The terms
    # themselves have to be read and accepted by whoever runs this.
    terms_checked = None
    expected_interval_hours = 24
    priority = 50
    per_second = 0.9   # 60 per minute on the free plan
    required = ("FINNHUB_API_KEY",)

    def headers(self) -> dict[str, str]:
        return {"X-Finnhub-Token": self.environment["FINNHUB_API_KEY"]}

    async def load(self, fetcher: Fetcher, scope: Scope, problem: Callable[[str], None]):
        for symbol in scope.companies:
            if symbol.isdigit():
                problem(f"{symbol} is a CIK number; Finnhub needs ticker symbols")
                continue
            try:
                profile = await fetcher.json(f"{API}/stock/profile2", {"symbol": symbol})
                if not profile.get("name"):
                    problem(f"Finnhub does not know {symbol}")
                    continue
                quote = await fetcher.json(f"{API}/quote", {"symbol": symbol})
                earnings = await fetcher.json(f"{API}/stock/earnings", {"symbol": symbol})
                yield Batch(objects=[company(symbol, profile)], observations=list(prices(symbol, profile, quote, scope)) + list(reported(symbol, earnings, profile)))
            except SourceError as e:
                problem(str(e))


def company(symbol: str, profile: dict[str, Any]) -> dict[str, Any]:
    exchange = next((mic for text, mic in EXCHANGES if text in (profile.get("exchange") or "").upper()), None)
    properties = {"name": profile["name"], "ticker": profile.get("ticker") or symbol, "exchange": exchange, "industry": profile.get("finnhubIndustry"),
                  "country": profile.get("country"), "website": profile.get("weburl")}
    return {"objectType": "Company", "externalId": symbol, "properties": {k: v for k, v in properties.items() if v}}


def prices(symbol: str, profile: dict[str, Any], quote: dict[str, Any], scope: Scope) -> Iterator[dict[str, Any]]:
    common = {"objectType": "Company", "externalId": symbol}
    if quote.get("c") and quote.get("t"):
        moment = datetime.fromtimestamp(quote["t"], timezone.utc)
        # The last trade of a day is its closing price only when the day is over; until then the next run brings it
        if moment.date() < scope.today:
            yield {**common, "metric": "close_price", "end": moment.date().isoformat(), "value": quote["c"], "currency": profile.get("currency") or "USD"}
    if profile.get("marketCapitalization"):
        # In millions. Finnhub names no day for it, so it counts for the day before.
        yield {**common, "metric": "market_cap", "end": (scope.today - timedelta(days=1)).isoformat(),
               "value": Decimal(str(profile["marketCapitalization"])) * 1_000_000, "currency": profile.get("currency") or "USD"}


def reported(symbol: str, earnings: list[dict[str, Any]], profile: dict[str, Any]) -> Iterator[dict[str, Any]]:
    for e in earnings or []:
        end = date.fromisoformat(e["period"])
        start = date(end.year - (end.month < 3), (end.month - 3) % 12 + 1, 1)   # the first day of the three months
        for field, metric in (("actual", "eps_reported"), ("estimate", "eps_estimate")):
            if e.get(field) is not None:
                yield {"objectType": "Company", "externalId": symbol, "metric": metric, "start": start.isoformat(), "end": end.isoformat(), "value": e[field],
                       "currency": profile.get("currency") or "USD", "reference": f"{e.get('year')} Q{e.get('quarter')}"}
