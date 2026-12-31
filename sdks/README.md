# Client libraries

| Language | Package | Directory |
|---|---|---|
| TypeScript | `@nexoai/ontology-sdk` | [`typescript/`](typescript/) |
| Python 3.10 and later | `nexo-ontology` | [`python/`](python/) |

Neither is published yet. Install them from a clone of this repository:

```bash
npm install /path/to/ontology-next/sdks/typescript     # builds the package
pip install /path/to/ontology-next/sdks/python
```

Both offer the same: schema, objects, links, search, values over time, loads of any size, the agent, and `rest()` and `gql()`
for everything else. Errors are a `NexoApiError` with `status`, `code` (such as `VALIDATION_FAILED`, `CONFLICT`, `NOT_FOUND`)
and `details` with the single problems. Requests that were refused because of too much traffic are repeated.

Use an API key (`POST /api/v1/api-keys`) as token. A login lasts minutes only.

## TypeScript

```ts
import { NexoClient } from "@nexoai/ontology-sdk";

const nexo = new NexoClient({ baseUrl: "http://localhost:8081", token: process.env.NEXO_API_KEY });
const company = await nexo.upsertObject("Company", "0000320193", { name: "Apple Inc." });
for await (const c of nexo.iterateObjects("Company", { filter: [{ property: "country", operator: "EQUALS", value: "US" }] })) console.log(c.properties.name);
await nexo.pushObservations(values, { source: "edgar" });      // any number of values
```

### Types of your ontology

`nexo-generate` writes the object types, link types and metrics of a workspace as TypeScript types. With them, a wrong
property, link or metric is an error of the compiler:

```bash
NEXO_API_KEY=… npx nexo-generate --url http://localhost:8081 --out src/ontology.ts
npx nexo-generate --schema schema.json --out src/ontology.ts        # from a data export
npx nexo-generate --schema schema.json --out src/ontology.ts --check   # for CI: is the file up to date?
```

```ts
import { NexoClient, TypedClient } from "@nexoai/ontology-sdk";
import type { Ontology } from "./ontology.js";

const nexo = new TypedClient<Ontology>(new NexoClient({ baseUrl, token }));
const company = await nexo.create("Company", { name: "Alpha" });
await nexo.link("is_officer_of", person, company, { role: "CEO" });
const revenue = await nexo.observations(company, "revenue", { latest: 5 });
```

After a change of the ontology, generate the file again; the compiler then shows every place that has to change.

## Python

```python
from nexo_ontology import NexoClient

async with NexoClient("http://localhost:8081", api_key) as nexo:
    company = await nexo.upsert_object("Company", "0000320193", {"name": "Apple Inc."})
    async for c in nexo.iterate_objects("Company", [{"property": "country", "operator": "EQUALS", "value": "US"}]):
        print(c["properties"]["name"])
    await nexo.push_observations(values, source="edgar")
```

Numbers with a decimal point arrive as `Decimal`, and `Decimal` and dates can be sent.

## Tests

```bash
cd sdks/typescript && npm ci && npm test
cd sdks/python && pip install -e ".[dev]" && pytest
```

They need no platform. They also check every GraphQL operation against the schema in `backend/`. The contract tests call every
method of a running platform; CI starts one with `docker compose` for them:

```bash
NEXO_URL=http://localhost:8081 NEXO_API_KEY=… npm run test:contract
NEXO_URL=http://localhost:8081 NEXO_API_KEY=… pytest tests/test_contract.py
```
