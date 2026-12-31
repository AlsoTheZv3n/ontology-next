# Functions and computed properties

Both use the language of [workflow formulas](workflows.md#formulas): `+ - * / %`, comparisons, `&& || !`, `? :` and a fixed list of functions. [ADR 0008](adr/0008-functions.md) says why it is not JavaScript.

## Functions

A formula under a name, for everybody in the workspace:

```
PUT /api/v1/functions/bodyMassIndex            permission schema:write
{"description": "Weight in kg, height in m", "parameters": ["weight", "height"], "expression": "round(weight / (height * height), 1)"}
```

It reads its parameters and nothing else, and calls built-in functions only. `POST /api/v1/functions/evaluate {"expression": "…", "input": {…}}` tries out a formula without saving it.
A function that is in use cannot be deleted, and a change that would break a computed property is refused.

## Computed properties

```
PUT /api/v1/ontology/object-types/{type}/properties/{property}/formula
{"formula": "bodyMassIndex(weight, height)"}
```

The formula reads the other properties of the same object by their names. The value is calculated whenever the object is written, whoever does it, and stored: it can be searched, sorted, grouped,
exported and used in workflows like any other. Its history and lineage name `formula` as the source. Objects that exist are calculated in the background after a change of the formula or of a function.
`{"formula": null}` makes it an ordinary property again; the values stay.

- Nobody can write the property. Sending back the value that was read is no error. Data sources and imports that deliver it are ignored in this point.
- If a formula fails for an object, for example because of a division by zero, the property has no value. The object is written all the same.
- The property cannot be required, identify the object or hold its state. The formula cannot read another computed property or the current day.
- A formula that reads clinical values needs a clinical property, and the same for values that name people. Both together are refused.

`GET /api/v1/computed-properties` lists them. Exports and templates contain functions and formulas (`functions`, `formulas` in `schema.json`).

## In workflows

```json
{"type": "FUNCTION", "name": "index", "function": "bodyMassIndex", "input": {"weight": "${trigger.object.properties.weight}", "height": "${trigger.object.properties.height}"}}
```

The result is `steps.index`. If the function fails, the step fails.

## What was executed

`GET /api/v1/functions/executions?formula=Person.bmi` (permission `schema:read`) shows every execution: where it was used, the duration, the outcome and the reason of a failure with one of the objects.
Executions of one computed property with the same outcome in one transaction, such as those of a batch, are one entry with their number, the total and the longest duration. If the formula reads protected
values, the reason is left out, because it could repeat them. Entries are kept for 30 days (`FUNCTION_LOG_RETENTION`).
