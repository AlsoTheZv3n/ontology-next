import type { Observation } from './types'

export const at = (v: Observation) => Date.parse(v.end)

/** Splits a series where periods are missing: the line must not suggest values that nobody published. */
export function segments(values: Observation[]): Observation[][] {
  const steps = values.slice(1).map((v, i) => at(v) - at(values[i])).sort((a, b) => a - b)
  const usual = steps[Math.floor(steps.length / 2)] ?? 0
  const parts: Observation[][] = []
  values.forEach((v, i) => {
    if (i === 0 || at(v) - at(values[i - 1]) > usual * 1.6 + 4 * 86_400_000) parts.push([])
    parts[parts.length - 1].push(v)
  })
  return parts
}
