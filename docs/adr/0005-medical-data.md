# ADR 0005: Medical data: intended use, protection and the boundary to a medical device

Status: **proposed**, December 2026. Not reviewed yet. This is a decision record of the developers, not legal advice.
Before real patient data enters any installation, a person qualified in data protection and medical device law has to
review it and be named here.

| | |
|---|---|
| Reviewed by | – |
| Date | – |
| Result | – |

## Intended use

The platform brings together clinical data that exists already, and answers questions about groups of patients, for
research, quality management and administration.

It is **not** intended for diagnosis, triage, monitoring, or for proposing or deciding on a therapy, for single patients or
for groups. The user interface, the agent and the documentation say so. The agent describes what is in the data; it declines
questions that ask for a diagnosis or a treatment ([#56](https://github.com/AlsoTheZv3n/ontology-next/issues/56)).

## Data

Health data is particularly sensitive personal data under the Swiss Federal Act on Data Protection, and a special category
under Article 9 GDPR where people in the EU are concerned. Properties are therefore classified in the schema:

| Class | Examples | Consequence |
|---|---|---|
| `IDENTIFYING` | name, birth date, address, patient number | encrypted in the database, never in embeddings or logs ([#53](https://github.com/AlsoTheZv3n/ontology-next/issues/53)) |
| `CLINICAL` | diagnosis, medication, lab value | visible only with a data profile that allows it ([#55](https://github.com/AlsoTheZv3n/ontology-next/issues/55)), every read is logged ([#54](https://github.com/AlsoTheZv3n/ontology-next/issues/54)) |
| `NONE` | everything else | |

## Roles and duties

The organisation that enters the data decides about its use and is the **controller**. Whoever operates the installation for it
is a **processor** and needs a contract. Before the first real patient, the controller

- makes a data protection impact assessment,
- decides on the place of hosting; the platform itself sends nothing abroad (see [privacy](../privacy.md)),
- sets retention periods for objects, history and the access log,
- names who receives reports of a breach, and tests that process once.

## Boundary to a medical device

Software that is intended for diagnosis or treatment of single patients can be a medical device (Swiss MedDO, EU MDR).
What we do to stay outside of that, and what would change it:

| Function | Assessment |
|---|---|
| Storing, linking and showing data unchanged | no interpretation |
| Counting patients by criteria that a person sets ([#57](https://github.com/AlsoTheZv3n/ontology-next/issues/57)) | about groups, no statement about a single patient |
| Marking a value as outside of a reference range that came with the value | shows what the laboratory delivered; must not compute a range of its own |
| Alerts about a single patient, risk scores, dose calculation, proposed codes that are used for treatment | **not allowed** without a new decision and a new review |

New functions for medical data are checked against this table in their issue.

## External language models

Patient data does not leave the installation. A workspace with medical data uses a local model, or an external one only with
identifying values replaced before the request ([#56](https://github.com/AlsoTheZv3n/ontology-next/issues/56)).

## The switch

Until this record is reviewed, no real medical data can be loaded:

- A workspace accepts clinical data only after an owner has declared that it holds **synthetic data only**. Without that, objects
  and values of types with `CLINICAL` properties are refused, whatever the source.
- In such a workspace, a source of clinical data has to be marked as synthetic as well.
- `REAL` can be set only by the operator, and only if the installation runs with `MEDICAL_REAL_DATA=allowed`. The default is
  `blocked`. Every change is in the audit trail.

The switch protects against mistakes. It cannot recognise real data that someone declares as synthetic.
