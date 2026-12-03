import { describe, it, expect } from 'vitest'
import { render, screen, fireEvent, waitFor } from './test-utils.jsx'
import { TR } from '../i18n/tr.js'
import { EN } from '../i18n/en.js'
import { explainLines, maintenanceLine, AVAILABILITY_EXPLAIN_KEYS, SURFACE_WINDOW } from '../utils/availabilityExplain.js'
import AvailabilityHint, { AvailabilityExplain } from '../components/ui/AvailabilityHint.jsx'

// R1 (2026-12-03): "Bu oran nasıl hesaplandı?" — erişilebilirlik sayısının yanındaki açıklamanın TEK katalogu ve TEK
// bileşeni. Yüzeye özgü olan yalnız dönem / kaynak satırı; bakım satırı sunucu işaretini izler (alan yok = düşülmüyor).

describe('availabilityExplain — tek katalog', () => {
  it('satır sırası sabit: formül, dönem, kaynak, hata tanımı, sayılmayanlar, bakım, hedef, fark notu', () => {
    const keys = explainLines({ surface: 'card', type: 'http', days: 30, maintenanceExcluded: true, maintHours: 4, target: 99.9 })
      .map((l) => l.key)
    expect(keys).toEqual(['avail.how.formula', 'avail.how.win.card', 'avail.how.src.raw', 'avail.how.fail.default',
      'avail.how.excluded', 'avail.how.maint.onHours', 'avail.how.target', 'avail.how.diff'])
  })

  it('bakım satırı: işaret yok / false → "düşülmüyor"; true → "düşüldü" (saat bilinirse saatli); Durum İzleme her zaman dışlar', () => {
    expect(maintenanceLine({ maintenanceExcluded: undefined }).key).toBe('avail.how.maint.off')
    expect(maintenanceLine({ maintenanceExcluded: false }).key).toBe('avail.how.maint.off')
    expect(maintenanceLine({ maintenanceExcluded: true }).key).toBe('avail.how.maint.on')
    expect(maintenanceLine({ maintenanceExcluded: true, maintHours: 0 }).key).toBe('avail.how.maint.on')
    expect(maintenanceLine({ maintenanceExcluded: true, maintHours: 'x' }).key).toBe('avail.how.maint.on')
    expect(maintenanceLine({ maintenanceExcluded: true, maintHours: 3 })).toEqual({ key: 'avail.how.maint.onHours', params: [3] })
    expect(maintenanceLine({ type: 'uptime', maintenanceExcluded: false }).key).toBe('avail.how.maint.uptime')
    // Durum İzleme sayfası sertifika taramasından okur: kasıtlı fark söylenir
    expect(maintenanceLine({ surface: 'uptime', maintenanceExcluded: true }).key).toBe('avail.how.maint.cert')
  })

  it('türe özgü hata tanımı; bilinmeyen yüzey kart sayılır; hedef yoksa hedef satırı yok; Durum İzleme sayılmayanlar satırı yok', () => {
    expect(explainLines({ type: 'dns' }).map((l) => l.key)).toContain('avail.how.fail.dns')
    expect(explainLines({ type: 'ping' }).map((l) => l.key)).toContain('avail.how.fail.ping')
    expect(explainLines({ surface: 'nope' }).map((l) => l.key)).toContain(SURFACE_WINDOW.card)
    expect(explainLines({ target: null }).map((l) => l.key)).not.toContain('avail.how.target')
    expect(explainLines({ target: 'x' }).map((l) => l.key)).not.toContain('avail.how.target')
    const up = explainLines({ surface: 'uptime', days: 7 }).map((l) => l.key)
    expect(up).toContain('avail.how.src.cert')
    expect(up).toContain('avail.how.fail.uptime')
    expect(up).not.toContain('avail.how.excluded')
    // dönem satırının gün sayısı verilmezse 30
    expect(explainLines({ surface: 'stats' })[1]).toEqual({ key: 'avail.how.win.stats', params: [30] })
  })

  it('katalogdaki her anahtar TR ve EN sözlükte var ve boş değil', () => {
    for (const k of AVAILABILITY_EXPLAIN_KEYS) {
      expect(TR[k], k).toBeTruthy()
      expect(EN[k], k).toBeTruthy()
    }
    // explainLines'ın üretebildiği her anahtar katalogda
    const produced = new Set()
    for (const surface of [...Object.keys(SURFACE_WINDOW), 'x']) {
      for (const type of ['http', 'dns', 'dbquery', 'pagespeed', 'heartbeat', 'ping', 'uptime', null]) {
        for (const maintenanceExcluded of [true, false, undefined]) {
          for (const l of explainLines({ surface, type, maintenanceExcluded, maintHours: 2, target: 99.9 })) produced.add(l.key)
        }
      }
    }
    for (const k of produced) expect(AVAILABILITY_EXPLAIN_KEYS, k).toContain(k)
  })
})

describe('AvailabilityHint — tek bileşen', () => {
  it('blok açıklama: başlık + satırlar, parametreler yerleşik (ham {0} yok)', () => {
    const { container } = render(<AvailabilityExplain surface="stats" days={30} target={99.9} maintenanceExcluded maintHours={5} />)
    const el = container.querySelector('[data-slot="availability-explain"]')
    expect(el).not.toBeNull()
    expect(el.querySelectorAll('li').length).toBe(8)
    expect(el.textContent).not.toMatch(/\{\d\}/)
    expect(el.querySelector('[data-key="avail.how.maint.onHours"]').textContent).toMatch(/5/)
  })

  it('düğmeye basınca (dokunmatikte de) açıklama açılır; erişilebilir adı var', async () => {
    render(<AvailabilityHint surface="card" days={30} maintenanceExcluded={false} />)
    const btn = screen.getByRole('button', { name: EN['avail.how.trigger'] })
    fireEvent.click(btn)
    await waitFor(() => expect(document.querySelector('[data-slot="availability-explain"]')).not.toBeNull())
    expect(document.querySelector('[data-key="avail.how.maint.off"]')).not.toBeNull()
  })
})
