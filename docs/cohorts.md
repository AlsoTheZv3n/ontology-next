# Cohorts

A cohort is a group of patients that is defined by criteria, such as people with type 2 diabetes whose last HbA1c was above 7 %. It works with the types of the
[FHIR template](templates/fhir.md). The answer is a number; the patients themselves are shown only to those who may see them.

```
POST /api/v1/cohorts/runs                      permission cohorts:run
{"asOf": "2025-12-31",
 "definition": {"criteria": [
   {"kind": "CONDITION", "codes": ["E11"]},
   {"kind": "VALUE", "metric": "loinc_4548-4", "operator": "GREATER_THAN", "value": 7, "unit": "%", "withinMonths": 12},
   {"kind": "MEDICATION", "codes": ["A10A"], "absent": true},
   {"kind": "AGE", "from": 18, "to": 65},
   {"kind": "SEX", "values": ["female"]}]}}
```

All criteria have to be met. `asOf` is the day that ages and periods refer to, today if it is left out; what happened later does not count.

| Kind | Meaning | Fields |
|---|---|---|
| `CONDITION` | has a condition with one of the codes. Refuted ones and errors do not count; the date is `onsetDate`, or else `recordedDate` | `codes`, `system`, `subcodes`, `active`, `withinMonths`, `absent` |
| `MEDICATION` | has a prescription with one of the codes, by `prescribedOn`. Cancelled ones, drafts and errors do not count | the same |
| `VALUE` | the last value of a metric, compared with a number; without `operator`, any value | `metric`, `operator`, `value`, `unit`, `withinMonths`, `absent` |
| `AGE` | the age in the year of `asOf`, from the year of birth, because the date of birth is encrypted | `from`, `to` (included) |
| `SEX` | as the administration recorded it | `values` |

`"absent": true` turns a criterion around: no such condition, no such medication, no value.

## Codes

A code includes the more specific ones, unless `subcodes` is `false`. In ICD-10 and ATC these are the codes that start with it, with or without the dot: `E11` includes `E11.9`
and `E1165`. In every system they are the concepts below it that are linked with `narrower_than`, over any number of steps. The answer lists the codes of the data that each criterion covers;
look at them before you trust a number.

## Units

Values in different units are not compared. If a metric has values in several units, the criterion has to name one with `unit`; patients who have a value in another unit only do not meet it.

## The answer

```json
{"patients": 97, "population": 1000, "criteria": ["condition E11, including more specific codes", "last value of loinc_4548-4 in the last 12 months > 7 %"],
 "asOf": "2025-12-31", "dataAt": "2026-12-31T10:15:00Z", "codes": [[{"system": "http://hl7.org/fhir/sid/icd-10", "code": "E11.9", "display": "…"}], []],
 "fingerprint": "5f1c…", "definition": {…}}
```

Every answer is kept with its definition, the day it refers to and the moment at which the data was read. The same definition with the same `asOf` gives the same answer as long as the data
up to that day is the same. `fingerprint` tells whether it is about the same patients. `GET /api/v1/cohorts/runs` returns your own answers.

`/api/v1/cohorts` stores definitions under a name; `{"cohortId": …}` runs one of them.

## Who sees what

- `cohorts:run` (members and above) allows to define cohorts and to get numbers, `cohorts:members` (administrators and above) to list the patients with `POST /api/v1/cohorts/members`.
- `PUT /api/v1/settings/cohorts {"minimumCount": 5}` hides smaller numbers from those who may not see the patients: they get `"patients": null, "fewerThan": 5`. This protects against
  a look, not against somebody who compares several cohorts; the access log shows who asked for what.
- [Data profiles](adr/0007-data-profiles.md) apply: whoever does not see clinical data cannot ask for it, and patients of other wards are not counted.
- Every run is in the [access log](access-log.md) with its criteria.

The agent counts patients with the same function and names the criteria in its answer. It gets numbers, not patients.
