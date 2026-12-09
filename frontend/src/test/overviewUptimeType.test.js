import { describe, it, expect } from 'vitest'
import { overviewRowTarget, TYPE_META } from '../components/monitoring/overviewMeta.js'
import { TR } from '../i18n/tr.js'
import { EN } from '../i18n/en.js'

// R1 (§6, 2026-12-03): Durum İzleme (envanter erişilebilirliği) İzleme Panosu'nda ayrı tür — satır Durum İzleme sayfasında
// kartı açar (kimlik = envanter kaydı), türün etiketi menüdekiyle aynı.
describe('İzleme Panosu — Durum İzleme türü', () => {
  it('tür meta verisi: ikon + menü etiketi + sekme', () => {
    expect(TYPE_META.uptime.tab).toBe('uptime')
    expect(TR[TYPE_META.uptime.labelKey]).toBeTruthy()
    expect(EN[TYPE_META.uptime.labelKey]).toBeTruthy()
    // son tür: sunucu `types[]` içinde de en sona ekler
    expect(Object.keys(TYPE_META).at(-1)).toBe('uptime')
  })

  it('satır hedefi: kimlik varsa Durum İzleme kartı; envanteri pasif satır yine envantere; diğer türler değişmedi', () => {
    expect(overviewRowTarget({ type: 'uptime', id: 42, target: 'a.example' }))
      .toEqual({ tab: 'uptime', params: { monitor: 42 }, inventory: false })
    expect(overviewRowTarget({ type: 'uptime', target: 'a.example' }).params).toEqual({ q: 'a.example' })
    expect(overviewRowTarget({ type: 'http', id: 3, target: 'https://x' })).toEqual({ tab: 'http', params: { q: 'https://x' }, inventory: false })
    expect(overviewRowTarget({ type: 'port', inventory_inactive: true, target: 'h' }).tab).toBe('domains')
  })
})
