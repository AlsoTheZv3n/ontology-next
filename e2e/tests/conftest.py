"""Workspaces for the tests. They use the platform like any other program: over its public API."""
import os
import subprocess
import sys
import time
import uuid
from dataclasses import dataclass
from pathlib import Path

import httpx
import pytest

from nexo_ontology import NexoClient

E2E = Path(__file__).resolve().parent.parent
sys.path += [str(E2E / "finance"), str(E2E.parent / "eval" / "finance")]
import make_fixtures  # noqa: E402

URL = os.environ.get("NEXO_URL", "http://localhost:18081")
SCOPES = ["schema:read", "schema:write", "objects:read", "objects:write", "objects:delete", "actions:read", "actions:execute", "actions:approve", "actions:manage",
          "agent:use", "comments:write", "connectors:read", "connectors:manage", "quality:read", "quality:manage", "audit:read"]


@dataclass
class Person:
    email: str
    password: str
    http: httpx.Client

    def call(self, method: str, path: str, expected: int = 200, **options):
        response = self.http.request(method, path, **options)
        assert response.status_code == expected, f"{method} {path}: {response.status_code} {response.text[:500]}"
        return response.json() if response.content else None

    def gql(self, query: str, **variables):
        result = self.call("POST", "/graphql", json={"query": query, "variables": variables})
        assert "errors" not in result, result["errors"]
        return result["data"]


@dataclass
class Workspace:
    slug: str
    owner: Person
    key: str
    source: dict | None = None

    def sdk(self) -> NexoClient:
        return NexoClient(URL, self.key)

    def invite(self, role: str) -> Person:
        email = f"{role.lower()}-{uuid.uuid4().hex[:6]}@{self.slug}.example"
        token = self.owner.call("POST", "/api/v1/invitations", 201, json={"email": email, "role": role})["token"]
        return signed_in(email, httpx.post(f"{URL}/api/auth/accept-invitation", json={"token": token, "password": PASSWORD}))


PASSWORD = "correct-horse-battery-staple"


def signed_in(email: str, response: httpx.Response) -> Person:
    assert response.status_code == 200, response.text
    token = response.json()["accessToken"]
    return Person(email, PASSWORD, httpx.Client(base_url=URL, headers={"Authorization": f"Bearer {token}"}, timeout=60))


def new_workspace(name: str, plan: str = "PRO") -> Workspace:
    slug = f"{name}-{uuid.uuid4().hex[:8]}"
    email = f"owner@{slug}.example"
    registered = httpx.post(f"{URL}/api/auth/register", json={"tenant": slug, "tenantName": name.title(), "email": email, "password": PASSWORD})
    owner = signed_in(email, registered)
    # The free plan allows 120 requests per minute, and the tests are in a hurry
    operator = httpx.post(f"{URL}/api/platform/auth/login", json={"email": os.environ["NEXO_OPERATOR_EMAIL"], "password": os.environ["NEXO_OPERATOR_PASSWORD"]}).json()["accessToken"]
    assert httpx.put(f"{URL}/api/admin/tenants/{registered.json()['tenant']['id']}/plan", json={"plan": plan}, headers={"Authorization": f"Bearer {operator}"}).status_code == 200
    key = owner.call("POST", "/api/v1/api-keys", 201, json={"name": "e2e", "scopes": SCOPES})["secret"]
    return Workspace(slug, owner, key)


def eventually(condition, seconds: float = 30):
    """Waits for work in the background."""
    end = time.monotonic() + seconds
    while True:
        value = condition()
        if value:
            return value
        assert time.monotonic() < end, "it did not happen in time"
        time.sleep(0.3)


async def seed(workspace: Workspace) -> None:
    """A small shop: customers in three cities with orders."""
    properties = lambda *names: [{"apiName": n.split(":")[0], "displayName": n.split(":")[0].title(), "dataType": n.split(":")[1].rstrip("*#"), "isRequired": "*" in n or "#" in n,  # noqa: E731
                                  "isPrimaryKey": "#" in n} for n in names]
    async with workspace.sdk() as nexo:
        ids = {}
        for name, columns in (("Customer", properties("name:STRING*", "mail:STRING", "city:STRING", "revenue:DECIMAL")),
                              ("Order", properties("no:STRING#", "status:STRING", "total:DECIMAL", "day:DATE"))):
            ids[name] = (await nexo.rest("/api/v1/ontology/object-types", method="POST", json={"apiName": name, "displayName": name, "properties": columns}))["id"]
        await nexo.rest("/api/v1/ontology/link-types", method="POST", json={
            "apiName": "placed", "displayName": "placed", "sourceObjectTypeId": ids["Customer"], "targetObjectTypeId": ids["Order"], "cardinality": "ONE_TO_MANY"})
        orders = [{"objectType": "Order", "externalId": str(i), "properties": {"no": f"A{i}", "status": "open", "total": 10 * i, "day": f"2026-01-{i:02}"}} for i in range(1, 25)]
        customers = [{"objectType": "Customer", "externalId": f"c{i}", "properties": {"name": f"{workspace.slug} customer {i}", "mail": f"c{i}@example.org", "city": ("Aarau", "Basel", "Chur")[i % 3],
                                                                                    "revenue": 100 * i}, "links": [{"linkType": "placed", "targetExternalId": str(o)} for o in (2 * i - 1, 2 * i)]}
                     for i in range(1, 13)]
        result = await nexo.push_objects(orders + customers)
        assert result["rejected"] == 0, result


@pytest.fixture(scope="session")
def shops() -> tuple[Workspace, Workspace]:
    """Two workspaces with the same kind of data."""
    import asyncio
    both = new_workspace("first"), new_workspace("second")
    for workspace in both:
        asyncio.run(seed(workspace))
    return both


@pytest.fixture(scope="session")
def shop(shops) -> Workspace:
    return shops[0]


def ingest(workspace, fixtures, *arguments, expected=0):
    command = [sys.executable, "-m", "nexo_ingest.cli", "--replay", str(fixtures), "--companies", str(fixtures / "companies.txt"), "--today", make_fixtures.TODAY.isoformat(), *arguments]
    result = subprocess.run(command, capture_output=True, text=True, env={"NEXO_URL": URL, "NEXO_API_KEY": workspace.key, "PATH": "", "SYSTEMROOT": os.environ.get("SYSTEMROOT", "")})
    assert result.returncode == expected, result.stdout[-3000:] + result.stderr[-3000:]
    return {line.split(" INFO ")[-1].split(" ERROR ")[-1].split(":")[0]: line for line in result.stdout.splitlines() if "; objects " in line}


def numbers(workspace):
    types = [t["apiName"] for t in workspace.owner.call("GET", "/api/v1/ontology/object-types")]
    objects = {t: workspace.owner.gql("query($t: String!) { searchObjects(objectType: $t) { totalCount } }", t=t)["searchObjects"]["totalCount"] for t in types}
    runs = [workspace.owner.call("GET", f"/api/v1/connectors/{c['id']}/runs")[0] for c in workspace.owner.call("GET", "/api/v1/connectors")]
    return {**{k: v for k, v in objects.items() if v}, "records": {r["status"]: sum(x["created"] for x in runs) for r in runs}}


@pytest.fixture(scope="session")
def fixtures(tmp_path_factory):
    directory = tmp_path_factory.mktemp("sources")
    make_fixtures.write(directory)
    return directory


@pytest.fixture(scope="session")
def finance(fixtures):
    workspace = new_workspace("finance")
    started = time.monotonic()
    lines = ingest(workspace, fixtures)
    assert set(lines) == {"edgar", "fred", "finnhub"} and all(" 0 rejected; 0 problems" in line for line in lines.values()), lines
    loaded = time.monotonic() - started
    # EDGAR and Finnhub deliver the same 50 companies under different ids. Ticker and exchange bring them together.
    count = "{ searchObjects(objectType: \"Company\") { totalCount } }"
    eventually(lambda: workspace.owner.gql(count)["searchObjects"]["totalCount"] == 50, 120)
    print(f"\nIngestion {loaded:.0f} s, one company from both sources after {time.monotonic() - started:.0f} s: {numbers(workspace)}")
    return workspace
