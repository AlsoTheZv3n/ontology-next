"""Every method against a running platform: NEXO_URL and NEXO_API_KEY of a workspace that may be written to.

    NEXO_URL=http://localhost:8081 NEXO_API_KEY=… pytest tests/test_contract.py
"""
import os
import uuid
from decimal import Decimal

import pytest

from nexo_ontology import NexoApiError, NexoClient

pytestmark = pytest.mark.skipif("NEXO_API_KEY" not in os.environ, reason="NEXO_API_KEY is not set")

PY = "Py" + uuid.uuid4().hex[:8]


async def test_everything():
    async with NexoClient(os.environ.get("NEXO_URL", "http://localhost:8081"), os.environ["NEXO_API_KEY"]) as nexo:
        properties = [{"apiName": "name", "displayName": "Name", "dataType": "STRING", "isRequired": True}, {"apiName": "size", "displayName": "Size", "dataType": "DECIMAL"}]
        kind = await nexo.rest("/api/v1/ontology/object-types", method="POST", json={"apiName": PY, "displayName": PY, "properties": properties})
        await nexo.rest("/api/v1/ontology/link-types", method="POST", json={
            "apiName": f"{PY}_next", "displayName": "next", "sourceObjectTypeId": kind["id"], "targetObjectTypeId": kind["id"], "cardinality": "MANY_TO_MANY",
            "properties": [{"apiName": "note", "displayName": "Note", "dataType": "STRING"}]})
        await nexo.rest("/api/v1/metrics", method="POST", json={"apiName": f"{PY}_price", "displayName": "Price", "monetary": True, "objectType": PY, "frequency": "DAILY"})
        assert PY in [t["apiName"] for t in await nexo.list_object_types()]
        assert [m["apiName"] for m in await nexo.list_metrics(PY)][-1] == f"{PY}_price"

        first = await nexo.create_object(PY, {"name": "a kettle", "size": Decimal("1.5")})
        second = await nexo.upsert_object(PY, "ext-2", {"name": "a chair"})
        assert (await nexo.upsert_object(PY, "ext-2", {"name": "a wooden chair"}))["id"] == second["id"]
        assert (await nexo.find_object(PY, "ext-2"))["properties"] == {"name": "a wooden chair"}
        assert await nexo.find_object(PY, "ext-9") is None
        changed = await nexo.update_object(first["id"], {"size": None}, expected_version=1)
        assert changed["properties"] == {"name": "a kettle"} and (await nexo.get_object(first["id"]))["version"] == 2
        with pytest.raises(NexoApiError) as conflict:
            await nexo.update_object(first["id"], {"size": 3}, expected_version=1)
        assert conflict.value.code == "CONFLICT"
        with pytest.raises(NexoApiError) as invalid:
            await nexo.create_object(PY, {"size": 3})
        assert invalid.value.details[0]["field"] == "name"

        link = await nexo.create_link(f"{PY}_next", first["id"], second["id"], {"note": "x"})
        assert (await nexo.update_link(link["id"], {"note": "y"}))["properties"] == {"note": "y"}
        [neighbour] = await nexo.linked_objects(second["id"], f"{PY}_next", direction="INCOMING")
        assert neighbour["object"]["id"] == first["id"] and neighbour["properties"] == {"note": "y"}
        await nexo.delete_link(link["id"])
        assert await nexo.linked_objects(first["id"], f"{PY}_next") == []

        source = await nexo.rest("/api/v1/connectors", method="POST", json={"apiName": f"src-{PY}", "connectorType": "PUSH"})
        run = await nexo.start_run(source["id"])
        pushed = await nexo.push_objects([{"objectType": PY, "externalId": f"p{i}", "properties": {"name": f"part {i}", "size": i}} for i in range(230)]
                                         + [{"objectType": PY, "externalId": "bad", "properties": {}}], source=f"src-{PY}", run=run)
        assert (pushed["created"], pushed["rejected"], pushed["rejections"][0]["index"]) == (230, 1, 230)
        values = [{"objectType": PY, "externalId": "p1", "metric": f"{PY}_price", "end": f"2026-01-0{d}", "value": Decimal("9.90") + d, "currency": "CHF"} for d in (1, 2)]
        assert (await nexo.push_observations(values, source=f"src-{PY}", run=run))["created"] == 2
        assert (await nexo.push_observations(values, source=f"src-{PY}", run=run))["unchanged"] == 2
        assert (await nexo.finish_run(source["id"], run))["status"] == "PARTIAL"
        part = await nexo.find_object(PY, "p1", source=f"src-{PY}")
        assert [v["value"] for v in await nexo.observations(part["id"], f"{PY}_price", latest=1)] == [Decimal("11.90")]
        assert (await nexo.screen(PY, columns=[{"metric": f"{PY}_price"}], descending=True))["rows"][0]["id"] == part["id"]

        assert await nexo.count_objects(PY) == 232
        assert len([o async for o in nexo.iterate_objects(PY)]) == 232
        page = await nexo.search_objects(PY, [{"property": "size", "operator": "GREATER_THAN", "value": 227}], sort_by="size", descending=True, limit=1)
        assert page["items"][0]["properties"]["size"] == 229 and page["hasNextPage"]
        assert (await nexo.aggregate_objects(PY, "MAX", property="size"))[0]["value"] == 229
        assert isinstance(await nexo.semantic_search("furniture", PY), list)
        await nexo.delete_object(first["id"])
        assert await nexo.count_objects(PY) == 231
        assert "created" in await nexo.install_template("invoicing")
        try:
            assert (await nexo.agent_chat("How many object types are there?"))["message"]
        except NexoApiError as e:
            assert "language model" in str(e)   # none is configured
