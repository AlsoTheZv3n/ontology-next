# Template: clinical data (FHIR R4)

`POST /api/v1/templates/fhir/install` creates the types below; the file is `backend/src/main/resources/templates/fhir.json`.
A data source of type `FHIR` fills them from a server. Read [ADR 0005](../adr/0005-medical-data.md) first: until it is reviewed,
a workspace accepts invented data only, after an owner has declared that with
`PUT /api/v1/settings/medical-data {"syntheticOnly": true}`.

## Resources

| FHIR | Object | Fields → properties |
|---|---|---|
| `Patient` | `Patient` | `identifier` (type `MR` preferred) → `identifier`; `name` (use `official` preferred) → `familyName`, `givenName`; `birthDate` → `birthDate`, `birthYear`; `gender` → `sex`; `deceasedDateTime` → `diedAt`; `address[0]` → `street`, `postalCode`, `city`, `country`; `telecom` (phone) → `phone` |
| `Practitioner` | `Practitioner` | `name[0]` → `name`; `identifier` → `identifier` |
| `Organization` | `Organization` | `name`; `type[0]` → `kind`; `address[0].city` → `city` |
| `Encounter` | `Encounter` | `type[0]` → `type`; `reasonCode[0]` → `reason`; `class.code` → `kind`; `status`; `period` → `startedAt`, `endedAt` |
| `Condition` | `Condition` | `code` → `code`, `text`; `clinicalStatus`; `verificationStatus`; `onsetDateTime` or `onsetPeriod.start` → `onsetDate`; `abatement…` → `endDate`; `recordedDate` |
| `Observation` with a number | value over time of the patient | metric `loinc_<code>`, `effectiveDateTime` → end, `valueQuantity` → value and UCUM unit, id → reference. The same for each `component`, such as systolic and diastolic pressure |
| other `Observation` | `Observation` | `code`, `text`, `category[0]`, `status`, `effectiveDateTime` → `observedAt`, `valueCodeableConcept` → `valueCode`, `valueString` → `valueText`; amounts with `<` or `>` → `value` |
| `MedicationRequest` | `MedicationRequest` | `medicationCodeableConcept` → `code`, `text`; `status`; `intent`; `authoredOn` → `prescribedOn`; `dosageInstruction[0].text` → `dosage` |
| every code used above | `Concept` | `system`, `code`, `display`; key `system|code` |

Numbers are [values over time](../observations.md), because a patient can have thousands of them. Their metrics are created
when they first occur. Observations that were `cancelled` or `entered-in-error` are left out. Dates without a day are left out.

## References

| FHIR | Link type | |
|---|---|---|
| `Patient.managingOrganization` | `managed_by` | Patient → Organization |
| `Encounter.subject`, `serviceProvider`, `participant[0].individual` | `encounter_of`, `encounter_at`, `attended_by` | Encounter → Patient, Organization, Practitioner |
| `Condition.subject`, `encounter`, `code` | `condition_of`, `diagnosed_in`, `has_code` | Condition → Patient, Encounter, Concept |
| `Observation.subject`, `encounter`, `code` | `observation_of`, `observed_in`, `observes` | Observation → Patient, Encounter, Concept |
| `MedicationRequest.subject`, `encounter`, `requester`, `medication…` | `prescribed_to`, `prescribed_in`, `prescribed_by`, `for_medication` | MedicationRequest → Patient, Encounter, Practitioner, Concept |

A reference to a resource that has not arrived yet waits for it. References to other servers are ignored.

## Classes of properties

`IDENTIFYING`: patient number, names, date of birth, address, phone; name and identifier of practitioners.
`CLINICAL`: codes, texts, dates of illness and treatment, results. `birthYear`, `sex` and `country` have no class.

## Code systems

No code list is part of this repository: the licences of ICD-10, ATC, LOINC and SNOMED CT differ by system and country. Codes
become objects when they occur in the data. For ICD-10 and ATC, the more general code follows from the text of the code; for
other systems, enter the link `narrower_than`. [Cohorts](../cohorts.md) use both.

## Data source

```json
{"apiName": "hospital", "connectorType": "FHIR", "synthetic": true,
 "config": {"url": "https://fhir.example.com/fhir", "authToken": "…", "resourceTypes": ["Patient", "Condition"], "pageSize": 200}}
```

Credentials as for [`REST_API`](../connectors.md). Without `resourceTypes`, all of the table are loaded. The first load is a
complete one; later ones ask with `_lastUpdated` for what changed. The number of records that
the server names is compared with what arrived: some servers end a long search early without saying so. Then the search is
continued, and if that does not help, the load fails instead of taking the missing records for deleted ones. `{"full": true}` finds deletions.

## Invented patients to try it

```sh
docker compose --profile medical up --detach      # http://localhost:8090/fhir
docker compose logs --follow synthea
```

starts a HAPI FHIR server and fills it with 1000 patients that [Synthea](https://synthetichealth.github.io/synthea/) makes up. The seed
is fixed, so everyone gets the same ones, with one year of their history (`SYNTHEA_YEARS`). Allow the backend to contact it with `OUTBOUND_ALLOWED_PRIVATE_HOSTS=fhir`, then create a
data source with the address `http://fhir:8080/fhir`. `python e2e/run.py --medical` does all of this and checks the result.

On an ordinary developer's computer, loading these 1161 patients with 133,000 resources took three and a half minutes, about 600 per
second.
