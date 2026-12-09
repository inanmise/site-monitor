import { describe, it, expect, vi } from 'vitest'
import { render, screen, fireEvent, waitFor, within } from './test-utils.jsx'
import { EN } from '../i18n/en.js'
import { historyDays, addDays, historyKeyStep, HISTORY_TONE_CLASS, HISTORY_TONES } from '../components/statuspage/statusPageModel.js'
import { ServiceHistoryStrip, ServiceDetailDialog, serviceIncidents, dayText } from '../components/statuspage/ServiceHistory.jsx'

// R1 (§2, 2026-12-03): Durum Sayfası 90 günlük şerit — gün tonu sunucunun KESİN tonundan ("veri yok" gri, asla yeşil),
// bakım saati işareti, kesinti alarmı adedi (okunamadıysa "bilinmiyor", 0 DEĞİL), tek slider denetimi (klavye + dokunuş),
// hizmet ayrıntısı (7 / 30 / 90, olaylar okuma kuralıyla süzülmüş, izleme listesi yalnız görülebilen takımda).

const HIST = {
  from: '2026-11-30', to: '2026-12-02',
  days: [null, 99.95, 98.5],
  tones: 'nob',
  maint_hours: { 1: 2 },
  alarms: { 2: 3 },
  uptime_30d: 99.1, uptime_90d: 99.25, maint_hours_90d: 2,
}

const SVC = { key: '6|ödeme', name: 'Ödeme Geçidi', team_id: 6, team_name: 'Ödeme Sistemleri', uptime_7d: 99.5,
  monitors_visible: true, monitors: [{ name: 'odeme-api', type: 'http', status: 'down' }], history: HIST }

describe('90 günlük şerit — model', () => {
  it('gün listesi: tarih, sunucu tonu, bakım saati, alarm; yüzde yoksa ton "none" (yeşil değil)', () => {
    const d = historyDays(HIST)
    expect(d.map((x) => x.date)).toEqual(['2026-11-30', '2026-12-01', '2026-12-02'])
    expect(d.map((x) => x.tone)).toEqual(['none', 'ok', 'bad'])
    expect(d.map((x) => x.maintHours)).toEqual([0, 2, 0])
    expect(d.map((x) => x.alarms)).toEqual([0, 0, 3])
    // yüzde var ama ton harfi eksik / bilinmiyor → "none" (yeşil iddiası yalnız sunucunun tonuyla)
    expect(historyDays({ ...HIST, tones: 'o?' }).map((x) => x.tone)).toEqual(['none', 'none', 'none'])
    // alarmlar okunamadı → null (bilinmiyor), 0 değil
    expect(historyDays({ ...HIST, alarms: null }).every((x) => x.alarms === null)).toBe(true)
    expect(historyDays(null)).toEqual([])
    expect(historyDays({ days: [1] })).toEqual([])
  })

  it('tarih aritmetiği UTC (yıl geçişi, bozuk girdi null); klavye adımları sınırlı', () => {
    expect(addDays('2026-12-31', 1)).toBe('2027-01-01')
    expect(addDays('2026-03-01', -1)).toBe('2026-02-28')
    expect(addDays('bozuk', 1)).toBeNull()
    expect(historyKeyStep('ArrowLeft', null, 90)).toBe(88)
    expect(historyKeyStep('ArrowRight', 89, 90)).toBe(89)
    expect(historyKeyStep('Home', 50, 90)).toBe(0)
    expect(historyKeyStep('End', 0, 90)).toBe(89)
    expect(historyKeyStep('PageDown', 3, 90)).toBe(0)
    expect(historyKeyStep('PageUp', 85, 90)).toBe(89)
    expect(historyKeyStep('a', 3, 90)).toBeNull()
    expect(historyKeyStep('Home', 3, 0)).toBeNull()
  })

  it('"veri yok" tonu durum rengi değil (gri); her ton için sınıf var', () => {
    expect(HISTORY_TONE_CLASS.none).not.toMatch(/success|destructive|amber/)
    for (const tone of HISTORY_TONES) expect(HISTORY_TONE_CLASS[tone]).toBeTruthy()
  })

  it('gün metni: yüzde, bakım, alarm; alarm okunamadıysa "bilinmiyor"', () => {
    const t = (k, ...p) => `${k}[${p.join(',')}]`
    const d = historyDays(HIST)
    expect(dayText(t, d[0], { locale: 'en', todayDate: 'x', alarmsKnown: true })).toMatch(/^sp\.hist\.dayNoData/)
    expect(dayText(t, d[1], { locale: 'en', todayDate: 'x', alarmsKnown: true })).toContain('sp.hist.dayMaint[2]')
    expect(dayText(t, d[2], { locale: 'en', todayDate: '2026-12-02', alarmsKnown: true })).toContain('sp.hist.dayAlarms[3]')
    expect(dayText(t, d[2], { locale: 'en', todayDate: 'x', alarmsKnown: false })).toContain('sp.hist.dayAlarmsUnknown')
    expect(dayText(t, d[1], { locale: 'en', todayDate: 'x', alarmsKnown: true })).toContain('sp.hist.dayAlarmsNone')
  })

  it('hizmetin olayları: yalnız aynı takım, adı eşleşen önce, en çok 5', () => {
    const inc = { active: [{ id: 1, team_id: 6, title: 'A', services: ['başka'] }, { id: 2, team_id: 7, title: 'B' }],
      resolved: [{ id: 3, team_id: 6, title: 'C', services: ['ÖDEME GEÇİDİ'] }] }
    expect(serviceIncidents(SVC, inc).map((i) => i.id)).toEqual([3, 1])
    expect(serviceIncidents(SVC, null)).toEqual([])
  })
})

describe('90 günlük şerit — bileşen', () => {
  it('kutucuklar sunucu tonunda; seçilmeden özet, klavyeyle gün seçilir ve metin yazılır', () => {
    const onDetails = vi.fn()
    const { container } = render(<ServiceHistoryStrip s={SVC} label="Ödeme Geçidi" uptime={{ sla_target: 99.9, maintenance_excluded: true }}
      nowMs={Date.parse('2026-12-02T09:00:00Z')} onDetails={onDetails} />)
    const tiles = [...container.querySelectorAll('[data-slot="sp-hist-day"]')]
    expect(tiles.map((x) => x.getAttribute('data-tone'))).toEqual(['none', 'ok', 'bad'])
    expect(tiles[1].getAttribute('data-maint')).toBe('true')
    const readout = container.querySelector('[data-slot="sp-hist-readout"]')
    expect(readout.textContent).toContain('99.25')
    const slider = screen.getByRole('slider')
    expect(slider.getAttribute('aria-valuemax')).toBe('2')
    fireEvent.keyDown(slider, { key: 'End' })
    expect(readout.textContent).toMatch(/98\.5/)
    expect(readout.textContent).toContain('3 outage alarms')
    expect(readout.textContent).toContain(EN['sp.hist.today'])
    expect(tiles[2].getAttribute('data-selected')).toBe('true')
    fireEvent.keyDown(slider, { key: 'Home' })
    expect(readout.textContent).toContain('no data')
    expect(readout.textContent).toContain(EN['sp.hist.dayAlarmsNone'])
    expect(tiles[0].getAttribute('data-selected')).toBe('true')
    expect(document.body.textContent).not.toMatch(/\{\d\}/)
    fireEvent.click(container.querySelector('[data-slot="sp-hist-details"]'))
    expect(onDetails).toHaveBeenCalledTimes(1)
    // açıklama düğmesi şeridin yanında
    expect(container.querySelector('[data-slot="availability-hint"]')).not.toBeNull()
  })

  it('geçmiş alanı yoksa (eski sunucu) şerit çizilmez', () => {
    const { container } = render(<ServiceHistoryStrip s={{ ...SVC, history: undefined }} label="x" uptime={{}} onDetails={() => {}} />)
    expect(container.querySelector('[data-slot="sp-hist"]')).toBeNull()
  })

  it('ayrıntı: 7 / 30 / 90 oran + bakım; olaylar takımın; izleme listesi yalnız görülebilen takımda', async () => {
    const inc = { active: [{ id: 5, team_id: 6, title: 'Ödeme onaylarında gecikme', severity: 'HIGH', started_at: '2026-12-01T10:00:00' }] }
    const { rerender } = render(<ServiceDetailDialog open onOpenChange={() => {}} s={SVC} label="Ödeme Geçidi" uptime={{ sla_target: 99.9 }} incidents={inc} />)
    const dlg = await screen.findByRole('dialog')
    const stats = [...dlg.querySelectorAll('[data-slot="sp-detail-stat"]')].map((x) => x.textContent)
    expect(stats.join('|')).toMatch(/99\.5/)
    expect(stats.join('|')).toMatch(/99\.1/)
    expect(stats.join('|')).toMatch(/99\.25/)
    expect(within(dlg).getByText('Ödeme onaylarında gecikme')).toBeTruthy()
    expect(dlg.querySelector('[data-slot="sp-detail-monitors"]').textContent).toContain('odeme-api')
    rerender(<ServiceDetailDialog open onOpenChange={() => {}} s={{ ...SVC, monitors_visible: false, monitors: [] }} label="Ödeme Geçidi"
      uptime={{}} incidents={null} />)
    await waitFor(() => expect(document.querySelector('[data-slot="sp-detail-monitors-hidden"]')).not.toBeNull())
    expect(document.querySelector('[data-slot="sp-detail-noinc"]')).not.toBeNull()
  })
})
