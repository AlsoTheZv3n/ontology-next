"""Loads invented patients from a real FHIR server. Runs only with ``python e2e/run.py --medical``, because generating them takes a while."""
import json
import os
import re
import time
import urllib.request

import pytest
from conftest import eventually, new_workspace

FHIR = os.environ.get("NEXO_FHIR_URL")
pytestmark = pytest.mark.skipif(not FHIR, reason="only with --medical")


def fhir(path, resource=None):
    request = urllib.request.Request(FHIR + path, json.dumps(resource).encode() if resource else None, {"Content-Type": "application/fhir+json", "Accept": "application/fhir+json", "Cache-Control": "no-cache"},
                                     method="PUT" if resource else "GET")
    with urllib.request.urlopen(request, timeout=300) as answer:
        return json.load(answer)


def count(workspace, object_type):
    return workspace.owner.gql('query($t: String!) { searchObjects(objectType: $t) { totalCount } }', t=object_type)["searchObjects"]["totalCount"]


def sync(workspace, source, **options):
    run = workspace.owner.call("POST", f"/api/v1/connectors/{source['id']}/sync", 202, json=options)
    return eventually(lambda: (r := workspace.owner.call("GET", f"/api/v1/connectors/{source['id']}/runs/{run['id']}"))["status"] not in ("QUEUED", "RUNNING") and r, 3600)


@pytest.fixture(scope="module")
def clinic():
    workspace = new_workspace("clinic", plan="ENTERPRISE")
    workspace.owner.call("PUT", "/api/v1/settings/medical-data", json={"syntheticOnly": True})
    workspace.owner.call("POST", "/api/v1/templates/fhir/install")
    workspace.source = workspace.owner.call("POST", "/api/v1/connectors", 201, json={"apiName": "synthea", "connectorType": "FHIR", "synthetic": True, "config": {"url": "http://fhir:8080/fhir", "pageSize": 500}})
    return workspace


def test_a_thousand_patients(clinic):
    tested = clinic.owner.call("POST", f"/api/v1/connectors/{clinic.source['id']}/test")
    assert tested["success"], tested
    started = time.monotonic()
    run = sync(clinic, clinic.source)
    seconds = time.monotonic() - started
    assert run["status"] == "SUCCESS", (run, clinic.owner.call("GET", f"/api/v1/connectors/{clinic.source['id']}/rejected-records?limit=5"))
    print(f"\n{run['read']} resources in {seconds:.0f} s, {run['read'] / seconds:.0f} per second: {({t: count(clinic, t) for t in ('Patient', 'Encounter', 'Condition', 'Observation', 'MedicationRequest', 'Concept')})}")

    total = {t: fhir(f"/{t}?_summary=count&_total=accurate")["total"] for t in ("Patient", "Encounter", "Condition", "MedicationRequest", "Organization", "Practitioner")}
    assert total["Patient"] >= 1000
    assert {t: count(clinic, t) for t in total} == total
    # Every condition belongs to a patient and has a code, whatever came first
    [one] = clinic.owner.gql('{ searchObjects(objectType: "Condition", pagination: {limit: 1}) { items { of: linkedObjects(linkType: "condition_of") { objectType } code: linkedObjects(linkType: "has_code") { properties } } } }')["searchObjects"]["items"]
    assert one["of"] == [{"objectType": "Patient"}] and re.fullmatch(r"\d+", one["code"][0]["properties"]["code"])


def test_what_changes_at_the_server_is_all_that_is_loaded_later(clinic):
    patient = fhir("/Patient?_count=1")["entry"][0]["resource"]
    patient["address"] = [{"city": "Aarau", "country": "CH"}]
    fhir(f"/Patient/{patient['id']}", patient)
    run = sync(clinic, clinic.source)
    assert run["status"] == "SUCCESS" and run["updated"] == 1 and run["created"] == 0 and run["read"] < 1000, run
    changed = clinic.owner.gql('{ searchObjects(objectType: "Patient", filter: [{property: "city", operator: EQUALS, value: "Aarau"}]) { totalCount } }')
    assert changed["searchObjects"]["totalCount"] == 1
