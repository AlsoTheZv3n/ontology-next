# Permissions

Every REST and GraphQL handler names the permission it needs with `@PreAuthorize`. A user gets the
permissions of the role; an API key gets exactly the scopes it was created with, which use the same
names and cannot exceed those of its creator. Which data these functions show can be restricted further with [data profiles](adr/0007-data-profiles.md). `PermissionMatrixTest` keeps this table and the rule
"every handler names a permission" in step with the code.

| Permission | VIEWER | MEMBER | ADMIN | OWNER | Allows to |
|---|---|---|---|---|---|
| `schema:read` | ✓ | ✓ | ✓ | ✓ | read object types, link types, templates, versions |
| `schema:write` | | | ✓ | ✓ | change object types, link types, import templates |
| `objects:read` | ✓ | ✓ | ✓ | ✓ | read, search and traverse objects, their history, lineage and comments |
| `objects:write` | | ✓ | ✓ | ✓ | create and change objects |
| `objects:delete` | | | ✓ | ✓ | delete objects |
| `actions:read` | ✓ | ✓ | ✓ | ✓ | list action types and the action log |
| `actions:execute` | | ✓ | ✓ | ✓ | run actions |
| `actions:approve` | | | ✓ | ✓ | approve actions that wait for confirmation |
| `actions:manage` | | | ✓ | ✓ | define action types |
| `agent:use` | | ✓ | ✓ | ✓ | chat with the agent, extract values from texts |
| `comments:write` | | ✓ | ✓ | ✓ | comment on objects |
| `reports:read` | ✓ | ✓ | ✓ | ✓ | read dashboards, reports and usage |
| `reports:write` | | ✓ | ✓ | ✓ | create dashboards |
| `workflows:read` | ✓ | ✓ | ✓ | ✓ | list workflows and runs |
| `workflows:manage` | | | ✓ | ✓ | define and start workflows |
| `connectors:read` | ✓ | ✓ | ✓ | ✓ | list data sources and sync runs |
| `connectors:manage` | | | ✓ | ✓ | create, test, sync and delete data sources, replay CDC errors |
| `quality:read` | ✓ | ✓ | ✓ | ✓ | read quality reports, rules and duplicate candidates |
| `quality:manage` | | | ✓ | ✓ | define rules, scan, decide on duplicates |
| `audit:read` | | | ✓ | ✓ | read and export the audit trail |
| `cohorts:run` | | ✓ | ✓ | ✓ | define [cohorts](cohorts.md) and count their patients |
| `cohorts:members` | | | ✓ | ✓ | see the patients of a cohort, and counts below the minimum |
| `export:run` | | | ✓ | ✓ | export data |
| `api-keys:manage` | | | ✓ | ✓ | create and revoke API keys |
| `users:manage` | | | ✓ | ✓ | invite, change and deactivate users |
| `privacy:manage` | | | | ✓ | erase personal data of a data subject, manage encryption keys and [data profiles](adr/0007-data-profiles.md) |
| `access-log:read` | | | | ✓ | see who read data about people |
| `tenant:manage` | | | | ✓ | manage owners and the workspace |

Only owners can invite, change, reset or deactivate owners, and the last active owner cannot be
removed.

## Outside the workspace roles

| Authority | Held by | Allows to |
|---|---|---|
| `platform:admin` | accounts in `platform_users`, via `/api/platform/auth/login` | `/api/admin/**`: create and suspend workspaces, set plans, configure OAuth clients; `/actuator/**` |
| `metrics:read` | the holder of `METRICS_TOKEN` | scrape `/actuator/prometheus` |

Platform accounts belong to no workspace and cannot read tenant data. No role, invitation or
registration leads to them: the first one comes from `PLATFORM_ADMIN_EMAIL` and
`PLATFORM_ADMIN_PASSWORD` at the first start.
