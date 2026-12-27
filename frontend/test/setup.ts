import { cleanup, configure } from '@testing-library/react'
import { afterEach, beforeEach, vi } from 'vitest'

// Pages are loaded when they are opened, which takes a while on a busy machine
configure({ asyncUtilTimeout: 5000 })

// jsdom does not know it
HTMLDialogElement.prototype.showModal ??= function (this: HTMLDialogElement) { this.open = true }

beforeEach(() => {
  // Newer versions of Node have one of their own, which hides that of jsdom and does nothing without a file
  const kept = new Map<string, string>()
  vi.stubGlobal('localStorage', { getItem: (k: string) => kept.get(k) ?? null, setItem: (k: string, v: string) => { kept.set(k, v) }, values: () => [...kept.values()] })
})
afterEach(() => { cleanup(); vi.restoreAllMocks(); vi.unstubAllGlobals() })
