import asyncio
import time
from datetime import date

import httpx
import pytest

from nexo_ingest import cli
from nexo_ingest.http import Fetcher, NotFound, SourceError, recording_name
from nexo_ingest.runner import run
from nexo_ingest.source import Batch, Scope, Source

SCOPE = Scope(("AAA",), (), 5, date(2026, 12, 15))


@pytest.fixture
def waited(monkeypatch):
    pauses, original = [], asyncio.sleep

    async def sleep(seconds):
        pauses.append(seconds)
        await original(0)

    monkeypatch.setattr("nexo_ingest.http.asyncio.sleep", sleep)
    return pauses


async def test_requests_are_repeated_but_not_forever(waited):
    answers = iter([httpx.Response(429, headers={"retry-after": "9"}), httpx.Response(503), httpx.Response(200, text="{}")])
    fetcher = Fetcher(1000, transport=httpx.MockTransport(lambda r: next(answers)))
    assert await fetcher.json("https://x.example/a") == {}
    assert [p for p in waited if p >= 1] == [9.0, 2.0]
    broken = Fetcher(1000, transport=httpx.MockTransport(lambda r: httpx.Response(500)), attempts=3)
    with pytest.raises(SourceError, match="HTTP 500, after 3 attempts"):
        await broken.text("https://x.example/a", {"token": "secret"})
    refused = Fetcher(1000, transport=httpx.MockTransport(lambda r: httpx.Response(403)))
    with pytest.raises(SourceError) as e:
        await refused.text("https://x.example/a", {"token": "secret"})
    assert "secret" not in str(e.value) and refused.requests == 1


async def test_not_faster_than_allowed():
    fetcher, started = Fetcher(50, transport=httpx.MockTransport(lambda r: httpx.Response(200))), time.monotonic()
    await asyncio.gather(*(fetcher.text(f"https://x.example/{i}") for i in range(11)))
    assert time.monotonic() - started >= 0.19


async def test_recordings_contain_no_keys(tmp_path):
    online = Fetcher(1000, transport=httpx.MockTransport(lambda r: httpx.Response(200, text='{"a": 1}')), record=tmp_path)
    await online.json("https://x.example/series", {"id": "CPI", "api_key": "secret"})
    [file] = tmp_path.iterdir()
    assert file.name == "x.example_series_id=CPI" == recording_name("https://x.example/series?id=CPI&token=other")
    offline = Fetcher(1000, transport=httpx.MockTransport(lambda r: pytest.fail("offline")), replay=tmp_path)
    assert await offline.json("https://x.example/series", {"id": "CPI", "api_key": "x"}) == {"a": 1}
    with pytest.raises(NotFound):
        await offline.json("https://x.example/other")


class Platform:
    """What the runner needs of the client."""

    def __init__(self, active=True):
        self.calls, self.active = [], active

    async def install_template(self, name):
        pass

    async def rest(self, path, method="GET", json=None):
        if method == "GET":
            return [{"apiName": "known", "id": "k", "isActive": self.active}]
        self.calls.append(("create", json["apiName"], json["terms"]["attribution"]))
        return {"id": json["apiName"], "isActive": True}

    async def start_run(self, connector):
        return "run-" + connector

    async def finish_run(self, connector, run_id, error=None):
        self.calls.append(("finish", connector, run_id, error))

    async def push_objects(self, items, **options):
        self.calls.append(("objects", len(items), options))
        return {"created": len(items), "rejected": 1, "rejections": [{"externalId": "x", "reasons": [{"field": "name", "message": "is required"}]}]}

    async def push_observations(self, items, **options):
        return {"created": len(items), "rejected": 0, "rejections": []}


def source(source_name, failure=None):
    class Example(Source):
        name = display_name = source_name
        attribution, terms_url, terms_checked = "Example", "https://example.org", date(2026, 1, 1)
        expected_interval_hours, priority, per_second = 24, 1, 1000.0

        async def load(self, fetcher, scope, problem):
            yield Batch(objects=[{"externalId": "1"}])
            if failure:
                raise failure
            yield Batch(observations=[{}, {}])
    return Example({})


async def test_a_source_that_fails_does_not_stop_the_others():
    platform = Platform()
    first, second, third = await run(platform, [source("a", SourceError("gone")), source("b", KeyError("secret detail")), source("known")], SCOPE)
    assert (first.error, second.error, third.error) == ("gone", "unexpected KeyError", None)
    assert third.changes == 3 and third.problems == ["x was rejected: name is required"]
    assert ("create", "a", "Example") in platform.calls and ("create", "known", "Example") not in platform.calls
    assert [c[1:] for c in platform.calls if c[0] == "finish"] == [("a", "run-a", "gone"), ("b", "run-b", "unexpected KeyError"), ("k", "run-k", None)]
    assert platform.calls[1][2] == {"source": "a", "run": "run-a", "replace_links": True}


async def test_a_source_that_is_switched_off_is_left_alone():
    platform = Platform(active=False)
    [report] = await run(platform, [source("known")], SCOPE)
    assert platform.calls == [] and report.error is None and "switched off" in report.problems[0]


def test_which_sources_run():
    chosen, skipped = cli.choose(None, {"SEC_USER_AGENT": "a b@c.de", "FINNHUB_API_KEY": "k"}, False)
    assert [s.name for s in chosen] == ["edgar"] and "FRED_API_KEY" in skipped[0] and "--accept-terms finnhub" in skipped[1]
    assert [s.name for s in cli.choose(None, {"SEC_USER_AGENT": "a b@c.de", "FINNHUB_API_KEY": "k"}, False, "finnhub")[0]] == ["edgar", "finnhub"]
    with pytest.raises(SystemExit, match="cannot run: FRED_API_KEY is not set"):
        cli.choose("fred", {}, False)
    with pytest.raises(SystemExit, match="Unknown source yahoo"):
        cli.choose("yahoo", {}, False)
    assert len(cli.choose(None, {}, True)[0]) == 3


def test_sec_wants_to_know_who_asks():
    from nexo_ingest.sources.edgar import Edgar
    assert Edgar({"SEC_USER_AGENT": "Example AG data@example.com"}).headers()["User-Agent"] == "Example AG data@example.com"
    with pytest.raises(SourceError, match="e-mail"):
        Edgar({"SEC_USER_AGENT": "python"}).headers()


def test_options(tmp_path):
    file = tmp_path / "list.txt"
    file.write_text("AAPL  # Apple\n\n# none\nMSFT\n")
    assert cli.listed(str(file), "companies.txt") == ("AAPL", "MSFT")
    assert cli.listed("AAPL, MSFT", "companies.txt") == ("AAPL", "MSFT")
    assert len(cli.listed(None, "companies.txt")) == 50 and len(cli.listed(None, "series.txt")) == 10
    assert cli.seconds("12h") == 43200
    for wrong in ("12", "h", "0h", "1w"):
        with pytest.raises(Exception):
            cli.seconds(wrong)
