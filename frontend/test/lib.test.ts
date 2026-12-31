import { expect, test } from 'vitest'
import { label, pageOf, showValue } from '@/lib/format'
import { operatorsFor, parse } from '@/lib/schema'
import { segments } from '@/lib/series'
import type { Observation } from '@/lib/types'

test('values are shown in words', () => {
  expect(showValue(null)).toBe('–')
  expect(showValue(true)).toBe('yes')
  expect(showValue({ system: 'http://loinc.org', code: '4548-4', display: 'HbA1c' })).toBe('HbA1c (4548-4)')
  expect(showValue({ value: 5.5, unit: 'mmol/l', comparator: '<' })).toBe('< 5.5 mmol/l')
  expect(label({ objectType: 'Order', properties: { total: 5, no: 'A1' } })).toBe('A1')
  expect(label({ objectType: 'Order', properties: { total: 5 } })).toBe('Order')
})

test('input is read according to the type', () => {
  expect(parse('DECIMAL', '1’250.5')).toBe(1250.5)
  expect(parse('BOOLEAN', 'false')).toBe(false)
  expect(parse('JSON', '{"a": 1}')).toEqual({ a: 1 })
  expect(() => parse('JSON', '{a')).toThrow('valid JSON')
  expect(parse('STRING', '007')).toBe('007')
  expect(operatorsFor('BOOLEAN')).toEqual(['EQUALS', 'NOT_EQUALS', 'IS_NULL'])
})

test('a line is interrupted where periods are missing', () => {
  const years = (...all: number[]) => all.map(y => ({ end: `${y}-12-31T00:00:00Z` }) as Observation)
  expect(segments(years(2019, 2020, 2021, 2024, 2025)).map(s => s.length)).toEqual([3, 2])
  expect(segments(years(2020, 2021, 2022))).toHaveLength(1)
})

test('notifications lead to a page', () => {
  expect(pageOf('/objects/1')).toBe('/objects/1')
  expect(pageOf('/actions/1')).toBe('/actions')
  expect(pageOf('/duplicates')).toBe('/duplicates')
  expect(pageOf('/workflows/1/runs/2')).toBe('/workflows/1/runs/2')
  expect(pageOf('/connectors')).toBe('/connectors')
  expect(pageOf('https://elsewhere.example/')).toBeNull()
  expect(pageOf(null)).toBeNull()
})
