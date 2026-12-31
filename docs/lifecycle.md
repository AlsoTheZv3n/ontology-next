# States of objects

An invoice is a draft, then submitted, then paid. With a lifecycle, the platform sees to it that nobody takes another way.

`PUT /api/v1/ontology/object-types/{id}/lifecycle` (permission `schema:write`; `GET` shows it, `DELETE` removes it). A template can
bring it along, as the one for the help desk does.

```json
{
  "property": "status",
  "initial": "draft",
  "transitions": [
    {"from": "draft", "to": "submitted"},
    {"from": "submitted", "to": "draft"},
    {"from": "submitted", "to": "paid", "action": "payInvoice"}
  ]
}
```

- `property` is a property of type `ENUM`; the states are its values. While there is a lifecycle, it cannot be removed.
- A new object is in the state `initial`, whether it is given or not.
- With `action`, only this action can make the transition, with its rules, its approval by a second person and what follows from
  it. Without, everyone who may change objects can.

`GET /api/v1/objects/{id}/transitions` names the state of an object and where it can go. `POST` with `{"to": "submitted"}` goes there;
changing the property has the same effect. If there is no such way, the answer is 409 with the code `INVALID_TRANSITION` and the
possible ones in `errors`. Of two people who do it at the same time, one succeeds. Each transition is in the audit trail
(`STATE_CHANGED`).

An object without a state, from the time before there was a lifecycle, can only go to `initial`. Data sources are not held to a
lifecycle: they report what has happened elsewhere.
