import { describe, it, expect, vi } from 'vitest'
import { render, screen, fireEvent, within } from './test-utils.jsx'
import { expectTitleWraps, expectWraps } from './helpers/cardWrap.js'

const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '', formatDateSec: (s) => (s ? `exact:${s}` : ''), formatDateOnly: (s) => s ?? '',
  api: withApiFallback({ monitoring: { maintenance: { active: vi.fn(() => Promise.resolve({ success: true, data: { all: false, targets: [] } })) } } }),
}))

import HeartbeatMonitorCard from '../components/heartbeat/HeartbeatMonitorCard.jsx'

/**
 * Nabız izleme KARTI (12. tür, 2026-11-26) — durum notları, ilk sinyal bekleyişi, "Anahtar oluştur", ölçüler, sinyal şeridi.
 * Pasif tür: kartta "Şimdi kontrol et" yoktur. Uzun ad SARAR (kesilmez). Bilinmeyen oran "—" (asla yeşil %100 uydurulmaz).
 */
const ago = (ms) => new Date(Date.now() - ms).toISOString().slice(0, 19)
const ahead = (ms) => new Date(Date.now() + ms).toISOString().slice(0, 19)
const LONG = 'Ödeme mutabakat toplu işi — gün sonu dosyası (Kurumsal ve Bireysel Bankacılık Ödeme Altyapısı / Takım A)'
const BASE = {
  id: 7, name: 'Gece ERP yedeği', active: true, team_id: 1, team_name: 'Takım A', group_name: 'Altyapı', tags: 'prod',
  state: 'UP', has_key: true, key_hint: 'k3Qa', last_signal: 'SUCCESS', last_ping_at: ago(40 * 60_000),
  last_success_at: ago(40 * 60_000), next_expected_at: ahead(20 * 60_000), deadline_at: ahead(25 * 60_000),
  last_run_ms: 184_000, schedule_mode: 'INTERVAL', interval_seconds: 3600, grace_seconds: 300,
}
const card = (over = {}, props = {}) => render(<HeartbeatMonitorCard monitor={{ ...BASE, ...over }} onOpen={() => {}} {...props} />)
const slot = (c, s) => c.querySelector(`[data-slot="${s}"]`)

describe('HeartbeatMonitorCard — durum notları', () => {
  it('zamanında: sorun notu yok; ölçüler (son sinyal · sıradaki · son çalışma) ve beklenen zaman satırı', () => {
    const { container } = card()
    expect(slot(container, 'hbm-problem')).toBeNull()
    expect(slot(container, 'hbm-pending')).toBeNull()
    const metrics = [...container.querySelectorAll('[data-slot="hbm-metric"]')].map((e) => e.getAttribute('data-metric'))
    expect(metrics).toEqual(['last', 'next', 'run'])
    expect(slot(container, 'hbm-last-value').textContent).toMatch(/ago|önce/)
    expect(slot(container, 'hbm-metrics').textContent).toMatch(/Succeeded|Başarılı|Success/i)
    expect(slot(container, 'hbm-schedule').textContent).toMatch(/grace 5 min/)
  })

  it('GECİKTİ: kırmızı not, en geç saat ne zaman geçti + kaçırılan dönem sayısı', () => {
    const { container } = card({ state: 'LATE', deadline_at: ago(95 * 60_000), missed_periods: 2, last_success_late: true }, { status: 'down' })
    const note = slot(container, 'hbm-problem')
    expect(note).toHaveAttribute('data-state', 'LATE')
    expect(note.className).toContain('text-destructive')
    expect(note.textContent).toMatch(/Signal is late — the deadline passed/)
    expect(note.textContent).toContain('At least 2 expected signals missed')
  })

  it('BAŞARISIZ: çıkış kodu + iletinin ilk satırları (Zengin); Kompakt\'ta ileti yok', () => {
    const over = { state: 'FAILED', last_signal: 'FAIL', last_exit_code: 3, last_message: 'ORA-01555: snapshot too old' }
    const rich = card(over)
    const note = slot(rich.container, 'hbm-problem')
    expect(note).toHaveAttribute('data-state', 'FAILED')
    expect(note.textContent).toContain('The job reported a failure (exit code 3)')
    expect(note.textContent).toContain('ORA-01555')
    rich.unmount()
    const compact = card(over, { density: 'compact' })
    expect(slot(compact.container, 'hbm-problem').textContent).not.toContain('ORA-01555')
  })

  it('BAŞARISIZ kodsuz: genel metin; SÜRE AŞIMI başlama + en uzun süre; ÇALIŞIYOR nötr bilgi', () => {
    const a = card({ state: 'FAILED', last_exit_code: null })
    expect(slot(a.container, 'hbm-problem').textContent).toContain('The job reported a failure')
    expect(slot(a.container, 'hbm-problem').textContent).not.toContain('exit code')
    a.unmount()
    const b = card({ state: 'OVERRUN', last_start_at: ago(3 * 3_600_000), max_runtime_seconds: 7200 })
    expect(slot(b.container, 'hbm-problem').textContent).toMatch(/The job started .* and did not finish within 2 h/)
    b.unmount()
    const c = card({ state: 'RUNNING', last_start_at: ago(12 * 60_000) })
    const note = slot(c.container, 'hbm-problem')
    expect(note).toHaveAttribute('data-state', 'RUNNING')
    expect(note.className).toContain('text-muted-foreground')
    expect(note.className).not.toContain('text-destructive')
  })

  it('ANAHTAR YOK: uyarı tonu; yazabilen "Anahtar oluştur" görür — tıklaması detayı AÇMAZ, satırla çağrılır', () => {
    const onOpen = vi.fn()
    const onCreateKey = vi.fn()
    const { container } = card({ state: 'NO_KEY', has_key: false, last_ping_at: null, last_success_at: null }, { onOpen, onCreateKey, canEdit: true })
    const note = slot(container, 'hbm-problem')
    expect(note).toHaveAttribute('data-state', 'NO_KEY')
    expect(note.textContent).toContain('No key')
    // İlk sinyal bekleme metni ANAHTARSIZ kartta yok (iş zaten sinyal gönderemez — not bunu söyler)
    expect(slot(container, 'hbm-pending')).toBeNull()
    const btn = within(note).getByRole('button', { name: /Create key/ })
    fireEvent.click(btn)
    expect(onCreateKey).toHaveBeenCalledWith(expect.objectContaining({ id: 7 }))
    expect(onOpen).not.toHaveBeenCalled()
  })

  it('ANAHTAR YOK, yazamayan: düğme YOK (yalnız not)', () => {
    const { container } = card({ state: 'NO_KEY', has_key: false }, { canEdit: false, onCreateKey: vi.fn() })
    expect(slot(container, 'hbm-create-key')).toBeNull()
    expect(slot(container, 'hbm-problem')).not.toBeNull()
  })

  it('DURAKLATILMIŞ: sorun notu yok, sıradaki beklenen an "Paused", en geç saat yok', () => {
    const { container } = card({ active: false, state: 'PAUSED' })
    expect(slot(container, 'hbm-problem')).toBeNull()
    expect(slot(container, 'hbm-next-value').textContent).toBe('Paused')
    expect(slot(container, 'hbm-metric').parentElement.textContent).not.toMatch(/latest/)
  })
})

describe('HeartbeatMonitorCard — ilk sinyal, kompakt, şerit, ad', () => {
  it.each(['rich', 'compact'])('hiç sinyal gelmemiş kart boş kalmaz (%s): "Waiting for the first signal"; altta "No signal yet"', (density) => {
    const { container } = card({ state: 'WAITING', last_ping_at: null, last_success_at: null, last_signal: null, last_run_ms: null }, { density })
    expect(slot(container, 'hbm-pending').textContent).toContain('Waiting for the first signal')
    expect(slot(container, 'hbm-never').textContent).toBe('No signal yet')
    expect(container.querySelector('[data-slot="card-content"]').textContent.trim()).not.toBe('')
  })

  it('Kompakt: tek satır özet (son sinyal · sıradaki), ölçü kutuları ve şerit yok', () => {
    const { container } = card({}, { density: 'compact' })
    expect(slot(container, 'hbm-compact').textContent).toMatch(/Last signal .*next/)
    expect(slot(container, 'hbm-metrics')).toBeNull()
    expect(slot(container, 'hbm-strip')).toBeNull()
  })

  it('şerit: sinyalsiz saat gri, sorunlu kırmızı; oran bilinmiyorsa "—" (yeşil uydurulmaz)', () => {
    const buckets = Array.from({ length: 24 }, (_, h) => ({ t: `2026-11-25T${String(h).padStart(2, '0')}`, n: h === 2 || h === 9 ? 1 : 0, fail: h === 9 ? 1 : 0 }))
    const a = card({}, { spark: { buckets }, sla: { n: 0, up_pct: null } })
    const tones = [...a.container.querySelectorAll('[data-slot="hbm-strip-cell"]')].map((e) => e.getAttribute('data-tone'))
    expect(tones).toHaveLength(24)
    expect(tones.filter((x) => x === 'good')).toHaveLength(1)
    expect(tones.filter((x) => x === 'bad')).toHaveLength(1)
    expect(tones.filter((x) => x === 'none')).toHaveLength(22)
    const rate = slot(a.container, 'hbm-ontime')
    expect(rate).toHaveAttribute('data-known', 'false')
    expect(rate.textContent).toContain('—')
    a.unmount()
    const b = card({}, { spark: { buckets }, sla: { n: 30, fail: 1, up_pct: 96.7 } })
    expect(slot(b.container, 'hbm-ontime')).toHaveAttribute('data-known', 'true')
    expect(slot(b.container, 'hbm-ontime').textContent).toContain('29 of 30 signals on time')
  })

  it('trend okunmadıysa şerit "bilinmiyor" der (boş ızgara değil)', () => {
    const { container } = card({}, { spark: null })
    expect(slot(container, 'hbm-strip').textContent).toContain('Signals of the last 24 hours are unknown')
  })

  it('uzun ad ve beklenen zaman satırı SARAR (kesilmez)', () => {
    const { container } = card({ name: LONG })
    expectTitleWraps(container.querySelector('[data-monitor-open]'))
    expectWraps(slot(container, 'hbm-schedule').querySelector('span'), 'beklenen zaman')
    expect(container.querySelector('[data-monitor-open]').textContent).toContain(LONG)
  })

  it('pasif tür: kartta "Şimdi kontrol et" düğmesi yok', () => {
    card()
    expect(screen.queryByRole('button', { name: /Check now|Şimdi kontrol/i })).toBeNull()
  })
})
