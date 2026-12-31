# ADR 0007: Who may see which data

Status: accepted, December 2026

## Context

Roles say what a person can do in the application, for all objects alike. Data about people needs finer rules: the reception sees names
but no diagnoses, a researcher sees diagnoses but no names, a ward sees its own patients. The rules have to hold on every way on which data leaves
the application, and there has to be a way through in an emergency.

## Decision

**Data profiles**, next to the roles. A role still decides which functions somebody can use; a profile decides which data these functions show. Nobody
gets more by a profile than the role allows.

A profile is a document that owners edit (`privacy:manage`):

| Part | Values | Effect |
|---|---|---|
| `identifying` | `VISIBLE`, `PSEUDONYM`, `HIDDEN` | properties of the class `IDENTIFYING`; a pseudonym is the same for the same value within a profile |
| `clinical` | `VISIBLE`, `HIDDEN` | properties and metrics of the class `CLINICAL` |
| `otherTypes`, `types.<name>.level` | `NONE`, `READ`, `WRITE` | object types that can be seen or changed |
| `types.<name>.identifying`, `.clinical` | as above | exceptions for one type |
| `types.<name>.rows` | a path of link types and the objects it has to lead to, or a property and its values | which objects of the type exist for this person |
| `purpose` | text | is in every entry of the access log |
| `export` | yes, no | exports contain what the profile shows; without it, there are none |
| `emergency` | yes, no | see below |

It is assigned to users and API keys. Who has none gets the default profile of the workspace, and without one everything the role permits. A
workspace can hold real medical data only if it has a default profile.

**One place.** `ObjectReader` applies the profile to everything that REST, GraphQL and the agent return, and writes the access log. Exports and
the live updates use the same class (`Access`). Rows are selected in SQL, so counts and pages are right.

**Hidden means hidden.** A hidden property is missing in the answer, and its name is listed in `masked`. It cannot be searched, sorted, grouped or
added up either, because that would give it away, and it cannot be changed. Objects that a person may not see do not exist for them: the answer is 404.
Similarity search is refused on types with clinical properties if those are hidden. Texts that can say anything, such as comments, rejected records and conversations
of others with the agent, are shown only to those who may see everything they could contain.

**Emergency access.** If the profile permits it, a person can lift the restrictions for up to four hours by stating a reason. It is entered in the access
log, owners are notified at once, and every later access names the reason.

## Consequences

- One additional query per request, and for restricted people the condition on rows.
- Whether somebody sees an object can depend on links. Whoever can change these links can change visibility; restrict `level` of those types.
- Workflows, webhooks and actions run with the rights of the application. They never receive identifying values ([ADR 0006](0006-field-encryption.md)), and results
  are masked when a person looks at them.
- A person can learn something from what is missing, for example that a hidden diagnosis exists. Hide the type if that is a problem.
- A pseudonym protects against a look, not against somebody who knows other facts about the patients.

## Alternatives

- **Policy engine** (OPA, Cedar): flexible rules in a language of their own. The decision about rows has to become an SQL condition anyway, since asking the engine for each of
  a million objects is too slow; translating policies into SQL would be more code than the profiles. It would also be another service to run. The rules above are data
  and could later be exported to one.
- **More roles**: every combination of function and data would be a role of its own.
- **Row level security in PostgreSQL** for this as well: it knows neither classes of properties nor encrypted values, and it would have to learn who is asking.
