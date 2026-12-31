import { vi } from 'vitest'

export interface Call { method: string; path: string; query: URLSearchParams; body: unknown; token: string | null }
type Answer = { status?: number; body?: unknown } | undefined
const ALL = ['schema:read', 'schema:write', 'objects:read', 'objects:write', 'objects:delete', 'actions:read', 'actions:approve', 'agent:use', 'comments:write', 'workflows:read', 'workflows:manage',
  'connectors:read', 'connectors:manage', 'quality:read', 'quality:manage', 'audit:read', 'export:run', 'api-keys:manage', 'users:manage', 'tenant:manage', 'privacy:manage', 'reports:read', 'access-log:read', 'cohorts:run', 'cohorts:members']

export const session = (permissions = ALL, token = 'first') => ({
  accessToken: token, tokenType: 'Bearer', expiresIn: 900, user: { id: 'u1', email: 'anna@example.com', role: 'ADMIN', permissions }, tenant: { id: 't1', slug: 'acme', name: 'Acme', plan: 'PRO' },
})
export const COMPANY = {
  id: 'type-1', apiName: 'Company', displayName: 'Company', description: 'A legal entity',
  properties: [['name', 'Name', 'STRING'], ['employees', 'Employees', 'INTEGER'], ['website', 'Website', 'STRING']].map(([apiName, displayName, dataType], i) =>
    ({ id: `p${i}`, apiName, displayName, dataType, isPrimaryKey: false, isRequired: i === 0, description: null, enumValues: null, unit: null, sensitivity: 'NONE' })),
}
export const object = (id: string, properties: object) => ({ id, objectType: 'Company', properties, version: 3, createdAt: '2026-01-02T08:00:00Z', updatedAt: null })

/** Stands in for the platform: answers what a test names, and nothing to the rest that every page asks. */
export function platform(answer: (call: Call) => Answer, permissions?: string[]) {
  const calls: Call[] = []
  vi.stubGlobal('fetch', async (address: string, init: RequestInit = {}) => {
    const url = new URL(address, 'http://localhost'), headers = new Headers(init.headers)
    const call = { method: init.method ?? 'GET', path: url.pathname, query: url.searchParams, body: init.body ? JSON.parse(init.body as string) : undefined, token: headers.get('Authorization') }
    calls.push(call)
    let found = answer(call)
    if (!found && call.path === '/api/auth/refresh') found = { body: session(permissions) }
    if (!found && call.path === '/api/v1/ontology/object-types') found = { body: [COMPANY] }
    if (!found && call.path === '/graphql') throw new Error(`No answer for ${JSON.stringify(call.body)}`)
    const { status = 200, body = [] } = found ?? {}
    return new Response(status === 204 ? null : JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } })
  })
  return calls
}
