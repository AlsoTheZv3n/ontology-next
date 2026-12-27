# Data sources

A data source delivers records that become objects of one type. `POST /api/v1/connectors` creates one; the
examples show the fields of its body. All endpoints need the permission `connectors:manage`, reading needs
`connectors:read`.

| Type | Records come from | Loaded |
|---|---|---|
| `JDBC` | a table or query of a PostgreSQL database | on schedule or request |
| `REST_API` | JSON of an HTTP API | on schedule or request |
| `CSV` | an uploaded file (`POST /api/v1/files`) | on schedule or request |
| `CDC` | changes of a database table, through Debezium | as they happen |
| `PUSH` | another system that calls the API | when it sends them |

## Example

```json
{
  "apiName": "shop-customers",
  "connectorType": "JDBC",
  "targetObjectType": "Customer",
  "config": {
    "url": "jdbc:postgresql://db.example.com:5432/shop?sslmode=verify-full",
    "username": "reader", "password": "…",
    "table": "public.customers", "idColumn": "id", "cursorColumn": "updated_at"
  },
  "columnMapping": {
    "company": "name",
    "born": {"property": "birthday", "type": "DATE", "format": "dd.MM.yyyy"}
  },
  "linkMappings": [{"field": "account_manager_id", "linkType": "manages", "dataSource": "hr-employees"}],
  "syncIntervalCron": "0 0 * * * *"
}
```

`POST /api/v1/connectors/inspect` shows the columns before the source is saved. `GET /{id}/schema` also
proposes link mappings from foreign keys.

## Identity

Every source needs a stable id (`idColumn`, or `idField` for `REST_API`; several names form one id). A
record with a known id updates its object, a new one creates an object. Sources without such an id are
refused, because every load would create all objects again.

## Mapping

A mapped column fills its property. A column without mapping fills the property of the same name. Other
columns are ignored; each run lists them. Nested JSON fields are written with dots: `address.city`.

`type` converts the value: `TEXT`, `NUMBER`, `BOOLEAN`, `DATE`, `DATETIME`, `JSON`. `format` is a date
pattern, or the decimal separator of a number (`.` or `,`). Numbers keep all digits. Times without an offset
are read as UTC.

A record that does not fit is left out with the reason (`GET /{id}/rejected-records`); the others are written.

## Links

A link mapping reads the id of another object from a field. `dataSource` names the source that delivers the
other object under this id, by default the same source. The field can hold a list, or text with a `separator`.
If the other object does not exist yet, the link waits for it. If the reference disappears, the link goes; links
that people created stay. For a link type between objects of the same type, `incoming: true` says that the
other object is the source of the link.

## Loads

`syncIntervalCron` has six fields, seconds first, and is evaluated in UTC. Without it a source is loaded only
by `POST /{id}/sync`. A source is loaded once at a time across all instances. After failures the pause grows up
to six hours. `GET /{id}/runs` shows state, counts and errors.

**Full and incremental.** With `cursorColumn` (JDBC) or `incremental` (REST) later loads read only what changed.
They cannot notice deletions; `{"full": true}` in the body of `/sync` loads everything.

**Deletions.** After a full load, objects that the source no longer has are deleted (`deleteMissing: false`
switches this off). If more than half would go, nothing is deleted and the run says so; confirm with
`{"allowMassDelete": true}`.

**Several sources.** If two sources describe the same object, the one with the lower `priority` wins where both
have a value. An edit by a person stays until the source changes the same property.

## Fields of `config`

**JDBC** — `url`, `username`, `password`, `table` or `query` (one SELECT), `idColumn`, `cursorColumn`,
`timeoutSeconds` (300). Allowed url parameters: `sslmode`, `currentSchema`, `ApplicationName`. The
connection is read-only.

**REST_API** — `url`, `idField`, `dataPath` (`$.data.items`), `authToken` or `username` and `password` or
`headers`, `timeoutSeconds` (30), `incremental` (`param`, `field`) and `pagination`:

| `type` | Fields |
|---|---|
| `PAGE` | `param`, `start` (1), `sizeParam`, `size` (100) |
| `OFFSET` | `param`, `sizeParam`, `size` |
| `CURSOR` | `cursorPath`, `param`; without `param` the path leads to the next address |
| `LINK_HEADER` | – |

**CSV** — `fileId`, `idColumn`, `delimiter` (`,`), `encoding` (`UTF-8`, `ISO-8859-1`, `WINDOWS-1252`, `UTF-16`).
The first line contains the names. Files that no source uses are deleted after a week.

**CDC** — `idColumn`; `sourceTable` (`public.customers`) next to `config`. See below.

## Secrets

Passwords, tokens and header values are encrypted (AES-256-GCM) and never returned: responses show
`********`. An update that sends this placeholder, or leaves the field out, keeps the secret; an empty value
removes it. When the address of the server changes, secrets have to be entered again.

After a rotation of `NEXO_ENCRYPTION_KEY`, start once with the old key in `NEXO_ENCRYPTION_KEY_LEGACY`; the start
encrypts all stored secrets with the new key.

## Network

Connectors, webhooks and notification channels reach public addresses only, checked at the moment of the
connection and after every redirect. The operator can release single internal hosts with
`OUTBOUND_ALLOWED_PRIVATE_HOSTS`. The platform's own database and cache are refused.

## Change data capture

[Debezium Server](https://debezium.io/documentation/reference/stable/operations/debezium-server.html) reads the
write-ahead log of the source database and puts each change into a Redis stream. `docker/cdc/debezium.properties`
holds its configuration, the compose profile `cdc` runs it.

1. The operator assigns the channel (`topic.prefix` of Debezium) to a tenant: `NEXO_CDC_CHANNELS_<CHANNEL>=<tenant>`.
   No tenant can subscribe to the events of another one.
2. The tenant creates a data source with `sourceTable`. A `JDBC` source can have one too; then the schedule
   fills gaps.
3. Tables with large text columns need `ALTER TABLE … REPLICA IDENTITY FULL`; otherwise PostgreSQL leaves
   unchanged large values out of the event.

Events are applied in their order by one instance at a time. What cannot be applied is kept
(`GET /api/v1/cdc/dlq`) and can be repeated or discarded. Events of an unassigned channel go to the stream
`ontology:cdc:unrouted`.

## Terms and expected interval

`terms` of a data source holds what has to be shown with its data and how often something new arrives, see
[terms, attribution and age of data](data-sources.md). If nothing arrives for longer than `expectedIntervalHours`, the people
who manage connectors are notified once.

`DELETE /api/v1/connectors/{id}/data` removes what a source delivered; it has to be switched off first. Deleting the
data source itself keeps the objects, and is refused while there are values over time from it.

## Connected accounts (OAuth 2)

Services such as HubSpot do not give out a fixed token. A person connects their account once, and the data
sources use the connection: `"oauthConnectionId": "…"` in the configuration of a `REST_API` source.

1. The operator registers the platform at the service, with the redirect address
   `<PUBLIC_URL>/api/v1/oauth/callback`, and enters the result once for all workspaces:

   ```
   PUT /api/admin/oauth-clients/hubspot   {"clientId": "…", "clientSecret": "…"}
   ```

   Other services also need `authUrl`, `tokenUrl`, `scopes` and `apiOrigins`, the servers that may receive a token.
2. `POST /api/v1/connections/authorize` with `{"service": "hubspot"}` returns the address of the consent page. After the
   consent the browser ends at `/connectors?connected=<id>`, or `?connectionError=denied|expired|failed`. It has to be the
   browser that started, within ten minutes.
3. `GET /api/v1/connector-catalog/hubspot` contains a `preset` for the configuration of the source.

Tokens are stored encrypted and renewed a minute before they expire, by one request at a time. If the service no longer
accepts the renewal, the connection gets the status `NEEDS_AUTHORIZATION`, loads fail with this reason, and the people who
manage connectors are notified. Calling `authorize` with the `connectionId` as well renews the consent; the data sources stay
as they are.

Deleting a connection deletes the tokens here. To withdraw the consent as well, remove the application in the settings of
the service.
