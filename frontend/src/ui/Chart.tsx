import { showAmount, showCompact, showDay } from '@/lib/format'
import { at, segments } from '@/lib/series'
import type { Observation } from '@/lib/types'

const W = 720, H = 240, LEFT = 64, RIGHT = 16, TOP = 14, BOTTOM = 28

function ticks(min: number, max: number): number[] {
  const rough = (max - min) / 4 || 1, power = 10 ** Math.floor(Math.log10(rough))
  const step = [1, 2, 2.5, 5, 10].map(f => f * power).find(s => s >= rough)!
  const found = []
  for (let t = Math.ceil(min / step) * step; t <= max + step * 1e-6; t += step) found.push(Number(t.toPrecision(12)))
  return found
}

/** @param earlier values that were replaced later; they are shown as hollow points */
export function Chart({ values, earlier = [], title }: { values: Observation[]; earlier?: Observation[]; title: string }) {
  if (values.length < 2) return null
  const numbers = [...values, ...earlier].map(v => v.value)
  let min = Math.min(...numbers), max = Math.max(...numbers)
  if (min > 0 && min < max * 0.6) min = 0
  if (min === max) { min -= Math.abs(min) * 0.1 || 1; max += Math.abs(max) * 0.1 || 1 }
  const first = at(values[0]), last = at(values[values.length - 1])
  const x = (v: Observation) => LEFT + (at(v) - first) / (last - first || 1) * (W - LEFT - RIGHT)
  const y = (n: number) => TOP + (max - n) / (max - min) * (H - TOP - BOTTOM)
  const every = Math.max(1, Math.ceil(values.length / 7))
  return (
    <svg viewBox={`0 0 ${W} ${H}`} role="img" aria-label={title} className="w-full">
      {ticks(min, max).map(t => (
        <g key={t}>
          <line x1={LEFT} x2={W - RIGHT} y1={y(t)} y2={y(t)} className="stroke-outline-variant/40" />
          <text x={LEFT - 8} y={y(t) + 4} textAnchor="end" className="fill-on-surface-dim text-[11px]">{showCompact(t)}</text>
        </g>
      ))}
      {values.map((v, i) => i % every === 0 && <text key={v.end} x={x(v)} y={H - 8} textAnchor={i === 0 ? 'start' : 'middle'} className="fill-on-surface-dim text-[11px]">{showDay(v.end)}</text>)}
      {segments(values).map((part, i) => <polyline key={i} fill="none" strokeWidth={2} strokeLinejoin="round" className="stroke-accent" points={part.map(v => `${x(v)},${y(v.value)}`).join(' ')} />)}
      {earlier.map((v, i) => <circle key={`e${i}`} cx={x(v)} cy={y(v.value)} r={4} className="fill-surface-low stroke-warning" strokeWidth={1.5}><title>{`${showDay(v.end)}: ${showAmount(v)}, replaced on ${showDay(v.supersededAt)}`}</title></circle>)}
      {values.length <= 120 && values.map(v => <circle key={v.end + v.start} cx={x(v)} cy={y(v.value)} r={3.5} className="fill-accent"><title>{`${showDay(v.end)}: ${showAmount(v)}, ${v.source ?? 'entered here'}`}</title></circle>)}
    </svg>
  )
}
