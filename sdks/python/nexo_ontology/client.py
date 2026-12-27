"""Async client for the NEXO Ontology platform.

    async with NexoClient("http://localhost:8081", api_key) as nexo:
        await nexo.upsert_object("Company", "0000320193", {"name": "Apple Inc."})

Use an API key as token; a login lasts minutes only and is meant for trying things out.
"""
from __future__ import annotations

import asyncio
import json as jsonlib
from decimal import Decimal
from typing import Any, AsyncIterator, Iterable, Mapping, Optional, Sequence

import httpx

from . import operations

_RETRIES = 4


class NexoApiError(RuntimeError):
    """The platform refused a request.

    ``code`` is stable and meant for programs, for example ``VALIDATION_FAILED`` or ``CONFLICT``; ``details`` lists
    the single problems, such as ``{"field": "name", "message": "is required"}``.
    """

    def __init__(self, status: int, message: str, code: Optional[str] = None, details: Any = None):
        super().__init__(message)
        self.status = status
        self.code = code
        self.details = details


class NexoClient:
    def __init__(self, base_url: str, token: Optional[str] = None, *, http_client: Optional[httpx.AsyncClient] = None, timeout: float = 120.0) -> None:
        """``http_client`` is for tests and special network settings; its base URL has to be set."""
        if not base_url:
            raise ValueError("base_url is required")
        self._client = http_client or httpx.AsyncClient(base_url=base_url.rstrip("/"), timeout=timeout)
        if token:
            self._client.headers["authorization"] = f"Bearer {token}"

    @classmethod
    async def login(cls, base_url: str, tenant: str, email: str, password: str, *, http_client: Optional[httpx.AsyncClient] = None) -> "NexoClient":
        client = cls(base_url, http_client=http_client)
        try:
            session = await client.rest("/api/auth/login", method="POST", json={"tenant": tenant, "email": email, "password": password})
        except BaseException:
            if http_client is None:
                await client.aclose()
            raise
        client._client.headers["authorization"] = f"Bearer {session['accessToken']}"
        return client

    @property
    def raw_client(self) -> httpx.AsyncClient:
        return self._client

    async def aclose(self) -> None:
        await self._client.aclose()

    async def __aenter__(self) -> "NexoClient":
        return self

    async def __aexit__(self, *_exc: Any) -> None:
        await self.aclose()

    # Requests ---------------------------------------------------------------------------------------

    async def rest(self, path: str, *, method: str = "GET", json: Any = None, params: Optional[Mapping[str, Any]] = None) -> Any:
        """Calls any endpoint. Numbers with a decimal point come back as ``Decimal``."""
        content = None if json is None else _encode(json)
        return await self._send(method, path, content, "application/json", {k: v for k, v in (params or {}).items() if v is not None})

    async def _send(self, method: str, path: str, content: Optional[bytes], content_type: str, params: Mapping[str, Any]) -> Any:
        for attempt in range(_RETRIES):
            try:
                response = await self._client.request(method, path, content=content, params=params, headers={"content-type": content_type})
            except httpx.ConnectError:
                if attempt == _RETRIES - 1:
                    raise
                await asyncio.sleep(2 ** attempt)
                continue
            # 429 was not processed. 503 can come from a proxy after the request was, so only repeat what can be repeated.
            again = response.status_code == 429 or response.status_code == 503 and (method in ("GET", "PUT", "DELETE") or path.endswith("/batch"))
            if not again or attempt == _RETRIES - 1:
                break
            await asyncio.sleep(_pause(response, attempt))
        if response.is_success:
            return jsonlib.loads(response.content, parse_float=Decimal) if response.content else None
        raise _error(response)

    async def gql(self, query: str, variables: Optional[Mapping[str, Any]] = None) -> Any:
        result = await self.rest("/graphql", method="POST", json={"query": query, "variables": dict(variables or {})})
        if result.get("errors"):
            first = result["errors"][0]
            extensions = first.get("extensions") or {}
            raise NexoApiError(200, "; ".join(e["message"] for e in result["errors"]), extensions.get("code"), extensions.get("errors"))
        return result["data"]

    # Schema -----------------------------------------------------------------------------------------

    async def list_object_types(self) -> list[dict[str, Any]]:
        return await self.rest("/api/v1/ontology/object-types")

    async def list_metrics(self, object_type: Optional[str] = None) -> list[dict[str, Any]]:
        return await self.rest("/api/v1/metrics", params={"objectType": object_type})

    async def install_template(self, template: str) -> dict[str, Any]:
        """Installs ready-made types. Installing them again changes nothing."""
        return await self.rest(f"/api/v1/templates/{template}/install", method="POST")

    # Objects ----------------------------------------------------------------------------------------

    async def create_object(self, object_type: str, properties: Mapping[str, Any]) -> dict[str, Any]:
        return await self.rest("/api/v1/objects", method="POST", json={"objectType": object_type, "properties": dict(properties)})

    async def upsert_object(self, object_type: str, external_id: str, properties: Mapping[str, Any], *, source: Optional[str] = None) -> dict[str, Any]:
        """Creates or updates an object by the id it has in another system. ``properties`` is the whole record."""
        return await self.rest("/api/v1/objects", method="PUT", json=dict(properties), params={"objectType": object_type, "externalId": external_id, "source": source})

    async def get_object(self, object_id: str) -> dict[str, Any]:
        return await self.rest(f"/api/v1/objects/{object_id}")

    async def find_object(self, object_type: str, external_id: str, *, source: Optional[str] = None) -> Optional[dict[str, Any]]:
        """None if there is no object with this id at the source."""
        try:
            return await self.rest("/api/v1/objects", params={"objectType": object_type, "externalId": external_id, "source": source})
        except NexoApiError as e:
            if e.status == 404 and e.code == "NOT_FOUND":
                return None
            raise

    async def update_object(self, object_id: str, changes: Mapping[str, Any], *, expected_version: Optional[int] = None) -> dict[str, Any]:
        """Changes the given properties; ``None`` removes one. With ``expected_version``, a concurrent change leads to the code ``CONFLICT``."""
        return await self.rest(f"/api/v1/objects/{object_id}", method="PATCH", json=dict(changes), params={"expectedVersion": expected_version})

    async def delete_object(self, object_id: str, *, expected_version: Optional[int] = None) -> None:
        await self.rest(f"/api/v1/objects/{object_id}", method="DELETE", params={"expectedVersion": expected_version})

    async def search_objects(self, object_type: str, filter: Sequence[Mapping[str, Any]] = (), *, sort_by: Optional[str] = None, descending: bool = False,
                             limit: int = 50, cursor: Optional[str] = None) -> dict[str, Any]:
        """One page: ``items``, ``hasNextPage`` and ``cursor``. A filter is ``{"property": "country", "operator": "EQUALS", "value": "CH"}``."""
        data = await self.gql(operations.SEARCH_OBJECTS, {
            "objectType": object_type, "filter": [dict(f) for f in filter], "sort": {"property": sort_by, "descending": descending} if sort_by else None,
            "pagination": {"limit": limit, "cursor": cursor}})
        return data["searchObjects"]

    async def iterate_objects(self, object_type: str, filter: Sequence[Mapping[str, Any]] = (), *, sort_by: Optional[str] = None,
                              descending: bool = False) -> AsyncIterator[dict[str, Any]]:
        """All matching objects, loaded page by page."""
        cursor: Optional[str] = None
        while True:
            page = await self.search_objects(object_type, filter, sort_by=sort_by, descending=descending, limit=200, cursor=cursor)
            for item in page["items"]:
                yield item
            if not page["hasNextPage"]:
                return
            cursor = page["cursor"]

    async def count_objects(self, object_type: str, filter: Sequence[Mapping[str, Any]] = ()) -> int:
        data = await self.gql(operations.COUNT_OBJECTS, {"objectType": object_type, "filter": [dict(f) for f in filter]})
        return data["searchObjects"]["totalCount"]

    async def aggregate_objects(self, object_type: str, operation: str, *, property: Optional[str] = None, group_by: Optional[str] = None,
                                filter: Sequence[Mapping[str, Any]] = ()) -> list[dict[str, Any]]:
        data = await self.gql(operations.AGGREGATE_OBJECTS, {"objectType": object_type, "operation": operation, "property": property, "groupBy": group_by,
                                                             "filter": [dict(f) for f in filter]})
        return data["aggregateObjects"]

    async def semantic_search(self, query: str, object_type: str, *, limit: int = 10) -> list[dict[str, Any]]:
        """Objects whose text is close in meaning: ``similarity`` and ``object``."""
        data = await self.gql(operations.SEMANTIC_SEARCH, {"query": query, "objectType": object_type, "limit": limit})
        return data["semanticSearch"]

    # Links ------------------------------------------------------------------------------------------

    async def create_link(self, link_type: str, source_id: str, target_id: str, properties: Optional[Mapping[str, Any]] = None) -> dict[str, Any]:
        return await self.rest("/api/v1/links", method="POST", json={"linkType": link_type, "sourceId": source_id, "targetId": target_id, "properties": dict(properties or {})})

    async def update_link(self, link_id: str, changes: Mapping[str, Any]) -> dict[str, Any]:
        return await self.rest(f"/api/v1/links/{link_id}", method="PATCH", json=dict(changes))

    async def delete_link(self, link_id: str) -> None:
        await self.rest(f"/api/v1/links/{link_id}", method="DELETE")

    async def linked_objects(self, object_id: str, link_type: str, *, direction: str = "OUTGOING", limit: int = 50) -> list[dict[str, Any]]:
        """The links of an object, each with ``properties`` and the ``object`` at the other end."""
        data = await self.gql(operations.LINKED_OBJECTS, {"id": object_id, "linkType": link_type, "direction": direction, "limit": limit})
        return data["getObject"]["links"]

    # Values over time -------------------------------------------------------------------------------

    async def observations(self, object_id: str, metric: str, *, start: Optional[str] = None, end: Optional[str] = None, latest: Optional[int] = None,
                           frequency: Optional[str] = None, source: Optional[str] = None, known_at: Optional[str] = None, history: bool = False) -> list[dict[str, Any]]:
        """Values of a metric in the order of time. ``start`` and ``end`` limit the last day of the periods."""
        result = await self.rest(f"/api/v1/objects/{object_id}/observations", params={
            "metric": metric, "from": start, "to": end, "latest": latest, "frequency": frequency, "source": source, "knownAt": known_at, "history": "true" if history else None})
        return result["values"]

    async def screen(self, object_type: str, **request: Any) -> dict[str, Any]:
        """Objects by the last values of their metrics, see docs/observations.md for the request."""
        return await self.rest("/api/v1/screen", method="POST", json={"objectType": object_type, **request})

    # Sending data -----------------------------------------------------------------------------------

    async def push_objects(self, items: Iterable[Mapping[str, Any]], *, source: Optional[str] = None, run: Optional[str] = None,
                           replace_links: bool = False) -> dict[str, Any]:
        """Creates and updates any number of objects with their links, see docs/batch.md. Sending them again changes nothing."""
        return await self._push("/api/v1/objects/batch", items, {"source": source, "run": run, "replaceLinks": "true" if replace_links else None})

    async def push_observations(self, items: Iterable[Mapping[str, Any]], *, source: Optional[str] = None, run: Optional[str] = None) -> dict[str, Any]:
        """Stores any number of values over time, see docs/observations.md."""
        return await self._push("/api/v1/observations/batch", items, {"source": source, "run": run})

    async def _push(self, path: str, items: Iterable[Mapping[str, Any]], params: Mapping[str, Any], portion: int = 5000) -> dict[str, Any]:
        """Sends portions, so that a repeated request repeats little. The counts are added up."""
        total: dict[str, Any] = {"rejected": 0, "rejections": []}
        lines: list[bytes] = []
        offset = 0

        async def flush() -> None:
            nonlocal offset
            result = await self._send("POST", path, b"\n".join(lines), "application/x-ndjson", {k: v for k, v in params.items() if v is not None})
            for name, value in result.items():
                if name == "rejections":
                    total[name] += [{**r, "index": r["index"] + offset} for r in value]
                else:
                    total[name] = total.get(name, 0) + value
            offset += len(lines)
            lines.clear()

        for item in items:
            lines.append(_encode(item))
            if len(lines) == portion:
                await flush()
        if lines or offset == 0:
            await flush()
        return total

    async def start_run(self, connector_id: str) -> str:
        """Groups several deliveries of one source. Pass the id as ``run``, and end it with :meth:`finish_run`."""
        return (await self.rest(f"/api/v1/connectors/{connector_id}/runs", method="POST"))["id"]

    async def finish_run(self, connector_id: str, run: str, *, error: Optional[str] = None, complete: bool = False, allow_mass_delete: bool = False) -> dict[str, Any]:
        """``complete`` means that the run contained every object of the source; the others are deleted."""
        return await self.rest(f"/api/v1/connectors/{connector_id}/runs/{run}/finish", method="POST",
                               json={"error": error, "complete": complete, "allowMassDelete": allow_mass_delete})

    # Agent ------------------------------------------------------------------------------------------

    async def agent_chat(self, message: str, *, session_id: Optional[str] = None) -> dict[str, Any]:
        """Asks the agent. Pass ``sessionId`` of the answer to go on with the conversation."""
        return (await self.gql(operations.AGENT_CHAT, {"sessionId": session_id, "message": message}))["agentChat"]


def _encode(value: Any) -> bytes:
    try:
        return jsonlib.dumps(value, ensure_ascii=False, separators=(",", ":"), allow_nan=False).encode()
    except TypeError:   # contains decimals, dates or mappings of another kind
        return _exact(value).encode()


def _exact(value: Any) -> str:
    """Writes decimals with all their digits, and dates in ISO format."""
    if isinstance(value, Decimal):
        if not value.is_finite():
            raise ValueError(f"{value} cannot be sent")
        return format(value, "f")
    if isinstance(value, Mapping):
        return "{" + ",".join(jsonlib.dumps(str(k), ensure_ascii=False) + ":" + _exact(v) for k, v in value.items()) + "}"
    if isinstance(value, (list, tuple)):
        return "[" + ",".join(map(_exact, value)) + "]"
    if hasattr(value, "isoformat"):
        return jsonlib.dumps(value.isoformat())
    return jsonlib.dumps(value, ensure_ascii=False, allow_nan=False)


def _pause(response: httpx.Response, attempt: int) -> float:
    try:
        return min(60.0, float(response.headers.get("retry-after", "")))
    except ValueError:
        return float(2 ** attempt)


def _error(response: httpx.Response) -> NexoApiError:
    """Problems follow RFC 9457."""
    try:
        problem = response.json()
        message = problem.get("detail") or problem.get("title") or f"HTTP {response.status_code}"
        return NexoApiError(response.status_code, message, problem.get("code"), problem.get("errors"))
    except (ValueError, AttributeError):
        return NexoApiError(response.status_code, f"HTTP {response.status_code}")
