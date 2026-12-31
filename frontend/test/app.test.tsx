import { render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { expect, test, vi } from 'vitest'
import App from '@/App'
import { COMPANY, object, platform, session } from './platform'

const open = (path: string) => { window.history.pushState({}, '', path); render(<App />) }

test('someone without a session signs in, and signs out again', async () => {
  let signedIn = false
  const calls = platform(c => {
    if (c.path === '/api/auth/refresh') return { status: 401, body: { detail: 'No session', code: 'UNAUTHENTICATED' } }
    if (c.path === '/api/auth/config') return { body: { registrationEnabled: false } }
    if (c.path === '/api/auth/login') { signedIn = (c.body as { password: string }).password === 'right-password'; return signedIn ? { body: session() } : { status: 401, body: { detail: 'Wrong workspace, e-mail or password' } } }
    if (c.path === '/graphql') return { body: { data: { t0: { totalCount: 1234 }, getPendingActions: [] } } }
  })
  open('/')
  await userEvent.type(await screen.findByLabelText('Workspace'), 'Acme')
  await userEvent.type(screen.getByLabelText('E-mail'), 'anna@example.com')
  await userEvent.type(screen.getByLabelText('Password'), 'wrong-password')
  await userEvent.click(screen.getByRole('button', { name: 'Sign in' }))
  expect((await screen.findByRole('alert')).textContent).toBe('Wrong workspace, e-mail or password')
  expect(screen.queryByText('Create a workspace')).toBeNull()

  await userEvent.clear(screen.getByLabelText('Password'))
  await userEvent.type(screen.getByLabelText('Password'), 'right-password')
  await userEvent.click(screen.getByRole('button', { name: 'Sign in' }))
  expect(await screen.findByText(/^1.234$/)).toBeTruthy()
  expect(calls.find(c => c.path === '/api/v1/ontology/object-types')!.token).toBe('Bearer first')
  expect((localStorage as unknown as { values(): string[] }).values()).toEqual(['acme'])   // the token is kept in memory only

  await userEvent.click(screen.getByRole('button', { name: 'Sign out' }))
  expect(await screen.findByLabelText('Workspace')).toBeTruthy()
  expect(calls.some(c => c.path === '/api/auth/logout')).toBe(true)
})

test('the menu shows only what the person may use', async () => {
  platform(c => c.path === '/graphql' ? { body: { data: { t0: { totalCount: 0 } } } } : undefined, ['schema:read', 'objects:read'])
  open('/')
  const menu = await screen.findByRole('navigation')
  expect(within(menu).getAllByRole('link').map(l => l.textContent)).toEqual(['Overview', 'Objects', 'Screener', 'Schema', 'Functions', 'Settings'])
})

test('a token that has run out is renewed once for several requests', async () => {
  let renewals = 0
  platform(c => {
    if (c.path === '/api/auth/refresh') return { body: session(undefined, ++renewals === 1 ? 'old' : 'new') }
    if (c.token === 'Bearer old') return { status: 401, body: { detail: 'Expired' } }
    if (c.path === '/graphql') return { body: { data: { t0: { totalCount: 7 }, getPendingActions: [] } } }
  })
  open('/')
  expect(await screen.findByText('7')).toBeTruthy()
  expect(renewals).toBe(2)
})

test('objects are filtered with the right type of value', async () => {
  const calls = platform(c => c.path === '/graphql' ? { body: { data: { searchObjects: { items: [object('o1', { name: 'Alder AG', employees: 12 })], totalCount: 1, hasNextPage: false, cursor: null } } } } : undefined)
  open('/browse/Company')
  expect(await screen.findByRole('link', { name: 'Alder AG' })).toBeTruthy()
  await userEvent.selectOptions(screen.getByLabelText('Property'), 'employees')
  await userEvent.selectOptions(screen.getByLabelText('Condition'), 'GREATER_THAN')
  await userEvent.type(screen.getByLabelText('Value'), 'many')
  await userEvent.click(screen.getByRole('button', { name: 'Add filter' }))
  expect(await screen.findByText('many is not a number')).toBeTruthy()
  await userEvent.clear(screen.getByLabelText('Value'))
  await userEvent.type(screen.getByLabelText('Value'), "1'000")
  await userEvent.click(screen.getByRole('button', { name: 'Add filter' }))
  await waitFor(() => expect((calls.filter(c => c.path === '/graphql').at(-1)!.body as { variables: { f: unknown } }).variables.f).toEqual([{ property: 'employees', operator: 'GREATER_THAN', value: 1000 }]))
})

test('an edit sends only what changed, with the version that was shown', async () => {
  const calls = platform(c => {
    if (c.method === 'PATCH') return { status: 409, body: { detail: 'The object was changed in the meantime', code: 'CONFLICT' } }
    if (c.path === '/api/v1/objects/o1') return { body: object('o1', { name: 'Alder AG', employees: 12, website: 'https://alder.example' }) }
  })
  open('/objects/o1')
  expect((await screen.findByRole('link', { name: 'https://alder.example' })).getAttribute('rel')).toBe('noreferrer')
  await userEvent.click(screen.getByRole('button', { name: 'Edit' }))
  await userEvent.clear(screen.getByLabelText('Employees'))
  await userEvent.type(screen.getByLabelText('Employees'), '13')
  await userEvent.clear(screen.getByLabelText('Website'))
  await userEvent.click(screen.getByRole('button', { name: 'Save' }))
  expect((await screen.findByRole('alert')).textContent).toContain('changed in the meantime')
  const sent = calls.find(c => c.method === 'PATCH')!
  expect(sent.body).toEqual({ employees: 13, website: null })
  expect(sent.query.get('expectedVersion')).toBe('3')
  expect(screen.getByRole('button', { name: 'Show the current state' })).toBeTruthy()
})

test('values show their source, and what replaced values were', async () => {
  const metric = { apiName: 'revenue', displayName: 'Revenue', monetary: true, objectType: 'Company' }
  const value = (year: number, amount: number, more = {}) => ({ start: `${year}-01-01T00:00:00Z`, end: `${year}-12-31T00:00:00Z`, value: amount, unit: null, currency: 'USD', frequency: 'YEARLY', source: 'edgar', reference: `10-K ${year}`, knownFrom: `${year + 1}-02-10T00:00:00Z`, supersededAt: null, fetchedAt: '2026-12-01T00:00:00Z', ...more })
  platform(c => {
    if (c.path === '/api/v1/objects/o1') return { body: object('o1', { name: 'Alder AG' }) }
    if (c.path === '/api/v1/objects/o1/metrics') return { body: [{ metric, count: 3, latest: value(2025, 5_000_000), stale: false }] }
    if (c.path === '/api/v1/objects/o1/observations') return { body: { values: [value(2024, 4_000_000), ...(c.query.get('history') ? [value(2024, 3_900_000, { supersededAt: '2026-02-10T00:00:00Z' })] : []), value(2025, 5_000_000)] } }
    if (c.path === '/api/v1/sources') return { body: [{ name: 'edgar', displayName: 'SEC EDGAR', attribution: 'Source: SEC, EDGAR', termsUrl: null, lastDeliveryAt: null, overdue: false }] }
  })
  open('/objects/o1')
  await userEvent.click(await screen.findByRole('tab', { name: 'Values over time' }))
  expect(await screen.findByRole('img', { name: 'Revenue over time' })).toBeTruthy()
  expect(await screen.findAllByText('SEC EDGAR')).toHaveLength(2)
  await userEvent.click(screen.getByLabelText('Show replaced values'))
  expect(await screen.findByText('3.9M USD')).toBeTruthy()
  expect(screen.getByText('Source: SEC, EDGAR')).toBeTruthy()
  expect(screen.getByText(/Nothing here is investment or medical advice/)).toBeTruthy()
})

test('a duplicate is merged into the object that is kept, and this can be undone', async () => {
  const side = (id: string, name: string) => ({ id, objectTypeName: 'Company', properties: { name }, version: 1, createdAt: '2026-01-02T08:00:00Z', updatedAt: null })
  let waiting = true
  const calls = platform(c => {
    if (c.path === '/api/v1/resolution/pending') return { body: waiting ? [{ id: 'd1', a: side('a', 'Alder AG'), b: side('b', 'Alder Ltd'), matchType: 'FUZZY', confidence: 0.91, features: {}, createdAt: '2026-01-02T08:00:00Z' }] : [] }
    if (c.path === '/api/v1/resolution/d1/approve') { waiting = false; return { body: { id: 'd1', status: 'APPROVED', winnerId: 'b' } } }
    if (c.path === '/api/v1/resolution/d1/undo') { waiting = true; return { body: { id: 'd1', status: 'PENDING', winnerId: null } } }
  })
  open('/duplicates')
  expect(await screen.findByText('91 % alike')).toBeTruthy()
  await userEvent.click(screen.getAllByRole('button', { name: 'Keep this one' })[1])
  expect(await screen.findByText('Alder AG and Alder Ltd are one object now.')).toBeTruthy()
  expect(calls.find(c => c.path.endsWith('/approve'))!.query.get('winner')).toBe('b')
  await userEvent.click(screen.getByRole('button', { name: 'Undo' }))
  expect(await screen.findByText('91 % alike')).toBeTruthy()
})

test('a person is erased only after a look at what that changes', async () => {
  vi.stubGlobal('confirm', () => true)
  const report = { executed: false, objects: [{ id: 'o1', objectType: 'Company', properties: ['contact'] }], records: {} }
  const calls = platform(c => c.path === '/api/v1/privacy/erasure/preview' ? { body: report } : c.path === '/api/v1/privacy/erasure' ? { body: { ...report, executed: true, records: { comments: 2 } } } : undefined)
  open('/privacy')
  await userEvent.type(await screen.findByLabelText('What identifies the person, one per line'), 'eva@example.com')
  expect(screen.queryByRole('button', { name: 'Erase for good' })).toBeNull()
  await userEvent.click(screen.getByRole('button', { name: 'Show what would be erased' }))
  await userEvent.click(await screen.findByRole('button', { name: 'Erase for good' }))
  expect(await screen.findByText('Also changed: comments (2)')).toBeTruthy()
  expect(calls.find(c => c.path === '/api/v1/privacy/erasure')!.body).toEqual({ identifiers: ['eva@example.com'], mode: 'EXACT', reason: null })
})

test('a new encryption key is created on request', async () => {
  vi.stubGlobal('confirm', () => true)
  const key = { version: 1, status: 'ACTIVE', createdAt: '2026-12-01T00:00:00Z', sweptAt: '2026-12-01T00:00:00Z' }
  const calls = platform(c => c.path !== '/api/v1/privacy/keys' ? undefined : { body: c.method === 'POST' ? [{ ...key, version: 2, sweptAt: null }, { ...key, status: 'RETIRING' }] : [key] })
  open('/privacy')
  await userEvent.click(await screen.findByRole('button', { name: 'New key' }))
  expect(await screen.findByText('data is being moved')).toBeTruthy()
  expect(calls.filter(c => c.method === 'POST' && c.path === '/api/v1/privacy/keys')).toHaveLength(1)
  expect((screen.getByRole('button', { name: 'New key' }) as HTMLButtonElement).disabled).toBe(true)
})

test('the screener asks the platform and shows where each number comes from', async () => {
  const revenue = { apiName: 'revenue', displayName: 'Revenue', monetary: true, objectType: 'Company' }
  const calls = platform(c => {
    if (c.path === '/api/v1/metrics') return { body: [revenue] }
    if (c.path === '/api/v1/screen') return { body: { columns: [{ metric: 'revenue', measure: 'CHANGE', frequency: null }], totalCount: 120, currencies: ['USD'],
      rows: [{ id: 'o1', label: 'Alder AG', properties: {}, cells: [{ value: 11.119, end: '2025-12-31T00:00:00Z', unit: null, currency: 'USD', source: 'edgar', reference: '10-K', stale: true }] }] } }
  })
  open('/screener')
  await userEvent.selectOptions(await screen.findByLabelText('As'), 'CHANGE')
  await userEvent.type(screen.getAllByLabelText('Value')[0], '10')
  await userEvent.click(screen.getByRole('button', { name: 'Add condition' }))
  expect(await screen.findByText('11.12 %')).toBeTruthy()
  expect(screen.getByText(/2025-12-31 · edgar/)).toBeTruthy()
  expect(screen.getByText('old')).toBeTruthy()
  await userEvent.click(screen.getByRole('button', { name: 'Next' }))
  await waitFor(() => expect(calls.filter(c => c.path === '/api/v1/screen').at(-1)!.body).toMatchObject({ objectType: 'Company', offset: 50, limit: 50, conditions: [{ column: { metric: 'revenue', measure: 'CHANGE' }, operator: 'GREATER_THAN', value: 10 }] }))
})

test('a data source shows its loads and what was rejected', async () => {
  const calls = platform(c => {
    if (c.path === '/api/v1/connectors/s1') return { body: { id: 's1', apiName: 'crm', displayName: 'CRM', connectorType: 'REST_API', targetObjectType: 'Company', config: { url: 'https://crm.example', authToken: '***' }, syncIntervalCron: null, isActive: true,
      running: false, consecutiveFailures: 0, nextRunAt: null, lastSyncedAt: '2026-01-02T08:00:00Z', priority: 100, overdueSince: null, terms: { attribution: null, url: null, expectedIntervalHours: null } } }
    if (c.path === '/api/v1/connectors/s1/runs') return { body: [{ id: 'r1', status: 'PARTIAL', requestedBy: 'anna@example.com', read: 46, created: 45, updated: 0, unchanged: 0, deleted: 0, rejected: 1, error: null, createdAt: '2026-01-02T08:00:00Z', startedAt: null, finishedAt: null }] }
    if (c.path === '/api/v1/connectors/s1/rejected-records') return { body: [{ id: 'x1', externalId: '46', record: { revenue: 'many' }, reasons: [{ field: 'revenue', message: 'has to be a number' }], createdAt: '2026-01-02T08:00:00Z' }] }
    if (c.path === '/api/v1/connectors/s1/sync') return { status: 202, body: { id: 'r2' } }
  })
  open('/connectors/s1')
  expect(await screen.findByText('revenue has to be a number')).toBeTruthy()
  expect(screen.getByText('partial')).toBeTruthy()
  await userEvent.click(screen.getByRole('button', { name: 'Load now' }))
  await waitFor(() => expect(calls.find(c => c.path.endsWith('/sync'))!.body).toEqual({ full: false, allowMassDelete: false }))
})

test('a run of a workflow shows its steps', async () => {
  platform(c => {
    if (c.path === '/api/v1/workflows/w1') return { body: { id: 'w1', name: 'Large order', description: null, trigger: { type: 'OBJECT_CREATED', objectType: 'Order', linkType: null, properties: null, condition: null, cron: null }, steps: [{ type: 'LOG' }], active: true, createdBy: 'anna', updatedAt: '2026-01-02T08:00:00Z', nextRunAt: null } }
    if (c.path === '/api/v1/workflows/runs/r1') return { body: { id: 'r1', workflowId: 'w1', status: 'FAILED', trigger: {}, error: 'Step credit failed', createdBy: null, createdAt: '2026-01-02T08:00:00Z', startedAt: null, finishedAt: null, resumeAt: null, results: [{ step: 'credit', type: 'WEBHOOK', status: 'FAILED', error: 'Status 500', attempts: 3, durationMs: 120, finishedAt: '2026-01-02T08:00:00Z' }] } }
  })
  open('/workflows/w1/runs/r1')
  expect(await screen.findByText('Status 500')).toBeTruthy()
  expect(screen.getByRole('alert').textContent).toBe('Step credit failed')
  expect(screen.getByText(/Starts Order created/)).toBeTruthy()
})

test('the agent changes something only after a yes', async () => {
  const action = { id: 'a1', actionType: 'closeOrder', objectId: 'o1', status: 'PENDING_APPROVAL', performedBy: 'anna@example.com', performedAt: '2026-01-02T08:00:00Z', beforeState: { status: 'open', no: 'A1' }, afterState: { status: 'closed', no: 'A1' }, reasoning: 'You asked for it' }
  const calls = platform(c => c.path !== '/graphql' ? undefined : (c.body as { query: string }).query.includes('agentChat')
    ? { body: { data: { agentChat: { sessionId: 's1', message: 'I propose to close it.', toolCalls: [{ tool: 'proposeAction', durationMs: 5, error: null }], pendingApprovals: [action], inputTokens: 100, outputTokens: 20, cost: null } } } }
    : { body: { data: { confirmAgentAction: { status: 'EXECUTED', message: null } } } })
  open('/agent')
  await userEvent.type(await screen.findByLabelText('Question'), 'Close order A1{Enter}')
  expect(await screen.findByText('Proposed: closeOrder')).toBeTruthy()
  expect(screen.getByRole('row', { name: 'status open closed' })).toBeTruthy()
  expect(calls.filter(c => c.path === '/graphql')).toHaveLength(1)
  await userEvent.click(screen.getByRole('button', { name: 'Do it' }))
  expect(await screen.findByText('executed')).toBeTruthy()
  expect((calls.at(-1)!.body as { variables: object }).variables).toEqual({ s: 's1', a: 'a1', approved: true })
})

test('an object goes to the next state, through an action where one is needed', async () => {
  let version = 3
  const calls = platform(c => {
    if (c.path === '/api/v1/objects/o1') return { body: { ...object('o1', { name: 'Alder AG' }), version } }
    if (c.path === '/api/v1/objects/o1/transitions' && c.method === 'GET') return { body: { property: 'status', state: version === 3 ? 'draft' : 'submitted', transitions: version === 3 ? [{ from: 'draft', to: 'submitted' }] : [{ from: 'submitted', to: 'paid', action: 'pay' }] } }
    if (c.path === '/api/v1/objects/o1/transitions') { version = 4; return { body: {} } }
    if (c.path === '/graphql') return { body: { data: { executeAction: { status: 'PENDING_APPROVAL', message: null } } } }
  }, ['schema:read', 'objects:read', 'objects:write', 'actions:execute'])
  open('/objects/o1')
  await userEvent.click(await screen.findByRole('button', { name: 'to submitted' }))
  await userEvent.click(await screen.findByRole('button', { name: 'to paid' }))
  expect(await screen.findByText('Somebody else has to approve this now.')).toBeTruthy()
  expect(calls.find(c => c.path.endsWith('/transitions') && c.method === 'POST')!.body).toEqual({ to: 'submitted', expectedVersion: 3 })
  expect((calls.find(c => c.path === '/graphql')!.body as { variables: object }).variables).toEqual({ t: 'pay', id: 'o1', p: { status: 'paid' } })
})

test('a data profile restricts a type to the objects of a ward', async () => {
  const calls = platform(c => {
    if (c.path === '/api/v1/ontology/link-types') return { body: [{ id: 'l1', apiName: 'part_of', displayName: 'Part of', sourceObjectTypeId: COMPANY.id, targetObjectTypeId: COMPANY.id, cardinality: 'MANY_TO_ONE', description: null, properties: [] }] }
    if (c.path === '/graphql') return { body: { data: { searchObjects: { items: [object('o9', { name: 'Holding' })] } } } }
  })
  open('/data-profiles')
  const user = userEvent.setup()
  await user.click(await screen.findByRole('button', { name: 'New profile' }))
  await user.type(screen.getByLabelText('Name'), 'Reception')
  await user.selectOptions(screen.getByLabelText('Clinical data'), 'hidden')
  await user.selectOptions(screen.getByLabelText('Add an exception for'), 'Company')
  await user.selectOptions(screen.getByLabelText('Objects'), 'read only')
  await user.selectOptions(screen.getByLabelText('Only some of them'), 'those that are linked to certain objects')
  await user.selectOptions(screen.getByLabelText('Next link'), 'Part of')
  await user.type(screen.getByLabelText('Company with Name'), 'Hold')
  await user.click(await screen.findByRole('button', { name: 'Holding' }))
  await user.click(screen.getByRole('button', { name: 'Save' }))
  await waitFor(() => expect(calls.find(c => c.method === 'POST' && c.path === '/api/v1/data-profiles')?.body).toEqual({ name: 'Reception', description: null, rules: { identifying: 'VISIBLE', clinical: 'HIDDEN', otherTypes: 'WRITE', purpose: null, export: false, emergency: false,
    types: { Company: { level: 'READ', identifying: null, clinical: null, rows: { path: ['part_of'], objects: ['o9'], property: null, values: [] } } } } }))
})

test('hidden data is named, and shown in an emergency', async () => {
  let until: string | null = null
  const calls = platform(c => {
    if (c.path === '/api/v1/me/data-profile') return { body: { profile: 'Ward north', description: null, purpose: null, emergencyPossible: true, emergencyUntil: until } }
    if (c.path === '/api/v1/me/emergency-access') { until = c.method === 'POST' ? '2026-01-02T09:00:00Z' : null; return { status: 201, body: {} } }
    if (c.path === '/api/v1/objects/o1') return { body: { ...object('o1', { name: 'Alder AG', ...(until ? { employees: 12 } : {}) }), masked: until ? [] : ['employees'] } }
  })
  open('/objects/o1')
  const user = userEvent.setup()
  await screen.findByText('hidden from you')
  await user.click(await screen.findByRole('button', { name: 'Emergency access' }))
  await user.type(screen.getByLabelText('Reason'), 'Unconscious patient')
  await user.click(screen.getByRole('button', { name: 'Show all data' }))
  await screen.findByText(/Emergency access until/)
  await screen.findByText('12')
  expect(calls.find(c => c.path === '/api/v1/me/emergency-access')!.body).toEqual({ reason: 'Unconscious patient', minutes: 60 })
})

test('a cohort is counted, and its definition stands next to the number', async () => {
  const definition = { criteria: [{ kind: 'CONDITION', codes: ['E10', 'E11'] }, { kind: 'VALUE', metric: 'hba1c', operator: 'GREATER_THAN', value: 7, unit: '%', withinMonths: 12 }] }
  const answer = { id: 'r1', cohortId: null, definition, criteria: ['condition E10 or E11, including more specific codes', 'last value of hba1c in the last 12 months > 7 %'], asOf: '2026-01-02', dataAt: '2026-01-02T08:00:00Z',
    codes: [[{ system: null, code: 'E11.9', display: 'Type 2 diabetes' }], []], patients: 97, fewerThan: null, population: 1000, fingerprint: 'a' }
  const calls = platform(c => {
    if (c.path === '/api/v1/metrics') return { body: [{ apiName: 'hba1c', displayName: 'HbA1c', monetary: false, objectType: 'Patient' }] }
    if (c.path === '/api/v1/cohorts/runs') return { body: c.method === 'POST' ? answer : [{ ...answer, id: 'r0', patients: null, fewerThan: 5, fingerprint: null }] }
    if (c.path === '/api/v1/cohorts/members') return { body: [{ ...object('o1', { familyName: 'Muster', birthYear: 1950, sex: 'female' }), objectType: 'Patient' }] }
  })
  open('/cohorts')
  const user = userEvent.setup()
  await user.type(await screen.findByLabelText('Codes, such as E11'), 'E10, E11')
  await user.click(screen.getByRole('button', { name: 'Add' }))
  await user.selectOptions(screen.getByLabelText('Criterion'), 'Value')
  await user.selectOptions(screen.getByLabelText('Last value'), 'GREATER_THAN')
  await user.type(screen.getByLabelText('Number'), '7')
  await user.type(screen.getByLabelText('Unit'), '%')
  await user.type(screen.getByLabelText('In the last months'), '12')
  await user.click(screen.getByRole('button', { name: 'Add' }))
  await user.click(screen.getByRole('button', { name: 'Count patients' }))
  expect((await screen.findByRole('status')).textContent).toMatch(/^97 of 1.000 patients$/)
  expect((calls.find(c => c.method === 'POST' && c.path === '/api/v1/cohorts/runs')!.body as { definition: object }).definition).toEqual(definition)
  screen.getByText('condition E10 or E11, including more specific codes')
  screen.getByText(/^fewer than 5 of 1.000$/)
  await user.click(screen.getByRole('button', { name: 'Show the patients' }))
  await screen.findByRole('link', { name: 'Muster' })
})

test('a function is tried out before it is saved', async () => {
  const calls = platform(c => c.path === '/api/v1/functions/evaluate' ? { body: { value: 24.7, micros: 40 } } : undefined)
  open('/functions')
  const user = userEvent.setup()
  await user.click(await screen.findByRole('button', { name: 'New function' }))
  await user.type(screen.getByLabelText('Name'), 'bmi')
  await user.type(screen.getByLabelText('Parameters, with commas'), 'weight, height')
  await user.type(screen.getByLabelText('Formula'), 'round(weight / (height * height), 1)')
  await user.type(screen.getByLabelText('weight'), '80')
  await user.type(screen.getByLabelText('height'), '1.8')
  await user.click(screen.getByRole('button', { name: 'Try it out' }))
  expect((await screen.findByRole('status')).textContent).toBe('= 24.7')
  expect(calls.find(c => c.path === '/api/v1/functions/evaluate')!.body).toEqual({ expression: 'round(weight / (height * height), 1)', input: { weight: 80, height: 1.8 } })
  await user.click(screen.getByRole('button', { name: 'Save' }))
  await waitFor(() => expect(calls.find(c => c.method === 'PUT')?.path).toBe('/api/v1/functions/bmi'))
  expect(calls.find(c => c.method === 'PUT')!.body).toEqual({ description: null, parameters: ['weight', 'height'], expression: 'round(weight / (height * height), 1)' })
})

test('a text fills the form, and the person creates the object', async () => {
  const text = 'Alder AG has twelve people'
  const calls = platform(c => {
    if (c.path === '/api/v1/settings/language-models') return { body: { allowed: null, inUse: { provider: 'ollama', model: 'small', local: true }, configured: [], namesHidden: false } }
    if (c.path === '/graphql' && JSON.stringify(c.body).includes('extractProperties')) return { body: { data: { extractProperties: { values: [
      { property: 'name', value: 'Alder AG', confidence: 0.98, quote: 'Alder AG' }, { property: 'employees', value: 12, confidence: 0.5, quote: 'twelve people' }] } } } }
    if (c.path === '/graphql') return { body: { data: { searchObjects: { items: [], totalCount: 0, hasNextPage: false, cursor: null } } } }
    if (c.path === '/api/v1/objects/o1') return { body: object('o1', { name: 'Alder AG' }) }
    if (c.path === '/api/v1/objects' && c.method === 'POST') return { status: 201, body: object('o1', { name: 'Alder AG' }) }
  })
  open('/browse/Company')
  const user = userEvent.setup()
  await user.click(await screen.findByRole('button', { name: 'New' }))
  await user.click(await screen.findByText('Fill in from a text'))
  await user.type(screen.getByLabelText(/^Text/), text)
  await user.click(screen.getByRole('button', { name: 'Suggest values' }))
  expect(await screen.findByText('“twelve people” – 50 % sure, please check')).toBeTruthy()
  expect(calls.some(c => c.path === '/api/v1/objects')).toBe(false)
  await user.click(screen.getByRole('button', { name: 'Create' }))
  await waitFor(() => expect(calls.find(c => c.path === '/api/v1/objects')?.body).toEqual({ objectType: 'Company', properties: { name: 'Alder AG', employees: 12 } }))
})

test('a page that fails says why', async () => {
  platform(c => c.path === '/api/v1/connectors' ? { status: 503, body: { detail: 'The database is being maintained' } } : undefined)
  open('/connectors')
  expect((await screen.findByRole('alert', {}, { timeout: 12_000 })).textContent).toBe('The database is being maintained')
}, 15_000)

test('every page opens', async () => {
  platform(c => {
    if (c.path === '/graphql') return { body: { data: { getPendingActions: [], getActionLog: [], searchObjects: { items: [], totalCount: 0, hasNextPage: false, cursor: null }, t0: { totalCount: 0 } } } }
    if (c.path === '/api/v1/tenant') return { body: { tenant: { name: 'Acme', slug: 'acme', plan: 'PRO', maxObjectTypes: 50, maxObjects: 1000, maxConnectors: 10 }, usage: { objectTypes: 1, objects: 2, connectors: 0, users: 1 } } }
    if (c.path === '/api/v1/settings/medical-data') return { body: { policy: 'BLOCKED' } }
    if (c.path === '/api/v1/settings/language-models') return { body: { allowed: ['local'], inUse: null, configured: [], namesHidden: false } }
    if (c.path === '/api/v1/notifications/settings') return { body: { language: 'en', channels: [], available: ['SLACK'] } }
    if (c.path === '/api/v1/billing/usage') return { body: { events: { AGENT_CALL: 3 } } }
    if (c.path.endsWith('/report')) return { status: 404, body: { detail: 'Report not found', code: 'NOT_FOUND' } }
  })
  for (const [path, title] of [['/actions', 'Approvals'], ['/connectors', 'Data sources'], ['/duplicates', 'Duplicates'], ['/quality', 'Data quality'], ['/workflows', 'Workflows'], ['/schema', 'Schema'], ['/screener', 'Screener'],
    ['/agent', 'Agent'], ['/audit', 'Audit trail'], ['/members', 'Members'], ['/api-keys', 'API keys'], ['/settings', 'Settings'], ['/privacy', 'Privacy'], ['/access-log', 'Access log'], ['/data-profiles', 'Data profiles'], ['/cohorts', 'Cohorts'], ['/functions', 'Functions'], ['/operations', 'Operations'], ['/notifications', 'Notifications'], [`/browse/${COMPANY.apiName}`, 'Company']]) {
    window.history.pushState({}, '', path)
    const view = render(<App />)
    expect(await screen.findByRole('heading', { level: 1, name: title }), path).toBeTruthy()
    await waitFor(() => expect(screen.queryAllByRole('status').filter(s => s.textContent === 'Loading'), path).toHaveLength(0))
    expect(screen.queryByRole('alert'), path).toBeNull()
    view.unmount()
  }
}, 30_000)
