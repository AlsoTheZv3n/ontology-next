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


def everything(resource_type, query=""):
    """All resources of a type, straight from the FHIR server."""
    page = fhir(f"/{resource_type}?_count=500{query}")
    while True:
        yield from (e["resource"] for e in page.get("entry", []))
        following = next((link["url"] for link in page["link"] if link["relation"] == "next"), None)
        if not following:
            return
        page = fhir(following.split("/fhir", 1)[1])


def test_cohorts_have_the_size_that_the_server_says(clinic):
    """Five reference cohorts, counted once by the platform and once from the resources."""
    patients = {p["id"]: p for p in everything("Patient")}
    conditions, drugs, hba1c = [], [], {}
    for c in everything("Condition"):
        verified = c.get("verificationStatus", {}).get("coding", [{}])[0].get("code")
        if verified not in ("refuted", "entered-in-error"):
            conditions.append((c["subject"]["reference"].split("/")[-1], c["code"]["coding"][0]["code"], c["clinicalStatus"]["coding"][0]["code"]))
    for m in everything("MedicationRequest"):
        if m["status"] not in ("cancelled", "draft", "entered-in-error"):
            drugs.append((m["subject"]["reference"].split("/")[-1], m["medicationCodeableConcept"]["coding"][0]["code"], m["status"]))
    for o in sorted(everything("Observation", "&code=4548-4"), key=lambda o: o["effectiveDateTime"]):
        if o["effectiveDateTime"] >= "2025-07-03":
            hba1c[o["subject"]["reference"].split("/")[-1]] = o["valueQuantity"]["value"]
    diabetes, hypertension = "44054006", "59621000"
    [drug] = [code for code, _ in sorted(((code, sum(d[1] == code for d in drugs)) for code in {d[1] for d in drugs}), key=lambda x: (-x[1], x[0]))[:1]]
    having = lambda code, active=False: {p for p, c, status in conditions if c == code and (not active or status in ("active", "recurrence", "relapse"))}
    taking = {p for p, c, status in drugs if c == drug and status == "active"}
    age = lambda p: 2026 - int(patients[p]["birthDate"][:4])
    everybody = set(patients)

    # The hierarchy of SNOMED CT is not in the data, so the more general code is entered with its link
    general = clinic.owner.call("POST", "/api/v1/objects", 201, json={"objectType": "Concept", "properties": {"key": "http://snomed.info/sct|73211009", "system": "http://snomed.info/sct", "code": "73211009", "display": "Diabetes mellitus"}})
    [specific] = clinic.owner.gql('{ searchObjects(objectType: "Concept", filter: [{property: "code", operator: EQUALS, value: "%s"}]) { items { id } } }' % diabetes)["searchObjects"]["items"]
    clinic.owner.call("POST", "/api/v1/links", 201, json={"linkType": "narrower_than", "sourceId": specific["id"], "targetId": general["id"]})

    condition = lambda code, **more: {"kind": "CONDITION", "codes": [code], **more}
    references = {
        "diabetes, by the more general code": ([condition("73211009")], having(diabetes)),
        "active hypertension from 60 on": ([condition(hypertension, active=True), {"kind": "AGE", "from": 60}], {p for p in having(hypertension, True) if age(p) >= 60}),
        "diabetes with a last HbA1c above 6 % within half a year": ([condition(diabetes), {"kind": "VALUE", "metric": "loinc_4548-4", "operator": "GREATER_THAN", "value": 6, "unit": "%", "withinMonths": 6}],
                                                                    {p for p in having(diabetes) if hba1c.get(p, 0) > 6}),
        "women with hypertension and without the most common drug": ([condition(hypertension), {"kind": "SEX", "values": ["female"]}, {"kind": "MEDICATION", "codes": [drug], "active": True, "absent": True}],
                                                                     {p for p in having(hypertension) - taking if patients[p]["gender"] == "female"}),
        "from 40 to 60 without a value for HbA1c": ([{"kind": "AGE", "from": 40, "to": 60}, {"kind": "VALUE", "metric": "loinc_4548-4", "withinMonths": 6, "absent": True}],
                                                    {p for p in everybody if 40 <= age(p) <= 60 and p not in hba1c}),
    }
    times, sizes = [], {}
    for name, (criteria, expected) in references.items():
        for _ in range(4):
            started = time.monotonic()
            run = clinic.owner.call("POST", "/api/v1/cohorts/runs", 201, json={"asOf": "2026-01-01", "definition": {"criteria": criteria}})
            times.append(time.monotonic() - started)
        assert run["population"] == len(patients)
        assert run["patients"] == len(expected), (name, run["criteria"])
        sizes[name] = run["patients"]
    print(f"\n{sizes}, slowest of {len(times)}: {max(times) * 1000:.0f} ms")
    assert all(sizes.values()) and sorted(times)[int(len(times) * .95) - 1] < 2
