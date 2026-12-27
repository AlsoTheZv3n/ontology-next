# Export and import

`POST /api/v1/data/exports` (permission `export:run`) writes the data of the workspace to a ZIP file in the background.
`GET /api/v1/data/transfers/{id}` shows the progress. When it is finished, `POST /api/v1/data/transfers/{id}/download-link`
returns an address that works for ten minutes without login. The file is deleted after `EXPORT_RETENTION` (7 days).

All parts show the same moment. `parts` limits the export, for example `{"parts": ["OBJECTS", "LINKS"]}`.

| File | Content, one JSON document per line |
|---|---|
| `manifest.json` | format, version, time, parts |
| `schema.json` | object types, link types, metrics and match rules |
| `objects.jsonl` | `id`, `type`, `properties`, `version`, `createdAt`, `updatedAt`, `sources` (ids in the systems it came from) |
| `links.jsonl` | `type`, `sourceId`, `targetId`, `createdAt` |
| `observations.jsonl` | [values over time](observations.md) with source and earlier values |
| `history.jsonl` | every earlier state of an object, deleted objects included |
| `lineage.jsonl` | every change of a property and where it came from |
| `comments.jsonl`, `actions.jsonl` | comments and executed actions |

Not included: users, API keys, credentials and definitions of data sources, workflows, dashboards, conversations with the
agent and the audit trail (`GET /api/v1/audit/export`).

## Import

Upload the file to `POST /api/v1/files`, then call `POST /api/v1/data/imports` with its id (owners only). Types that are
missing are created; types that exist keep their definition. Objects and links are created with new ids. The ids of the
export stay known, so importing a file again updates the objects instead of creating them twice. Values over
time keep their source; a source that is missing is created as one of type `PUSH`. History, lineage, comments and actions are
not imported.

Every object passes the same checks as one that a person enters. Objects and links that do not fit are left out; the
progress counts them as `rejectedObjects`, `rejectedLinks` and `rejectedObservations`.
