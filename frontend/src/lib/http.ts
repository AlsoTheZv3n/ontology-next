/** All requests to the platform. The access token lives in memory only; the browser keeps the session in an httpOnly cookie. */

export interface Session {
  accessToken: string
  user: { id: string; email: string; role: string; permissions: string[] }
  tenant: { id: string; slug: string; name: string; plan: string }
}

export interface Violation { field: string; message: string }

export class ApiError extends Error {
  readonly status: number
  readonly code?: string
  readonly details: Violation[]

  constructor(status: number, message: string, code?: string, details: Violation[] = []) {
    super(message)
    this.status = status
    this.code = code
    this.details = details
  }
}

type Query = Record<string, string | number | boolean | null | undefined | string[]>
interface Options { method?: string; body?: unknown; query?: Query; signal?: AbortSignal }

let session: Session | null = null
let renewing: Promise<Session | null> | null = null
const listeners = new Set<(s: Session | null) => void>()

export function onSession(listener: (s: Session | null) => void) {
  listeners.add(listener)
  return () => { listeners.delete(listener) }
}

function setSession(next: Session | null) {
  session = next
  listeners.forEach(l => l(next))
}

function address(path: string, query: Query = {}) {
  const parameters = new URLSearchParams()
  for (const [name, value] of Object.entries(query)) {
    if (Array.isArray(value)) value.forEach(v => parameters.append(name, v))
    else if (value !== undefined && value !== null && value !== '') parameters.set(name, String(value))
  }
  const text = parameters.toString()
  return path + (text ? `?${text}` : '')
}

async function problem(response: Response): Promise<ApiError> {
  try {
    const p = await response.json() as { detail?: string; title?: string; code?: string; errors?: Violation[] }
    return new ApiError(response.status, p.detail ?? p.title ?? `HTTP ${response.status}`, p.code, p.errors ?? [])
  } catch {
    return new ApiError(response.status, response.status >= 502 ? 'The platform cannot be reached right now' : `HTTP ${response.status}`)
  }
}

/** Without a token: for signing in. */
async function open<T>(path: string, body?: unknown, method = 'POST'): Promise<T> {
  const response = await fetch(path, {
    method, credentials: 'same-origin', headers: { 'Content-Type': 'application/json', 'X-Requested-With': 'XMLHttpRequest' },
    body: body === undefined ? undefined : JSON.stringify(body),
  }).catch(() => { throw new ApiError(0, 'The platform cannot be reached') })
  if (!response.ok) throw await problem(response)
  const text = await response.text()
  return (text ? JSON.parse(text) : undefined) as T
}

/** Asks for a new access token with the cookie. Several requests share one attempt, because the cookie is valid once. */
export function renew(): Promise<Session | null> {
  renewing ??= open<Session>('/api/auth/refresh').then(s => { setSession(s); return s }, e => {
    if (e instanceof ApiError && e.status === 401) { setSession(null); return null }
    throw e
  }).finally(() => { renewing = null })
  return renewing
}

export async function signIn(credentials: { tenant: string; email: string; password: string }) { setSession(await open<Session>('/api/auth/login', credentials)) }
export async function register(body: { tenant: string; tenantName: string; email: string; password: string }) { setSession(await open<Session>('/api/auth/register', body)) }
export async function acceptInvitation(token: string, password: string) { setSession(await open<Session>('/api/auth/accept-invitation', { token, password })) }
export const resetPassword = (token: string, password: string) => open<void>('/api/auth/reset-password', { token, password })
export const loginConfig = () => open<{ registrationEnabled: boolean }>('/api/auth/config', undefined, 'GET')
export async function signOut() {
  await open<void>('/api/auth/logout').catch(() => undefined)
  setSession(null)
}

async function send(path: string, o: Options, again = true): Promise<Response> {
  const upload = o.body instanceof FormData
  const response = await fetch(address(path, o.query), {
    method: o.method ?? (o.body === undefined ? 'GET' : 'POST'), signal: o.signal,
    headers: { ...(session ? { Authorization: `Bearer ${session.accessToken}` } : {}), ...(o.body === undefined || upload ? {} : { 'Content-Type': 'application/json' }) },
    body: o.body === undefined ? undefined : upload ? o.body as FormData : JSON.stringify(o.body),
  }).catch(e => {
    if (e instanceof DOMException && e.name === 'AbortError') throw e
    throw new ApiError(0, 'The platform cannot be reached')
  })
  if (response.status === 401 && again && await renew()) return send(path, o, false)
  if (!response.ok) throw await problem(response)
  return response
}

export async function api<T = void>(path: string, options: Options = {}): Promise<T> {
  const text = await (await send(path, options)).text()
  return (text ? JSON.parse(text) : undefined) as T
}

export async function gql<T>(query: string, variables: Record<string, unknown> = {}, signal?: AbortSignal): Promise<T> {
  const result = await api<{ data: T; errors?: { message: string; extensions?: { code?: string; errors?: Violation[] } }[] }>('/graphql', { body: { query, variables }, signal })
  if (result.errors?.length) {
    const first = result.errors[0]
    const status = first.extensions?.code === 'FORBIDDEN' ? 403 : first.extensions?.code === 'NOT_FOUND' ? 404 : 422
    throw new ApiError(status, first.message, first.extensions?.code, first.extensions?.errors)
  }
  return result.data
}

/** Saves an answer as a file. */
export async function download(path: string, fileName: string) {
  const blob = await (await send(path, {})).blob()
  const link = Object.assign(document.createElement('a'), { href: URL.createObjectURL(blob), download: fileName })
  link.click()
  setTimeout(() => URL.revokeObjectURL(link.href), 10_000)
}
