import { createContext, useContext } from 'react'
import type { Session } from './http'

export const SessionContext = createContext<Session | null>(null)

/** The signed-in user. Pages are only shown to someone who is. */
export function useSession() {
  const session = useContext(SessionContext)
  if (!session) throw new Error('Nobody is signed in')
  return { ...session, can: (permission: string) => session.user.permissions.includes(permission) }
}
