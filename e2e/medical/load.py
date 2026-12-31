"""Fills a FHIR server with invented patients. The same seed gives the same patients, so nothing of it has to be in this repository.

Runs in the container of e2e/medical/Dockerfile. Does nothing if the server has patients already.
"""
import json
import os
import subprocess
import sys
import time
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

SERVER = os.environ.get("FHIR_URL", "http://fhir:8080/fhir")
PATIENTS = int(os.environ.get("SYNTHEA_PATIENTS", "1000"))
SEED = os.environ.get("SYNTHEA_SEED", "20260101")
YEARS = os.environ.get("SYNTHEA_YEARS", "1")   # of history before the reference date
RESOURCES = "Patient,Encounter,Condition,Observation,MedicationRequest,Organization,Practitioner"


def request(path: str, body: bytes | None = None, timeout: int = 600) -> dict:
    call = urllib.request.Request(SERVER + path, body, {"Content-Type": "application/fhir+json", "Accept": "application/fhir+json"})
    with urllib.request.urlopen(call, timeout=timeout) as answer:
        return json.load(answer)


def wait() -> None:
    for _ in range(300):
        try:
            request("/metadata", timeout=10)
            return
        except OSError:
            time.sleep(1)
    sys.exit("The FHIR server does not answer")


def generate(directory: Path) -> list[Path]:
    subprocess.run(["java", "-Xmx2g", "-jar", "/opt/synthea.jar", "-s", SEED, "-cs", SEED, "-r", "20260101", "-e", "20260101", "-p", str(PATIENTS),
                    f"--exporter.baseDirectory={directory}", f"--exporter.years_of_history={YEARS}", f"--exporter.fhir.included_resources={RESOURCES}",
                    "--exporter.fhir.use_us_core_ig=false", "--exporter.hospital.fhir.export=true", "--exporter.practitioner.fhir.export=true", "--generate.log_patients.detail=none"],
                   check=True, stdout=subprocess.DEVNULL)
    return sorted((directory / "fhir").glob("*.json"))


def post(file: Path) -> int:
    body = file.read_bytes()
    for attempt in range(4):
        try:
            return len(request("", body)["entry"])
        except urllib.error.HTTPError as e:
            if e.code not in (409, 412, 500) or attempt == 3:   # two transactions that touch the same record
                sys.exit(f"{file.name}: HTTP {e.code} {e.read()[:500]}")
            time.sleep(attempt + 1)
    return 0


def main() -> None:
    wait()
    if request("/Patient?_summary=count")["total"] > 0:
        print("The server has patients already")
        return
    started = time.monotonic()
    files = generate(Path("/data"))
    # Patients refer to hospitals and practitioners by their numbers
    first = [f for name in ("hospital", "practitioner") for f in files if f.name.startswith(name)]
    print(f"{len(files) - len(first)} patients generated in {time.monotonic() - started:.0f} s", flush=True)
    count = sum(post(f) for f in first)
    with ThreadPoolExecutor(int(os.environ.get("LOAD_THREADS", "6"))) as pool:
        for done, entries in enumerate(pool.map(post, [f for f in files if f not in first]), 1):
            count += entries
            if done % 100 == 0:
                print(f"{done} patients, {count} resources, {time.monotonic() - started:.0f} s", flush=True)
    print(f"{count} resources loaded in {time.monotonic() - started:.0f} s")


if __name__ == "__main__":
    main()
