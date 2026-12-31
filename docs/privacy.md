# Privacy

## Erasing a person

`POST /api/v1/privacy/erasure` (permission `privacy:manage`, owners only) removes a person from the
workspace. The person is given by identifiers such as e-mail address, phone or customer number.
`POST /api/v1/privacy/erasure/preview` shows the affected objects and properties first. Users erase
themselves, including their account, with `POST /api/v1/me/erase`.

`EXACT` (default) matches values that equal an identifier, as written or in lower case. `PARTIAL`
matches values that contain one; it can hit other people (`ann@x.ch` is part of `joann@x.ch`), so
look at the preview first.

| Data | What happens |
|---|---|
| Objects | The matching values are removed, and with them the personal fields next to them (name, phone, address, date of birth …). Required texts become `[erased]`. The object, its links and its other properties stay. |
| Earlier states, lineage, action log, source records | The same values are erased. |
| Embeddings | Deleted and computed anew from what remains. |
| Data sources | What a source delivers for an affected object is ignored from then on. |
| Conversations with the agent, comments, workflow data | Texts that mention an identifier become `[erased]`. |
| Workflows | An identifier in a definition, for example a recipient, is replaced by a pseudonym. The data of runs that mention it is deleted. |
| Notifications, saved searches, rejected records, failed CDC events | Deleted if they mention an identifier. |
| Stored export files | Deleted, because they show the state before. |
| Author of changes (audit trail, history, comments, approvals) | Replaced by a pseudonym. The same person keeps the same one, so the trail stays consistent. |

The erasure itself is logged with a keyed hash of the identifiers, the time, the person who ran it and
the number of affected records, but without any of the erased data.

The [access log](access-log.md) stays as it is. It holds ids of objects and who read them, but no values.

**Not covered**, because the application cannot reach it:

- backups of the database, until they expire
- the source systems behind the connectors
- what was sent to webhooks, n8n, notification channels or a language model provider
- files that users exported and downloaded
- uploaded files that a CSV source reads; replace the file and delete the old one
- log files of the server (they contain ids and counts, no property values)

## Encryption

Values of properties with the sensitivity `IDENTIFYING` are encrypted before they reach the database, together with everything that repeats
them. They can be looked up as a whole, but not searched for parts, sorted or grouped. [ADR 0006](adr/0006-field-encryption.md) describes what
is stored where.

- `PUT /api/v1/ontology/object-types/{type}/properties/{property}/sensitivity` changes how a property is treated. Values that exist follow in the background.
- `GET /api/v1/privacy/keys` shows the keys of the workspace, `POST` creates a new one (permission `privacy:manage`).
- The keys are encrypted with `NEXO_ENCRYPTION_KEY`. Keep it apart from backups of the database. Without it, the values are lost.

## Where data goes

Embeddings are computed inside the application. [Language models](language-models.md) describes what a language model receives, and how to keep data
away from external ones. Nothing leaves the server unless a language model
provider, a connector, a webhook or a notification channel is configured.
