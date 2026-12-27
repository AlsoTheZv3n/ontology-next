# Values over time

A **metric** says what is measured: revenue, a closing price, a lab value. An **observation** is one value of a metric for
one object, for a period (`start` and `end`) or at a moment (`end` only).

```
GET  /api/v1/metrics?objectType=Company        permission schema:read
POST /api/v1/metrics                           permission schema:write
```

```json
{"apiName": "revenue", "displayName": "Revenue", "description": "Income from ordinary business in the period",
 "monetary": true, "objectType": "Company"}
```

- `monetary` metrics need a `currency` with every value. `unit` says what other values count (`shares`, `%`), or what an
  amount refers to (`per share`).
- `frequency` applies to values at a moment, such as `DAILY` for a closing price. Periods show it by their length: about 91
  days are `QUARTERLY`, about 365 `YEARLY`. Other lengths, such as the first nine months of a year, have none.
- What a metric counts cannot be changed later. Metrics are part of templates and exports.

## Sending values

`POST /api/v1/observations/batch` (permission `objects:write`) takes up to 10 000 values, or any number as
`application/x-ndjson`, with `source` and `run` as in [Sending data](batch.md).

```json
{"source": "edgar", "items": [
  {"objectType": "Company", "externalId": "0000320193", "metric": "revenue", "start": "2023-10-01", "end": "2024-09-28",
   "value": 391035000000, "currency": "USD", "reference": "0000320193-24-000123", "publishedAt": "2024-11-01"}]}
```

- The object is named by `objectId`, or by `objectType` and the `externalId` it has at the source (`objectSource` for the id
  at another one).
- A value that is known already changes nothing. A different one for the same period is a **restatement**: it becomes the
  current value, and the earlier one stays with the time during which it was valid. Publications can arrive in any order if
  they have `publishedAt`.
- Values that do not fit are reported with their position; the others are written.

## Reading values

```
GET /api/v1/objects/{id}/metrics                              which metrics an object has, with their last value
GET /api/v1/objects/{id}/observations?metric=revenue&frequency=YEARLY&latest=5
```

| Parameter | |
|---|---|
| `from`, `to` | periods that end between these days |
| `latest` | only the last ones |
| `frequency` | `DAILY`, `WEEKLY`, `MONTHLY`, `QUARTERLY`, `YEARLY` |
| `source` | name of a data source |
| `knownAt` | what was known on this day |
| `history` | every value a period ever had, from all sources |

Without `source`, each period has one value: the one that was entered on the platform, otherwise the one from the source
with the lowest `priority`. At most the last 10 000 values are returned.

In GraphQL, objects have the field `observations(metric:, range:)`, and `getMetrics` lists the metrics. Lists of objects load
their values with one query per metric.

The design is explained in [ADR 0004](adr/0004-observations.md).
