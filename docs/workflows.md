# Workflows

A workflow does something when an object changes, at a certain time or on request. Creating and changing one needs
the permission `workflows:manage`.

```json
{
  "name": "Large order",
  "trigger": {
    "type": "OBJECT_CREATED", "objectType": "Order",
    "condition": "object.properties.amount > 10000"
  },
  "steps": [
    {"name": "credit", "type": "WEBHOOK", "url": "https://credit.example.com/check",
     "headers": {"Authorization": "Bearer …"},
     "body": {"customer": "${trigger.object.properties.customerNo}"},
     "retry": {"attempts": 5, "backoffSeconds": 30}},
    {"type": "CONDITION", "expression": "steps.credit.body.score < 50",
     "then": [{"type": "NOTIFY", "recipients": ["sales@example.com"],
               "title": "Check order ${trigger.object.properties.no}"}],
     "else": [{"type": "EXECUTE_ACTION", "actionType": "approveOrder", "params": {"status": "approved"}}]}
  ]
}
```

## Triggers

| `type` | Further fields | `trigger` contains |
|---|---|---|
| `MANUAL` (default) | | the body of the request |
| `OBJECT_CREATED`, `OBJECT_DELETED` | `objectType` | `event`, `id`, `object` (`id`, `type`, `version`, `properties`) |
| `OBJECT_UPDATED` | `objectType`, `properties` (start only if one of these changed) | the same, and `before` and `changed` |
| `LINK_CREATED`, `LINK_DELETED` | `linkType` | `event`, `id` of the source, `link` (`id`, `type`, `sourceId`, `targetId`) |
| `SCHEDULE` | `cron` with six fields, in UTC, at most once a minute | `event`, `time` |

`condition` is a formula that has to be true. A change by a data source, an action or another workflow starts
workflows too. If workflows start each other more than five times in a row, the chain is stopped with an error.

Every workflow can also be started with `POST /api/v1/workflows/{id}/trigger`. The answer (202) contains the run.

## Steps

| `type` | Fields | Output |
|---|---|---|
| `CONDITION` | `expression`, `then`, `else` | `matched` |
| `COMPUTE` | `expression` | the value |
| `FUNCTION` | `function`, `input` | the value of a [function of the workspace](functions.md) |
| `WEBHOOK` | `url`, `method`, `headers`, `body` | `status`, `body` |
| `EXECUTE_ACTION` | `actionType`, `objectId`, `params` | the result of the action |
| `NOTIFY` | `title`, `body`, and `recipients` or `channel` (`SLACK`, `TEAMS`) with `webhookUrl` | |
| `WAIT` | `seconds`, up to 30 days | |
| `LOG` | `message` | `message` |

Without `then` and `else`, a false condition ends the run. `EXECUTE_ACTION` uses the object of the trigger unless
`objectId` names another. A webhook sends the trigger if it has no `body`, and an `Idempotency-Key` that is the same
for every attempt.

Every step can have a `name`, by which others refer to it, and:

- `retry`: `attempts` (up to 10) and `backoffSeconds`; the pause doubles after each attempt
- `timeoutSeconds`: 30 by default
- `continueOnError`: a failure does not end the run

## Formulas

Texts can contain formulas in `${…}`; the fields `expression` and `condition` are formulas as a whole. They see
`trigger`, `steps.<name>` and `last`, the output of the step before.

```
trigger.object.properties.amount * 1.081
round(steps.total / 12, 2)
trigger.object.properties.country in ["CH", "LI"] ? "domestic" : "foreign"
coalesce(trigger.object.properties.nickname, trigger.object.properties.name)
```

| | |
|---|---|
| Numbers | `abs` `round` `floor` `ceil` `number` |
| Lists | `count` `sum` `avg` `min` `max` `first` `join` `length` `contains` |
| Texts | `text` `lower` `upper` `trim` `concat` `contains` `startsWith` `endsWith` `replace` `substring` `length` |
| Dates | `now` `today` `year` `month` `daysBetween` `addDays` |
| Missing values | `coalesce` `isNull` |

[ADR 0003](adr/0003-expressions.md) describes the rules.

## Runs

A run starts after the change is committed, on any instance, and continues where it stopped after a restart. A step
that was interrupted by a crash is executed again. A run keeps the steps it started with, even if the workflow is
changed meanwhile.

`GET /api/v1/workflows/{id}/runs` lists runs, `GET /api/v1/workflows/runs/{id}` shows one with the output of every step,
`POST /api/v1/workflows/runs/{id}/cancel` stops one before its next step. When a run fails, the people who manage
workflows are notified once until they have read it.

Header values and webhook addresses of Slack and Teams are stored encrypted and never returned.
Send `********` to keep a stored value. When the address of a step changes, its headers have to be entered again.
