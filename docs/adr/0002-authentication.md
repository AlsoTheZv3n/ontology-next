# ADR 0002: Authentication and sessions

Status: accepted, December 2026

## Context

The same e-mail address can exist in several tenants, sessions could not be ended, role changes had no
effect for a day, and one role covered both workspace owners and operators of the installation.

## Decision

1. **Login names the workspace.** Credentials are workspace, e-mail address and password. E-mail
   addresses are unique per workspace, and the lookup runs under the row-level policies of that
   workspace. Every failure gives the same 401.
2. **Short access token, rotating refresh token.** The access token (15 minutes, at most one hour) is
   returned in the body, and clients keep it in memory. The refresh token (14 days) travels only in an
   `HttpOnly`, `Secure`, `SameSite=Strict` cookie limited to `/api/auth`. It works once; presenting a
   used one revokes the session it belongs to.
3. **CSRF.** The API accepts only the `Authorization` header. The two endpoints that read the cookie
   also require `X-Requested-With`, which a foreign site cannot send without a CORS preflight.
4. **Audiences.** API tokens, platform tokens and WebSocket tickets are signed with the same key but
   carry different audiences, and each entry point accepts one of them.
5. **Operators are not tenant users.** Platform administrators have their own table, login and token.
   They cannot read tenant data.
6. **Invitations instead of open registration.** Registration is off by default. Invitations and
   password resets are one-time tokens that the server returns to the administrator who created them,
   because the application has no mail channel yet (#66). Only the hash is stored.
7. **No secret has a working default.** `SecretsGuard` stops the start when a secret is missing, short
   or published. The `dev` profile brings its own values.
8. **Login attempts are limited** per account and per client address (5 and 50 in 15 minutes).

## Consequences

- A deactivated user or changed role takes effect within one access-token lifetime.
- Behind a reverse proxy, `server.forward-headers-strategy` has to be set, or all users share one address
  for the attempt limit.
- An account can be locked for up to 15 minutes by someone who keeps guessing its password.

## Alternatives

- *Server-side sessions*: simpler to revoke, but the SDKs and API keys need stateless requests anyway.
- *Tokens in `localStorage`*: readable by any script on the page.
- *External identity provider*: useful later for single sign-on; the role model stays the same.
