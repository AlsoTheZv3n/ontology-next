"""The client against a simulated server. test_contract.py runs it against a real one."""
import json
from datetime import date
from decimal import Decimal

import httpx
import pytest

from nexo_ontology import NexoApiError, NexoClient


@pytest.fixture(autouse=True)
def no_waiting(monkeypatch):
    waited = []

    async def sleep(seconds):
        waited.append(seconds)

    monkeypatch.setattr("nexo_ontology.client.asyncio.sleep", sleep)
    return waited


def client(handler, token="nexo_key"):
    return NexoClient("http://server", token, http_client=httpx.AsyncClient(base_url="http://server", transport=httpx.MockTransport(handler)))


async def test_token_and_decimals_are_sent_exactly():
    seen = []

    def handler(request):
        seen.append(request)
        return httpx.Response(201, text='{"id": "1", "properties": {"amount": 0.1000000000000000000001}}')

    async with client(handler) as nexo:
        created = await nexo.create_object("Order", {"amount": Decimal("0.1000000000000000000001"), "day": date(2026, 1, 2), "text": "Zoë"})
    assert seen[0].headers["authorization"] == "Bearer nexo_key"
    assert seen[0].content.decode() == '{"objectType":"Order","properties":{"amount":0.1000000000000000000001,"day":"2026-01-02","text":"Zoë"}}'
    assert created["properties"]["amount"] == Decimal("0.1000000000000000000001")


async def test_login():
    def handler(request):
        if request.url.path == "/api/auth/login":
            assert json.loads(request.content) == {"tenant": "acme", "email": "a@x.ch", "password": "p"}
            return httpx.Response(200, json={"accessToken": "jwt"})
        assert request.headers["authorization"] == "Bearer jwt"
        return httpx.Response(200, json=[])

    http = httpx.AsyncClient(base_url="http://server", transport=httpx.MockTransport(handler))
    async with await NexoClient.login("http://server", "acme", "a@x.ch", "p", http_client=http) as nexo:
        assert await nexo.list_object_types() == []


async def test_problems_have_code_and_details():
    problem = {"title": "Unprocessable", "detail": "The properties do not fit Order", "code": "VALIDATION_FAILED", "errors": [{"field": "no", "message": "is required"}]}
    async with client(lambda r: httpx.Response(422, json=problem)) as nexo:
        with pytest.raises(NexoApiError) as e:
            await nexo.create_object("Order", {})
    assert (e.value.status, e.value.code, e.value.details) == (422, "VALIDATION_FAILED", problem["errors"])
    async with client(lambda r: httpx.Response(502, text="<html>")) as nexo:
        with pytest.raises(NexoApiError, match="HTTP 502"):
            await nexo.get_object("1")
    async with client(lambda r: httpx.Response(200, json={"errors": [{"message": "No type", "extensions": {"code": "NOT_FOUND"}}]})) as nexo:
        with pytest.raises(NexoApiError) as e:
            await nexo.count_objects("Nothing")
    assert e.value.code == "NOT_FOUND"


async def test_waits_when_asked_to(no_waiting):
    answers = iter([httpx.Response(429, headers={"retry-after": "7"}), httpx.Response(503), httpx.Response(200, json={"id": "1"})])
    async with client(lambda r: next(answers)) as nexo:
        assert (await nexo.get_object("1"))["id"] == "1"
    assert no_waiting == [7.0, 2.0]
    calls = []
    async with client(lambda r: calls.append(1) or httpx.Response(503)) as nexo:
        with pytest.raises(NexoApiError):
            await nexo.create_object("Order", {})
    assert len(calls) == 1, "it may have been created"


async def test_pushes_in_portions_and_counts_together():
    bodies = []

    def handler(request):
        lines = request.content.decode().split("\n")
        bodies.append((len(lines), request.url.params.get("source"), request.headers["content-type"]))
        return httpx.Response(200, json={"created": len(lines) - 1, "rejected": 1, "rejections": [{"index": 3}]})

    async with client(handler) as nexo:
        result = await nexo.push_objects(({"externalId": str(i)} for i in range(5010)), source="edgar")
    assert bodies == [(5000, "edgar", "application/x-ndjson"), (10, "edgar", "application/x-ndjson")]
    assert result == {"created": 5008, "rejected": 2, "rejections": [{"index": 3}, {"index": 5003}]}


async def test_iterates_over_all_pages():
    pages = iter([{"items": [{"id": "1"}], "hasNextPage": True, "cursor": "c"}, {"items": [{"id": "2"}], "hasNextPage": False, "cursor": None}])
    cursors = []

    def handler(request):
        cursors.append(json.loads(request.content)["variables"]["pagination"]["cursor"])
        return httpx.Response(200, json={"data": {"searchObjects": next(pages)}})

    async with client(handler) as nexo:
        assert [o["id"] async for o in nexo.iterate_objects("Order")] == ["1", "2"]
    assert cursors == [None, "c"]


async def test_an_unknown_external_id_is_none():
    async with client(lambda r: httpx.Response(404, json={"code": "NOT_FOUND", "detail": "x"})) as nexo:
        assert await nexo.find_object("Order", "1") is None
