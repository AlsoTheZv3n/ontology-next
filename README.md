# NextOntology

A platform that turns data from many sources into one model of things and their relations: companies, their officers,
filings and figures, or whatever you define. People look at it in a browser, programs over an API, and an agent answers
questions about it. It is made for several customers (workspaces) on one installation, which never see each other's data.

## Start

Docker is all you need.

```sh
sh docker/create-env.sh            # writes .env with random passwords and keys
docker compose up --detach --build --wait
```

The user interface is at <http://localhost:3005>. To create the first workspace there, set `REGISTRATION_ENABLED=true` in
`.env` before the start. Otherwise, the operator from `.env` creates workspaces, see [permissions](docs/permissions.md).

In a new workspace, open *Schema → Templates* and install one, or define your own object types. Every setting is explained
in [`.env.example`](.env.example). Keep a copy of `NEXO_ENCRYPTION_KEY`: without it, stored credentials and encrypted values are lost.

## Use the API

Create an API key in the user interface (*API keys*) with the permissions that a program needs. This is the Python
library from [`sdks/`](sdks/README.md), which also has one for TypeScript:

```python
import os
from nexo_ontology import NexoClient

nexo = NexoClient(os.environ["NEXO_URL"], os.environ["NEXO_API_KEY"])   # such as http://localhost:8081
await nexo.rest("/api/v1/templates/finance/install", method="POST")

company = await nexo.upsert_object("Company", "0000320193", {"name": "Apple Inc.", "ticker": "AAPL", "country": "US"})
await nexo.push_observations([
    {"objectType": "Company", "externalId": "0000320193", "metric": "revenue", "currency": "USD", "value": value,
     "start": f"{year}-01-01", "end": f"{year}-12-31", "reference": f"Annual report {year}"}
    for year, value in ((2023, 383_285_000_000), (2024, 391_035_000_000))])
```

GraphQL (`POST /graphql`) reads what you need in one request:

```graphql
{
  searchObjects(objectType: "Company", filter: [{property: "country", operator: EQUALS, value: "US"}]) {
    totalCount
    items { id properties observations(metric: "revenue", range: {latest: 2}) { end value currency reference } }
  }
}
```

```graphql
{
  semanticSearch(query: "maker of phones and computers", objectType: "Company", limit: 3) {
    similarity
    object { id properties }
  }
}
```

With a language model in `.env` (`NEXO_LLM_PROVIDER`), the agent answers from the same data and names its sources:

```graphql
mutation {
  agentChat(message: "Which share should I buy?") { message toolCalls { tool } }
}
```

[`e2e/tests/test_readme.py`](e2e/tests/test_readme.py) runs these examples.

## What it does

| | |
|---|---|
| **Schema** | Object types, properties and links that every write is checked against. Templates for [finance](docs/templates/finance.md), CRM and [medical data](docs/templates/fhir.md) |
| **Data sources** | Databases, REST interfaces, CSV files, FHIR servers, accounts at other services, changes of a PostgreSQL database as they happen, or deliveries [over the API](docs/batch.md). See [data sources](docs/connectors.md) |
| **One object from several sources** | [Recognises duplicates](docs/duplicates.md), merges them, and can undo it. For each value it is known which source it comes from |
| **Values over time** | [Figures with their period, source and every correction](docs/observations.md), and searches by them |
| **Cohorts** | [Counts patients by criteria](docs/cohorts.md): diagnoses, medications, values, age and sex |
| **Search** | Filters, meaning, neighbours in the graph, and earlier states of an object |
| **Agent** | Answers with the tools of the platform. Changes are proposals that a person confirms. [External models](docs/language-models.md) do not learn whom the data is about |
| **Values from texts** | [Fills in a new object](docs/extraction.md) from an e-mail or a report, with the passage for every value; a person decides |
| **Functions** | [Formulas under a name and computed properties](docs/functions.md), without a way out of their input |
| **Workflows and approvals** | [What happens by itself](docs/workflows.md), actions that need a second person, and [states](docs/lifecycle.md) that objects go through |
| **Access** | [Roles, API keys and permissions](docs/permissions.md); the database itself [keeps workspaces apart](docs/adr/0001-tenant-isolation.md) |
| **Privacy** | Identifying values are [encrypted](docs/adr/0006-field-encryption.md), and an [access log](docs/access-log.md) shows who read them. [Data profiles](docs/adr/0007-data-profiles.md) hide fields or objects from some people. [Erasure of a person](docs/privacy.md), [export](docs/export.md) and an audit trail. Clinical data is refused unless [conditions are met](docs/adr/0005-medical-data.md) |

[`ingest/`](ingest/README.md) loads companies and figures from SEC EDGAR, FRED and Finnhub. Read
[the terms of the sources](docs/data-sources.md) first. Nothing in this software is investment or medical advice.

What is missing or planned is in the [issues](https://github.com/AlsoTheZv3n/ontology-next/issues).

## Develop

| Folder | Content | Tests |
|---|---|---|
| `backend/` | Java 21, Spring Boot, PostgreSQL with pgvector, Redis | `mvn verify` (needs Docker) |
| `frontend/` | React, TypeScript, Vite | `npm ci && npm test` |
| `sdks/` | libraries for TypeScript and Python | see [sdks](sdks/README.md) |
| `ingest/` | loads finance data | `pip install -e "ingest[dev]" && pytest ingest/tests` |
| `e2e/` | the whole platform, with invented data and a scripted language model | `python e2e/run.py` |
| `eval/` | questions to the agent and texts to extract from, with known answers, for a real model | see [eval/finance](eval/finance/README.md) and [eval/extraction](eval/extraction/README.md) |

`e2e/run.py` starts an installation of its own on other ports and removes it afterwards. It needs
`pip install -r e2e/requirements.txt` and `playwright install chromium`.

To work on the backend, start `docker compose up --detach --wait postgres redis`, then `mvn spring-boot:run` in `backend/`
with the values of `.env` in the environment. `npm run dev` in `frontend/` uses it.

Decisions with their reasons are in [`docs/adr/`](docs/adr/).

## License

[MIT](LICENSE)
