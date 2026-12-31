# Sending data

Another system can send its records instead of being read by a [data source](connectors.md). Sending the same records
again changes nothing, so a job that failed halfway is simply repeated.

```
POST /api/v1/objects/batch            permission objects:write
```

```json
{
  "source": "edgar",
  "items": [
    {
      "objectType": "Person", "externalId": "0001214156",
      "properties": {"name": "COOK TIMOTHY D"},
      "links": [
        {"linkType": "is_officer_of", "targetExternalId": "0000320193", "properties": {"role": "Chief Executive Officer"}}
      ]
    }
  ]
}
```

- `externalId` is the id of the record at its source. The same id with the same type is the same object.
- `source` names a data source of type `PUSH`; ids belong to it, and the lineage names it. Without `source`, ids are
  common to all callers that leave it out.
- `properties` is the complete record: a property that was there before and is missing now is removed, unless another
  source has it. Edits made on the platform stay until the source changes the same property. Leave `properties` out to
  add links only.
- `"deleted": true` withdraws the record.

## Links

`targetExternalId` is looked up at the same source, or at `targetSource`. If the other object is not there yet, the link
waits for it. `"incoming": true` turns the direction around. Links are added; with `"replaceLinks": true` the ones an item
names become the only ones of this type from this source.

## Answer

```json
{"created": 1, "updated": 0, "unchanged": 0, "deleted": 0, "changedLinks": 1, "waitingLinks": 0, "rejected": 1,
 "rejections": [{"index": 4, "objectType": "Company", "externalId": "x", "reasons": [{"field": "name", "message": "is required"}]}]}
```

Items that do not fit are reported, up to 1000 of them; the others are written.

## Large loads

A JSON request takes up to 1000 items. For more, send one item per line as `application/x-ndjson`, with `source`, `run` and
`replaceLinks` in the query; the limit is `MAX_UPLOAD_SIZE`. Items are written in portions of 500 while the rest arrives.
For values over time, see [observations](observations.md). 10 000 objects with 8000 links took 18 seconds on a development machine, with the search for duplicates running at the same time.

## Runs

A delivery that consists of several requests can be grouped:

1. `POST /api/v1/connectors/{id}/runs` starts a run. Pass its id as `run` in every request.
2. `POST /api/v1/connectors/{id}/runs/{runId}/finish` ends it. With `{"complete": true}`, objects that the source had
   earlier but not in this run are deleted, unless that would be more than half of them. With `{"error": "…"}` the run
   counts as failed, and the people who manage connectors are informed.
