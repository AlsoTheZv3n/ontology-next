# Duplicates

Several sources describe the same company or person. The platform looks for such objects after every change and
either merges them or proposes them for review (`GET /api/v1/resolution/pending`, page *Duplicates*).

## Rules of a type

`PUT /api/v1/ontology/object-types/{id}/match-rules` (permission `schema:write`). A template can bring them along.

```json
{
  "keys": [
    {"properties": ["cik"], "merge": true},
    {"properties": ["ticker", "exchange"], "merge": true}
  ],
  "similarity": {"property": "name", "normalization": "LEGAL_NAME", "review": 0.93},
  "priority": {"sector": ["finnhub", "edgar"]}
}
```

**Keys** come first, the most reliable at the top. If two objects have an equal key, they are the same; with `merge`
they are merged without a question. If a more reliable key differs, as with a ticker that another company took over,
the pair goes to the review instead. If keys differ and none is equal, the objects are different, whatever their names.

**Similarity** counts only for objects that have no key in common. It compares names without case, accents and
punctuation, `LEGAL_NAME` also without the legal form, `PERSON_NAME` also without titles, initials and order. From
`review` on a pair is proposed, from `merge` on it is merged. With `within`, only objects that lead to the same object
over this link type are compared: two people with the same name are one only at the same company. When two companies are
merged, their people are compared too. A text of more than 200 characters is no name: it is only similar if it is equal.

A **primary key** of the type needs no rule: a record of another source with the same key describes the same object from the
start, and no second one is created.

Without rules, objects with an equal e-mail address, phone or tax number and objects with similar names are proposed.
Nothing is merged without a person.

A change of the rules is applied to the existing objects in the background. At most 1000 pairs per type wait for review.

## Which value wins

1. What a person entered stays.
2. Otherwise `priority` names the sources for a property in the order in which they are believed.
3. Other sources follow by their own `priority`, the lowest number first (100 by default).

If the best source no longer has a value, the next one steps in. What every source said stays visible in the lineage of the
object (`GET /api/v1/lineage/{id}`).

## Undoing

`POST /api/v1/resolution/{id}/undo` separates a merged pair, with its links, source records and observations. The pair
counts as different from then on. Properties that were changed after the merge keep their value.
