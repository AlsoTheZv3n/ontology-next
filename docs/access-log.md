# Access log

Records who read data about people. It answers two questions: who saw this patient, and what did this person look at?

## What is recorded

Every access to objects of a type that has properties of the class `IDENTIFYING` or `CLINICAL`, and to values of clinical metrics. Types
without such properties, for example companies, leave no entry. Changes are in the [audit trail](permissions.md) (`audit:read`).

| Field | Meaning |
|---|---|
| `at`, `actor` | when, and who: an e-mail address or `apikey:<name>` |
| `channel` | `UI` (a person's login), `API_KEY`, `AGENT` (on behalf of the actor, with `sessionId`), `EXPORT`, `SYSTEM` |
| `operation` | such as `object`, `search`, `links`, `history`, `values`, `aggregate`, `export` |
| `objectTypes`, `objectIds` | what was seen. `objectIds` is null if the access was not about single objects but about all of these types, as in a sum or an export |
| `classes` | the classes of properties that could be seen |
| `resultCount` | number of results; a search without a result is an entry too |
| `detail` | names of the properties and metrics that were searched with. Values are left out, because they can name people |
| `purpose` | what the [data profile](adr/0007-data-profiles.md) of the person names, or the reason of an emergency access |
| `ipAddress`, `requestId` | where the request came from, and its id in the logs of the application |

An entry is written before the data is handed over. If it cannot be written, the request fails.

`ObjectReader` is the only way on which data of objects reaches REST, GraphQL and the agent. A test goes through everything the API offers and
fails if something returns objects without an entry.

Not recorded: what recipients do with a file after the download, and reading directly in the database.

## Reading it

`GET /api/v1/access-log` needs the permission `access-log:read`, which only owners have. It is separate from `audit:read`, because the log is also
about administrators.

| Parameter | |
|---|---|
| `objectId` | who saw this object, including accesses to everything of its type |
| `related=true` | also what is linked to it directly, such as the diagnoses of a patient |
| `actor`, `channel`, `objectType`, `from`, `to` | |
| `limit`, `before` | at most 500 entries, newest first; `before` is the `seq` of the last entry of the previous page |

Reading the log is recorded in the audit trail. With a million entries, the question for one patient takes a few milliseconds.

## Protection against changes

- The database role of the application may add entries, but neither change nor delete them.
- Entries are numbered without gaps, and each one contains a keyed hash over itself and the hash of the one before it. The key is not in the database.
- `GET /api/v1/access-log/verification` recalculates the chain and names the first entry that is wrong.
- The same for all workspaces, for example from a scheduled job; the exit code is 1 if a chain is broken:

  ```
  docker compose run --rm backend --nexo.command=verify-access-log
  ```

- Every night, the application writes the last number and hash of each chain to its own log. Keep that log somewhere else: it shows if
  somebody cut off the end of a chain, which the chain alone cannot.

## Retention

`ACCESS_LOG_RETENTION_DAYS`, 1095 (three years) by default and 30 at least. Older entries are removed every night, and the chain continues from a noted
starting point. The erasure of a person (see [privacy](privacy.md)) does not touch the log: it holds ids of objects, not values, and the names of those who
read, which have to stay known.
