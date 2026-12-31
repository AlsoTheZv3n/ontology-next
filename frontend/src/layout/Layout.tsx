import { useQuery } from '@tanstack/react-query'
import { Activity, Bell, Boxes, Cable, CheckSquare, ClipboardCheck, Copy, Database, GitFork, KeyRound, LayoutDashboard, LogOut, MessageSquare, ScanEye, ScrollText, Search, Settings, ShieldHalf, Sigma, Users, UsersRound, UserX, Workflow, Wrench, type LucideIcon } from 'lucide-react'
import type { ReactNode } from 'react'
import { NavLink } from 'react-router-dom'
import { api, signOut } from '@/lib/http'
import { useObjectTypes } from '@/lib/schema'
import { useSession } from '@/lib/session'
import type { SourceInfo } from '@/lib/types'
import { DataAccess } from './DataAccess'

/** Only what the person may use is shown. The platform checks every request again. */
const NAVIGATION: { title: string; items: [string, string, LucideIcon, string | null][] }[] = [
  { title: 'Data', items: [['/', 'Overview', LayoutDashboard, null], ['/browse', 'Objects', Boxes, 'objects:read'], ['/screener', 'Screener', Search, 'objects:read'], ['/cohorts', 'Cohorts', UsersRound, 'cohorts:run'], ['/agent', 'Agent', MessageSquare, 'agent:use']] },
  { title: 'Manage', items: [['/actions', 'Approvals', CheckSquare, 'actions:read'], ['/connectors', 'Data sources', Cable, 'connectors:read'], ['/duplicates', 'Duplicates', Copy, 'quality:read'],
    ['/quality', 'Data quality', ClipboardCheck, 'quality:read'], ['/workflows', 'Workflows', Workflow, 'workflows:read'], ['/schema', 'Schema', Database, 'schema:read'], ['/functions', 'Functions', Sigma, 'schema:read']] },
  { title: 'Workspace', items: [['/members', 'Members', Users, 'users:manage'], ['/api-keys', 'API keys', KeyRound, 'api-keys:manage'], ['/data-profiles', 'Data profiles', ShieldHalf, 'privacy:manage'],
    ['/audit', 'Audit trail', ScrollText, 'audit:read'], ['/access-log', 'Access log', ScanEye, 'access-log:read'], ['/privacy', 'Privacy', UserX, 'privacy:manage'], ['/operations', 'Operations', Wrench, 'workflows:manage'], ['/settings', 'Settings', Settings, null]] },
]

export function Layout({ children }: { children: ReactNode }) {
  const { user, tenant, can } = useSession()
  const types = useObjectTypes()
  const unread = useQuery({ queryKey: ['notifications', 'unread'], queryFn: () => api<unknown[]>('/api/v1/notifications', { query: { unreadOnly: true, limit: 50 } }), refetchInterval: 60_000 })
  const sources = useQuery({ queryKey: ['sources'], queryFn: () => api<SourceInfo[]>('/api/v1/sources'), enabled: can('objects:read'), staleTime: 300_000 })
  const notes = [...new Set((sources.data ?? []).map(s => s.attribution).filter(Boolean))]
  return (
    <div className="flex min-h-screen w-full">
      <aside className="sticky top-0 flex h-screen w-60 shrink-0 flex-col border-r border-outline-variant/20 bg-surface-low">
        <div className="flex items-center gap-3 px-5 pb-4 pt-5">
          <span className="rounded-lg bg-primary-container p-2"><GitFork size={18} className="text-primary" /></span>
          <div className="min-w-0"><p className="font-display text-sm font-bold">NextOntology</p><p className="truncate text-xs text-on-surface-dim">{tenant.name}</p></div>
        </div>
        <nav className="flex-1 space-y-5 overflow-y-auto px-3 py-2">
          {NAVIGATION.map(group => {
            const items = group.items.filter(([to, , , permission]) => (!permission || can(permission)) && (to !== '/cohorts' || types.data?.some(t => t.apiName === 'Patient')))
            return items.length > 0 && (
              <div key={group.title}>
                <p className="px-3 pb-1.5 text-[11px] font-medium text-on-surface-dim">{group.title}</p>
                {items.map(([to, name, Icon]) => (
                  <NavLink key={to} to={to} end={to === '/'} className={({ isActive }) =>
                    `flex items-center gap-3 rounded-lg px-3 py-2 text-sm ${isActive ? 'bg-surface-high font-medium text-on-surface' : 'text-on-surface-variant hover:bg-surface-container'}`}>
                    <Icon size={16} />{name}
                  </NavLink>
                ))}
              </div>
            )
          })}
        </nav>
        <div className="border-t border-outline-variant/20 p-3">
          <NavLink to="/notifications" className="flex items-center gap-3 rounded-lg px-3 py-2 text-sm text-on-surface-variant hover:bg-surface-container">
            <Bell size={16} />Notifications{unread.data && unread.data.length > 0 && <span className="ml-auto rounded-full bg-accent px-1.5 text-xs text-white">{unread.data.length}</span>}
          </NavLink>
          <div className="mt-1 flex items-center gap-2 px-3 py-1.5">
            <div className="min-w-0 flex-1"><p className="truncate text-xs font-medium">{user.email}</p><p className="text-xs text-on-surface-dim">{user.role.toLowerCase()}</p></div>
            <button type="button" aria-label="Sign out" title="Sign out" onClick={signOut} className="cursor-pointer rounded-md p-1.5 text-on-surface-dim hover:bg-surface-high"><LogOut size={16} /></button>
          </div>
        </div>
      </aside>
      <div className="flex min-w-0 flex-1 flex-col">
        <DataAccess />
        <main className="flex-1">{children}</main>
        {notes.length > 0 && (
          <footer className="space-y-0.5 border-t border-outline-variant/20 px-8 py-4 text-xs text-on-surface-dim">
            <p className="flex items-center gap-1.5"><Activity size={12} />For research only. Nothing here is investment or medical advice.</p>
            {notes.map(n => <p key={n}>{n}</p>)}
          </footer>
        )}
      </div>
    </div>
  )
}
