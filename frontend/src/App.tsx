import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { lazy, Suspense, useEffect, useState } from 'react'
import { BrowserRouter, Navigate, Route, Routes } from 'react-router-dom'
import { ErrorBoundary } from '@/layout/ErrorBoundary'
import { Layout } from '@/layout/Layout'
import { ApiError, onSession, renew, type Session } from '@/lib/http'
import { SessionContext } from '@/lib/session'
import { Login, SetPassword } from '@/pages/Login'
import { ErrorBox, Loading } from '@/ui'

const Overview = lazy(() => import('@/pages/Overview'))
const Objects = lazy(() => import('@/pages/Objects'))
const ObjectPage = lazy(() => import('@/pages/ObjectPage'))
const Graph = lazy(() => import('@/pages/Graph'))
const Screener = lazy(() => import('@/pages/Screener'))
const Schema = lazy(() => import('@/pages/Schema'))
const Connectors = lazy(() => import('@/pages/Connectors'))
const ConnectorPage = lazy(() => import('@/pages/ConnectorPage'))
const Duplicates = lazy(() => import('@/pages/Duplicates'))
const Quality = lazy(() => import('@/pages/Quality'))
const Actions = lazy(() => import('@/pages/Actions'))
const Workflows = lazy(() => import('@/pages/Workflows'))
const WorkflowPage = lazy(() => import('@/pages/WorkflowPage'))
const Agent = lazy(() => import('@/pages/Agent'))
const Audit = lazy(() => import('@/pages/Audit'))
const AccessLog = lazy(() => import('@/pages/AccessLog'))
const Cohorts = lazy(() => import('@/pages/Cohorts'))
const DataProfiles = lazy(() => import('@/pages/DataProfiles'))
const Members = lazy(() => import('@/pages/Members'))
const ApiKeys = lazy(() => import('@/pages/ApiKeys'))
const Functions = lazy(() => import('@/pages/Functions'))
const Settings = lazy(() => import('@/pages/Settings'))
const Privacy = lazy(() => import('@/pages/Privacy'))
const Operations = lazy(() => import('@/pages/Operations'))
const Notifications = lazy(() => import('@/pages/Notifications'))

const newQueries = () => new QueryClient({
  defaultOptions: { queries: { staleTime: 10_000, refetchOnWindowFocus: false, retry: (count, e) => count < 2 && e instanceof ApiError && (e.status === 0 || e.status >= 502) } },
})

export default function App() {
  const [queries] = useState(newQueries)
  const [session, setSession] = useState<Session | null | undefined>(undefined)
  const [error, setError] = useState<unknown>(null)

  useEffect(() => {
    const stop = onSession(next => {
      if (!next) queries.clear()   // nothing of one person is shown to the next one
      setSession(next)
    })
    renew().catch(setError)
    return stop
  }, [queries])

  if (session === undefined) return <main className="m-auto w-96">{error ? <ErrorBox error={error} /> : <Loading />}</main>
  return (
    <QueryClientProvider client={queries}>
      <BrowserRouter>
        <Routes>
          <Route path="/accept-invitation" element={<SetPassword purpose="invitation" />} />
          <Route path="/reset-password" element={<SetPassword purpose="reset" />} />
          {session ? <Route path="*" element={<SessionContext value={session}><SignedIn /></SessionContext>} /> : <Route path="*" element={<Login />} />}
        </Routes>
      </BrowserRouter>
    </QueryClientProvider>
  )
}

function SignedIn() {
  return (
    <Layout>
      <ErrorBoundary>
        <Suspense fallback={<Loading />}>
          <Routes>
            <Route path="/" element={<Overview />} />
            <Route path="/browse/:type?" element={<Objects />} />
            <Route path="/objects/:id" element={<ObjectPage />} />
            <Route path="/graph/:id" element={<Graph />} />
            <Route path="/screener" element={<Screener />} />
            <Route path="/cohorts" element={<Cohorts />} />
            <Route path="/functions" element={<Functions />} />
            <Route path="/schema" element={<Schema />} />
            <Route path="/connectors" element={<Connectors />} />
            <Route path="/connectors/:id" element={<ConnectorPage />} />
            <Route path="/duplicates" element={<Duplicates />} />
            <Route path="/quality" element={<Quality />} />
            <Route path="/actions/:id?" element={<Actions />} />
            <Route path="/workflows" element={<Workflows />} />
            <Route path="/workflows/:id" element={<WorkflowPage />} />
            <Route path="/workflows/:id/runs/:run" element={<WorkflowPage />} />
            <Route path="/agent" element={<Agent />} />
            <Route path="/audit" element={<Audit />} />
            <Route path="/access-log" element={<AccessLog />} />
            <Route path="/data-profiles" element={<DataProfiles />} />
            <Route path="/members" element={<Members />} />
            <Route path="/api-keys" element={<ApiKeys />} />
            <Route path="/privacy" element={<Privacy />} />
            <Route path="/operations" element={<Operations />} />
            <Route path="/settings" element={<Settings />} />
            <Route path="/notifications" element={<Notifications />} />
            <Route path="*" element={<Navigate to="/" replace />} />
          </Routes>
        </Suspense>
      </ErrorBoundary>
    </Layout>
  )
}
