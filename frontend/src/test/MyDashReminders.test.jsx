import { describe, it, expect, vi } from 'vitest'

/**
 * Kişisel Panom "Hatırlatmalarım" kutusu (2026-12-11). Pinlenenler: katalogda `reminders.read` izniyle, `reminders` sayfasını
 * açar; varsayılan düzende ve hazır düzenlerde YOK (yalnız "Kutu ekle"); TV'de liste (DETAIL_ONLY). Özet: geciken + bugün
 * + 7 gün içindekiler en yakın önce; tamamlanan / tarihsiz sayılmaz; okunamayan veri "bilinmiyor" (asla "yaklaşan yok").
 */
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  formatDateSec: (s) => s ?? '',
  api: withApiFallback({ reminders: { list: vi.fn() } }),
}))

import {
  DEFAULT_TYPES, DETAIL_ONLY_TYPES, NOC_PRESET, STAT_PRESET, WIDGET_CATALOG,
} from '../components/mydash/myDashModel.js'
import { WIDGETS } from '../components/mydash/widgets.jsx'
import { remindersSummary } from '../components/mydash/remindersWidget.jsx'

const NOW = '2026-12-11T07:30:00Z'
const it_ = (id, extra) => ({ id, title: `R${id}`, status: 'ACTIVE', due_date: null, due_time: null, due_at: null, ...extra })

describe('Hatırlatmalarım kutusu — katalog', () => {
  it('katalogda reminders.read ile, sayfa reminders', () => {
    const e = WIDGET_CATALOG.find((w) => w.type === 'my_reminders')
    expect(e).toBeTruthy()
    expect(e.tab).toBe('reminders')
    expect(e.perm).toBe('reminders.read')
    expect(WIDGETS.my_reminders?.Component).toBeTypeOf('function')
  })

  it('varsayılan düzende ve hazır düzenlerde yok; TV\'de liste', () => {
    expect(DEFAULT_TYPES).not.toContain('my_reminders')
    const presetTypes = (p) => (Array.isArray(p) ? p.map((x) => (typeof x === 'string' ? x : x.type)) : [])
    expect(presetTypes(NOC_PRESET)).not.toContain('my_reminders')
    expect(presetTypes(STAT_PRESET)).not.toContain('my_reminders')
    expect(DETAIL_ONLY_TYPES).toContain('my_reminders')
  })
})

describe('Hatırlatmalarım kutusu — özet', () => {
  it('okunamayan veri bilinmiyor', () => {
    expect(remindersSummary(null).known).toBe(false)
    expect(remindersSummary({ items: 'x' }).known).toBe(false)
  })

  it('geciken + bugün + 7 gün; tamamlanan ve tarihsiz sayılmaz; en yakın önce', () => {
    const s = remindersSummary({ server_now: NOW, items: [
      it_(1, { due_date: '2026-12-15' }),
      it_(2, { due_date: '2026-12-09' }),
      it_(3, { due_date: '2026-12-11' }),
      it_(4, {}),
      it_(5, { due_date: '2026-12-01', status: 'DONE' }),
      it_(6, { due_date: '2027-03-01' }),
    ] })
    expect(s.known).toBe(true)
    expect(s.overdue).toBe(1)
    expect(s.today).toBe(1)
    expect(s.soon).toBe(1)
    expect(s.rows.map((r) => r.id)).toEqual([2, 3, 1])
  })

  it('sınır aşan satırlar "+N" olarak sayılır', () => {
    const items = Array.from({ length: 8 }, (_, i) => it_(i + 1, { due_date: '2026-12-11' }))
    const s = remindersSummary({ server_now: NOW, items }, 5)
    expect(s.rows).toHaveLength(5)
    expect(s.more).toBe(3)
  })

  it('tarihsiz kayıt bugün bitmeden gecikmiş sayılmaz', () => {
    const s = remindersSummary({ server_now: NOW, items: [it_(1, { due_date: '2026-12-11', due_at: '2026-12-11T06:00:00' })] })
    expect(s.overdue).toBe(0)
    expect(s.today).toBe(1)
  })
})
