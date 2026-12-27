# ADR 0001: Tenant isolation in the database

Status: accepted, December 2026

## Context

All tenants share one schema. Early versions relied on application code to filter by tenant. The core
tables never received a tenant, and the row-level security policies had no effect because the
application connected as a PostgreSQL superuser.

## Decision

1. **Every tenant table has `tenant_id NOT NULL`**, a foreign key to `tenants`, and the default
   `current_tenant_id()`. A write without a tenant fails.
2. **Row-level security is the enforcing layer.** Each tenant table has one policy with `USING` and
   `WITH CHECK`. New tables get it with `CALL enable_tenant_rls('table_name')` in their migration. A
   test reads the catalog and fails for any table that lacks it.
3. **Two database roles.** The owner role runs the migrations. The application connects as `nexo_app`,
   which is neither superuser nor `BYPASSRLS`. The application checks this at startup and refuses to
   run otherwise.
4. **Hibernate filters as well.** Entities carry `@TenantId`, so entity queries are limited to the
   tenant before the database applies the policy.
5. **No default tenant.** `TenantContext.getTenantId()` fails when there is none. Requests get the
   tenant from their credential, `@Async` tasks inherit it, scheduled jobs enter it per row.
6. **Credentials name their tenant.** Login takes the workspace name, API keys and refresh tokens
   contain the tenant id. Each lookup therefore runs inside the tenant, under the same policies.
7. **Background jobs use narrow functions.** To find due work across tenants they call
   `SECURITY DEFINER` functions (`system_*`), which return identifiers only. `SystemWork` is the only
   class that calls them.

## Consequences

- The migration role must be a superuser or have `BYPASSRLS`, because the `system_*` functions run with
  its rights and backfills have to see all rows.
- The tenant is bound when a connection leaves the pool. Code that switches the tenant has to do so
  outside a running transaction.
- `tenants` itself has no policy. It holds names, plans and limits, and only platform endpoints list it.
- An existing database needs `ALTER ROLE nexo_app LOGIN PASSWORD '…'` once after the upgrade.

## Alternatives

- *A schema or database per tenant*: stronger separation, but migrations and connection pools grow with
  the number of tenants.
- *Filtering in application code only*: one forgotten condition is a leak. That was the previous state.
