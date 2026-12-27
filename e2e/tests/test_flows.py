"""The documented flows, one after the other as a person or program would do them."""
import httpx
import pytest
from conftest import PASSWORD, URL, eventually, new_workspace

from nexo_ontology import NexoApiError


def objects(person, object_type, arguments=""):
    return person.gql(f'{{ searchObjects(objectType: "{object_type}"{", " + arguments if arguments else ""}) {{ items {{ id properties version }} totalCount hasNextPage cursor }} }}')["searchObjects"]


def test_register_log_in_and_log_out():
    workspace = new_workspace("session")
    login = {"tenant": workspace.slug, "email": workspace.owner.email, "password": PASSWORD}
    assert httpx.post(f"{URL}/api/auth/login", json={**login, "password": "wrong-wrong-wrong"}).status_code == 401
    with httpx.Client(base_url=URL, headers={"X-Requested-With": "XMLHttpRequest"}) as browser:
        assert browser.post("/api/auth/login", json=login).json()["tenant"]["slug"] == workspace.slug
        renewed = browser.post("/api/auth/refresh")
        assert renewed.status_code == 200 and renewed.json()["accessToken"]
        assert browser.post("/api/auth/logout").status_code in (200, 204)
        assert browser.post("/api/auth/refresh").status_code == 401
    assert httpx.get(f"{URL}/api/v1/ontology/object-types").status_code == 401


async def test_schema_and_objects_with_validation():
    workspace = new_workspace("schema")
    async with workspace.sdk() as nexo:
        await nexo.rest("/api/v1/ontology/object-types", method="POST", json={"apiName": "Machine", "displayName": "Machine", "properties": [
            {"apiName": "serial", "displayName": "Serial number", "dataType": "STRING", "isRequired": True, "isPrimaryKey": True},
            {"apiName": "state", "displayName": "State", "dataType": "ENUM", "enumValues": ["running", "stopped"]}, {"apiName": "hours", "displayName": "Hours", "dataType": "INTEGER"}]})
        with pytest.raises(NexoApiError) as wrong:
            await nexo.create_object("Machine", {"state": "broken", "hours": "many", "colour": "red"})
        assert {d["field"] for d in wrong.value.details} >= {"serial", "state", "hours"}
        machine = await nexo.create_object("Machine", {"serial": "M-1", "state": "running", "hours": 5})
        with pytest.raises(NexoApiError, match="already exists"):
            await nexo.create_object("Machine", {"serial": "M-1"})
        changed = await nexo.update_object(machine["id"], {"hours": 6}, expected_version=machine["version"])
        with pytest.raises(NexoApiError) as outdated:
            await nexo.update_object(machine["id"], {"hours": 7}, expected_version=machine["version"])
        assert outdated.value.code == "CONFLICT" and changed["properties"]["hours"] == 6
        history = (await nexo.gql("query($id: ID!) { getObjectHistory(objectId: $id) { version properties } }", {"id": machine["id"]}))["getObjectHistory"]
        assert [h["properties"]["hours"] for h in history] == [6, 5]
        await nexo.delete_object(machine["id"])
        with pytest.raises(NexoApiError) as gone:
            await nexo.get_object(machine["id"])
        assert gone.value.status == 404


async def test_links_are_followed_in_both_directions(shop):
    async with shop.sdk() as nexo:
        customer = await nexo.find_object("Customer", "c3")
        orders = await nexo.linked_objects(customer["id"], "placed")
        assert sorted(o["object"]["properties"]["no"] for o in orders) == ["A5", "A6"]
        [back] = await nexo.linked_objects(orders[0]["object"]["id"], "placed", direction="INCOMING")
        assert back["object"]["id"] == customer["id"]
        graph = (await nexo.gql("query($id: ID!) { loadObjectGraph(rootObjectId: $id, depth: 1) { nodes { objectType } edges { linkType } } }", {"id": customer["id"]}))["loadObjectGraph"]
        assert len(graph["nodes"]) == 3 and len(graph["edges"]) == 2
        with pytest.raises(NexoApiError) as second_owner:
            await nexo.create_link("placed", (await nexo.find_object("Customer", "c4"))["id"], orders[0]["object"]["id"])
        assert second_owner.value.code == "CONFLICT", "an order belongs to one customer"


def test_filter_sort_and_pages(shop):
    page = objects(shop.owner, "Order", 'filter: [{property: "total", operator: GREATER_THAN, value: 100}], sort: {property: "total", descending: true}, pagination: {limit: 10}')
    assert (page["totalCount"], page["hasNextPage"], page["items"][0]["properties"]["no"]) == (14, True, "A24")
    rest = objects(shop.owner, "Order", 'filter: [{property: "total", operator: GREATER_THAN, value: 100}], sort: {property: "total", descending: true}, pagination: {limit: 10, cursor: "%s"}' % page["cursor"])
    assert [o["properties"]["no"] for o in rest["items"]] == ["A14", "A13", "A12", "A11"] and not rest["hasNextPage"]


async def test_search_by_meaning():
    workspace = new_workspace("semantic")
    async with workspace.sdk() as nexo:
        await nexo.rest("/api/v1/ontology/object-types", method="POST", json={"apiName": "Note", "displayName": "Note", "properties": [{"apiName": "text", "displayName": "Text", "dataType": "STRING"}]})
        for text in ("The invoice was paid too late", "The cat sleeps on the sofa", "Our server crashed during the night"):
            await nexo.create_object("Note", {"text": text})
    query = "query($q: String!) { semanticSearch(query: $q, objectType: \"Note\", limit: 3) { similarity object { properties } } }"
    found = eventually(lambda: (r := workspace.owner.gql(query, q="a computer failure")["semanticSearch"]) and len(r) == 3 and r)
    assert "server" in found[0]["object"]["properties"]["text"]


def test_an_action_waits_for_approval(shop):
    owner, member = shop.owner, shop.invite("MEMBER")
    owner.gql('mutation { registerActionType(input: {apiName: "closeOrder", displayName: "Close order", targetObjectType: "Order", requiresApproval: true}) { id } }')
    order = objects(member, "Order", 'filter: [{property: "no", operator: EQUALS, value: "A1"}]')["items"][0]
    proposed = member.gql('mutation($id: ID!) { executeAction(actionType: "closeOrder", objectId: $id, params: {status: "closed"}) { auditLogId status } }', id=order["id"])["executeAction"]
    assert proposed["status"] == "PENDING_APPROVAL"
    assert objects(owner, "Order", 'filter: [{property: "no", operator: EQUALS, value: "A1"}]')["items"][0]["properties"]["status"] == "open"
    decided = owner.gql('mutation($id: ID!) { decideAction(id: $id, approved: true) { status } }', id=proposed["auditLogId"])["decideAction"]
    assert decided["status"] == "EXECUTED"
    assert objects(owner, "Order", 'filter: [{property: "no", operator: EQUALS, value: "A1"}]')["items"][0]["properties"]["status"] == "closed"


def test_the_agent_answers_with_tools_and_proposes_changes(shop):
    chat = "mutation($m: String!) { agentChat(message: $m) { sessionId message inputTokens cost toolCalls { tool error } pendingApprovals { id status } } }"
    answer = shop.owner.gql(chat, m="How many customers per city?")["agentChat"]
    assert answer["message"] == "Aarau: 4, Basel: 4, Chur: 4"
    assert [c["tool"] for c in answer["toolCalls"]] == ["aggregate"] and answer["cost"] > 0
    shop.owner.gql('mutation { registerActionType(input: {apiName: "closeByAgent", displayName: "Close order", targetObjectType: "Order"}) { id } }')
    proposal = shop.owner.gql(chat, m="Please close order A2")["agentChat"]
    assert [p["status"] for p in proposal["pendingApprovals"]] == ["PENDING_APPROVAL"]
    assert objects(shop.owner, "Order", 'filter: [{property: "no", operator: EQUALS, value: "A2"}]')["items"][0]["properties"]["status"] == "open"
    shop.owner.gql("mutation($s: ID!, $a: ID!) { confirmAgentAction(sessionId: $s, approvalId: $a, approved: true) { status } }", s=proposal["sessionId"], a=proposal["pendingApprovals"][0]["id"])
    assert objects(shop.owner, "Order", 'filter: [{property: "no", operator: EQUALS, value: "A2"}]')["items"][0]["properties"]["status"] == "closed"


def test_a_data_source_is_loaded():
    workspace = new_workspace("source")
    owner = workspace.owner
    owner.call("POST", "/api/v1/ontology/object-types", 201, json={"apiName": "Client", "displayName": "Client", "properties": [
        {"apiName": n, "displayName": n, "dataType": t} for n, t in (("name", "STRING"), ("email", "STRING"), ("city", "STRING"), ("revenue", "DECIMAL"))]})
    source = owner.call("POST", "/api/v1/connectors", 201, json={
        "apiName": "crm", "connectorType": "REST_API", "targetObjectType": "Client", "columnMapping": {"company": "name", "mail": "email"},
        "config": {"url": "http://stubs:9000/customers", "authToken": "crm-token", "idField": "id", "dataPath": "$.data", "pagination": {"type": "PAGE", "param": "page"}}})
    assert "crm-token" not in str(source)
    run = owner.call("POST", f"/api/v1/connectors/{source['id']}/sync", 202)
    done = eventually(lambda: (r := owner.call("GET", f"/api/v1/connectors/{source['id']}/runs/{run['id']}"))["status"] not in ("QUEUED", "RUNNING") and r)
    assert (done["status"], done["created"], done["rejected"]) == ("SUCCESS", 45, 0), done
    client = objects(owner, "Client", 'filter: [{property: "name", operator: EQUALS, value: "Customer 007"}]')["items"][0]
    assert client["properties"] == {"name": "Customer 007", "email": "info7@customer7.example", "city": "Basel", "revenue": 7000}
    lineage = owner.call("GET", f"/api/v1/lineage/{client['id']}")
    assert {e["sourceName"] for e in lineage} == {"crm"}


async def test_workspaces_do_not_see_each_other(shops):
    first, second = shops
    async with first.sdk() as mine, second.sdk() as theirs:
        customer = await theirs.find_object("Customer", "c1")
        assert (await mine.find_object("Customer", "c1"))["id"] != customer["id"]
        for attempt in (mine.get_object(customer["id"]), mine.update_object(customer["id"], {"city": "Bern"}), mine.delete_object(customer["id"])):
            with pytest.raises(NexoApiError) as refused:
                await attempt
            assert refused.value.status == 404
        assert (await theirs.get_object(customer["id"]))["properties"]["city"] == "Basel"
        assert first.slug in str((await mine.search_objects("Customer"))["items"]) and second.slug not in str((await mine.search_objects("Customer", limit=200))["items"])


def test_a_person_is_erased():
    workspace = new_workspace("privacy")
    owner = workspace.owner
    owner.call("POST", "/api/v1/ontology/object-types", 201, json={"apiName": "Contact", "displayName": "Contact", "properties": [
        {"apiName": n, "displayName": n, "dataType": "STRING"} for n in ("name", "email", "city")]})
    ann = owner.call("POST", "/api/v1/objects", 201, json={"objectType": "Contact", "properties": {"name": "Ann Example", "email": "ann@example.org", "city": "Aarau"}})["id"]
    ben = owner.call("POST", "/api/v1/objects", 201, json={"objectType": "Contact", "properties": {"name": "Ben Example", "email": "ben@example.org", "city": "Aarau"}})["id"]
    request = {"identifiers": ["ann@example.org"], "mode": "EXACT", "reason": "Request of 1 December"}
    preview = owner.call("POST", "/api/v1/privacy/erasure/preview", json=request)
    assert [o["id"] for o in preview["objects"]] == [ann]
    workspace.invite("MEMBER").call("POST", "/api/v1/privacy/erasure", 403, json=request)
    assert owner.call("POST", "/api/v1/privacy/erasure", json=request)["executed"]
    assert owner.call("GET", f"/api/v1/objects/{ann}")["properties"] == {"city": "Aarau"}
    assert owner.call("GET", f"/api/v1/objects/{ben}")["properties"]["name"] == "Ben Example"
    everything = str(owner.gql("query($id: ID!) { getObjectHistory(objectId: $id) { properties } }", id=ann)) + str(owner.call("GET", f"/api/v1/lineage/{ann}")) \
        + str(owner.call("GET", "/api/v1/audit"))
    assert "ann@example.org" not in everything and "Ann Example" not in everything


def test_the_user_interface_passes_requests_on():
    import os
    ui = os.environ.get("NEXO_UI_URL", "http://localhost:13005")
    assert "<div id=\"root\">" in httpx.get(ui).text
    assert httpx.get(f"{ui}/api/v1/ontology/object-types").status_code == 401
