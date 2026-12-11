import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { useState } from 'react'
import { render, screen, fireEvent, within } from './test-utils.jsx'
import SmartDateTimeField from '../components/ui/SmartDateTimeField.jsx'
import { toIso } from '../utils/smartDateTime.js'
import { TR } from '../i18n/tr.js'
import { LANG_STORAGE_KEY } from '../i18n/dateLocale.js'

/**
 * `presetMode="future"` (Hatırlatmalar, 2026-12-11) — İSTEĞE BAĞLI kip. Varsayılan olay kaydı davranışı aynı kalır
 * (SmartDateTimeField.test.jsx onu pinler); burada ileri kip: ileri çipler, "yarın" yazımı, geçmiş seçenek seçilemez ve
 * bağlam satırı "N sonra" / geçmişte uyarısı.
 */
const L = (y, mo, d, h = 0, mi = 0) => new Date(y, mo - 1, d, h, mi, 0, 0)
const NOW = L(2026, 12, 11, 19, 10)   // akşam 19:10 — "Bu akşam" (18:00) geçmişte

function Harness({ initial = '', ...props }) {
  const [v, setV] = useState(initial)
  return (
    <>
      <label htmlFor="f">Tarih</label>
      <SmartDateTimeField id="f" value={v} onChange={setV} {...props} />
      <output data-testid="value">{v}</output>
    </>
  )
}
const input = () => screen.getByRole('textbox', { name: 'Tarih' })
const value = () => screen.getByTestId('value').textContent
const presets = () => screen.getAllByRole('button').filter((b) => b.dataset.slot === 'smart-datetime-preset')

beforeEach(() => {
  localStorage.setItem(LANG_STORAGE_KEY, 'tr')
  vi.useFakeTimers({ toFake: ['Date'], shouldAdvanceTime: true })
  vi.setSystemTime(NOW)
})
afterEach(() => { vi.useRealTimers() })

describe('SmartDateTimeField — ileri kip', () => {
  it('çipler ileriye bakar; geçmişte kalan "Bu akşam" seçilemez ve nedeni yazılır', () => {
    render(<Harness presetMode="future" />)
    expect(presets().map((b) => b.dataset.preset)).toEqual(['tonight', 'tomorrowMorning', 'tomorrowEvening', 'nextWeek', 'nextMonth'])
    const tonight = presets()[0]
    expect(tonight).toBeDisabled()
    expect(screen.getByText(TR['sdt.p.notePast'])).toBeInTheDocument()
    fireEvent.click(presets()[1])
    expect(value()).toBe(toIso(L(2026, 12, 12, 9, 0)))
  })

  it('"yarın 14:30" yazılınca kaydedilir; bağlam satırı "… sonra" der', () => {
    render(<Harness presetMode="future" />)
    fireEvent.focus(input())
    fireEvent.change(input(), { target: { value: 'yarın 14:30' } })
    expect(value()).toBe(toIso(L(2026, 12, 12, 14, 30)))
    const ctx = document.querySelector('[data-slot="smart-datetime-context"]')
    expect(ctx.textContent).toContain(' sonra · ')
    expect(ctx.dataset.warn).toBeUndefined()
  })

  it('geçmiş bir an seçiliyse bağlam uyarır (engellemez)', () => {
    render(<Harness presetMode="future" initial={toIso(L(2026, 12, 10, 9, 0))} />)
    const ctx = document.querySelector('[data-slot="smart-datetime-context"]')
    expect(ctx.textContent).toContain('geçmişte kalıyor')
    expect(ctx.dataset.warn).toBeDefined()
  })

  it('okunamayan metin ileri örneklerle açıklanır', () => {
    render(<Harness presetMode="future" />)
    fireEvent.focus(input())
    fireEvent.change(input(), { target: { value: 'gelecek salı' } })
    fireEvent.blur(input())
    const p = document.querySelector('[data-slot="smart-datetime-problem"]')
    expect(p.textContent).toContain('yarın 09:15')
  })

  it('varsayılan kip değişmedi: çipler geçmişe bakar, "yarın" okunamaz', () => {
    render(<Harness />)
    expect(presets().map((b) => b.dataset.preset)).not.toContain('tonight')
    fireEvent.focus(input())
    fireEvent.change(input(), { target: { value: 'yarın 14:30' } })
    fireEvent.blur(input())
    expect(value()).toBe('')
    expect(within(document.body).getByText((s) => s.includes('dün 09:15'))).toBeInTheDocument()
  })
})
