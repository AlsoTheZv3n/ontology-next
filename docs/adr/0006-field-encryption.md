# ADR 0006: Encryption of identifying values

Status: accepted, December 2026

## Context

Values that name a person are marked `IDENTIFYING` in the schema. They used to be stored in clear: in the objects, and again in
their history, in lineage, in what sources delivered, in actions, in conversations with the agent and in files. Whoever got hold
of a copy of the database could read them. Encryption of the disk does not help against that.

## Decision

The application encrypts these values before they reach the database (`core/vault`).

**Keys.** Every workspace has a key of its own, encrypted with the master key of the installation (`NEXO_ENCRYPTION_KEY`). Two keys
are derived from it, one for encryption (AES-256-GCM) and one for keyed hashes (HMAC-SHA-256). A new master key only means
encrypting the keys of the workspaces again; that happens at the next start.

**Values.** In `properties`, an identifying value becomes `{"$sealed": "<key version>:<ciphertext>", "$index": "<hash>"}`. The
workspace and the name of the property are authenticated with it, so a value cannot be moved to another place.

**Finding.** The hash is a blind index: `EQUALS`, `NOT_EQUALS`, `IN` and `IS_NULL` work, use the index on `properties`, and distinguish
upper and lower case. Searching for parts, comparing by size, sorting and grouping do not work and are refused with a reason. Primary
keys, ids at a source and the keys for finding duplicates are hashed the same way.

**Everything else:**

| Data | What is stored |
|---|---|
| History, records of sources, actions, data for undoing a merge | the same form as in the object |
| Lineage | a hash: it shows that a value changed, and whether two are equal |
| Conversations with the agent, rejected records, failed change events, uploads and exports | encrypted as a whole, because they can name people anywhere |
| Embeddings | computed without identifying values |
| Workflows, webhooks, n8n | do not receive identifying values |

**Rotation.** `POST /api/v1/privacy/keys` (permission `privacy:manage`) creates a new key. New values use it at once, and a job encrypts
the stored ones again in small steps. Meanwhile, values are read with the key they name and looked up under both hashes. Used keys are kept:
a row that was missed stays readable, and `GET /api/v1/privacy/keys` shows whether everything has been moved (`sweptAt`). The same job encrypts
existing values when a property becomes identifying, and after an update from a version without encryption.

## Consequences

- Equal values of one property have equal hashes. A copy of the database shows how often a value occurs, not which one it is. For a property with
  few possible values this can be enough to guess; such a property should not be `IDENTIFYING` alone, but also be hidden by a
  data profile ([#55](https://github.com/AlsoTheZv3n/ontology-next/issues/55)).
- Lineage from before a rotation cannot be compared with lineage from after it.
- Free text that people type into comments or into properties of another class is not recognised.
- Whoever controls the running application, or has both the database and the master key, can read everything. The master key therefore
  does not belong into the same backup.
- Properties of links and values over time cannot be identifying.
- Without the master key the values are lost.

## Costs

Measured over HTTP with objects that have seven properties, six of them identifying (`ObjectBenchmark`, developer machine, December 2026):

| | in clear | encrypted |
|---|---|---|
| Load in batches of 500 | 2650 objects/s | 1830 objects/s |
| Create one (p50 / p95) | 10.9 / 13.3 ms | 11.2 / 16.8 ms |
| Change one | 11.0 / 15.0 ms | 9.2 / 15.2 ms |
| Read one | 3.5 / 4.6 ms | 2.4 / 4.6 ms |
| Find one by its number | 11.8 / 14.2 ms | 8.3 / 10.3 ms |
| Page of 100 | 12.0 / 13.8 ms | 13.7 / 17.7 ms |

The last but one row was measured again for encrypted values after the lookup by hash had been changed; the access log came later and is not included. For single objects, the difference is smaller than the noise. Loading becomes about 30 % slower, and an encrypted value needs about 100 bytes more.

## Alternatives

- **Deterministic encryption** instead of a hash next to a random ciphertext: half the size, but every copy of a value, also in history and
  conversations, would show that it is the same.
- **pgcrypto**: the database would receive the key with every query, and it would appear in its logs.
- **A key service** (Vault, KMS): the right place for the master key. The interface is one class (`CryptoService`), so it can be added without
  touching stored data.
