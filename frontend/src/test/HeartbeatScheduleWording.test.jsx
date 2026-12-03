import { describe, it, expect, vi, beforeEach } from 'vitest'
import { useState } from 'react'
import { render, screen, waitFor } from './test-utils.jsx'
import { LANG_STORAGE_KEY } from '../i18n/dateLocale.js'
import { TR } from '../i18n/tr.js'
import { EN } from '../i18n/en.js'

const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({ api: withApiFallback({ monitoring: { dbQuerySchedulePreview: vi.fn() }, admin: { getHolidays: vi.fn() } }) }))
vi.mock('../components/ui/DateTimeField.jsx', () => ({
  default: ({ value, onChange, placeholder, disabled }) => <input aria-label={placeholder || 'date'} value={value || ''} disabled={disabled} onChange={(e) => onChange(e.target.value)} />,
}))
import { api } from '../api/client'
import ScheduleEditor, { SCHEDULE_WORDINGS } from '../components/dbquery/ScheduleEditor.jsx'

/**
 * Zamanlama düzenleyicisinin nabız sözcükleri (12. tür, 2026-11-26): `wording="heartbeat"` "çalışma" yerine "beklenen
 * sinyal" der, önizleme isteğine `previewExtra` (tolerans) eklenir ve her beklenen anın yanında sunucunun `deadlines[]`
 * saatleri ("en geç …") çizilir. Sözcük verilmezse dbquery metni ve görünümü BİREBİR (en geç saati çizilmez).
 */
const BASE = { schedule_mode: 'INTERVAL', interval_seconds: 3600, cron_expression: null, windows: [], blackouts: [], skip_holidays: false, skip_dates: [] }
function Harness(props) {
  const [v, setV] = useState(BASE)
  return <ScheduleEditor value={v} onChange={(p) => setV((s) => ({ ...s, ...p }))} {...props} />
}
const NEXT = ['2026-11-26T06:00:00', '2026-11-26T07:00:00']
const DEADLINES = ['2026-11-26T06:05:00', '2026-11-26T07:05:00']
const preview = () => document.querySelector('[data-slot="dbq-schedule-preview"]')

beforeEach(() => {
  vi.clearAllMocks()
  try { localStorage.clear(); localStorage.setItem(LANG_STORAGE_KEY, 'tr') } catch { /* yok */ }
})

describe('ScheduleEditor — nabız sözcükleri', () => {
  it('her sözcük anahtarının TR + EN metni var', () => {
    for (const key of Object.values(SCHEDULE_WORDINGS.heartbeat)) {
      expect(TR[key], `TR ${key}`).toBeTruthy()
      expect(EN[key], `EN ${key}`).toBeTruthy()
    }
    expect(TR['hbm.sched.deadline']).toContain('{0}')
    expect(EN['hbm.sched.deadline']).toContain('{0}')
  })

  it('wording="heartbeat": başlıklar sinyal dilinde; önizleme gövdesine tolerans eklenir; her anın yanında "en geç" saati', async () => {
    const previewApi = vi.fn(() => Promise.resolve({ success: true, data: { valid: true, errors: [], next: NEXT, deadlines: DEADLINES, effective_interval_seconds: 3600, never_runs: false } }))
    render(<Harness wording="heartbeat" previewApi={previewApi} previewExtra={{ grace_seconds: 300 }} minIntervalSeconds={60} />)
    expect(document.querySelector('[data-slot="dbq-schedule-editor"]')).toHaveAttribute('data-wording', 'heartbeat')
    expect(screen.getAllByText('Sinyal ne sıklıkla beklensin?').length).toBeGreaterThan(0)
    await waitFor(() => expect(preview().getAttribute('data-state')).toBe('ok'), { timeout: 2000 })
    expect(preview().textContent).toContain('Sonraki 10 beklenen sinyal')
    expect(previewApi.mock.calls[0][0]).toMatchObject({ schedule_mode: 'INTERVAL', interval_seconds: 3600, grace_seconds: 300 })
    const dl = [...preview().querySelectorAll('[data-slot="dbq-next-run-deadline"]')].map((e) => e.textContent)
    expect(dl).toHaveLength(2)
    expect(dl[0]).toMatch(/^en geç .*26\.11\.2026 09:05/)
    expect(dl[1]).toMatch(/^en geç .*26\.11\.2026 10:05/)
  })

  it('sözcük yok (dbquery): sunucu deadlines gönderse de "en geç" çizilmez; dbquery metni ve gövdesi aynı', async () => {
    api.monitoring.dbQuerySchedulePreview.mockResolvedValue({ success: true, data: { valid: true, errors: [], next: NEXT, deadlines: DEADLINES, effective_interval_seconds: 3600, never_runs: false } })
    render(<Harness />)
    expect(document.querySelector('[data-slot="dbq-schedule-editor"]').hasAttribute('data-wording')).toBe(false)
    await waitFor(() => expect(preview().getAttribute('data-state')).toBe('ok'), { timeout: 2000 })
    expect(preview().querySelectorAll('[data-slot="dbq-next-run-deadline"]')).toHaveLength(0)
    expect(preview().textContent).toContain(TR['dbq.sched.previewTitle'])
    expect(api.monitoring.dbQuerySchedulePreview.mock.calls[0][0]).not.toHaveProperty('grace_seconds')
  })

  it('"hiç sinyal beklenmiyor" bandı nabız metniyle', async () => {
    const previewApi = vi.fn(() => Promise.resolve({ success: true, data: { valid: true, errors: [], next: [], deadlines: [], effective_interval_seconds: 3600, never_runs: true } }))
    render(<Harness wording="heartbeat" previewApi={previewApi} />)
    await waitFor(() => expect(preview().textContent).toContain('Bu zamanlamada hiç sinyal beklenmiyor'), { timeout: 2000 })
  })
})
