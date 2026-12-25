import { describe, it, expect, beforeEach } from 'vitest'
import {
  EMPTY_FILTERS, normalizeFilters, readUrlFilters, filtersToUrlParams, filtersFromUrlParams, toApiParams,
  sameFilters, activeFilterCount, filterChips, splitTypes, legacyAuditViews, writeUrlFilters,
  LEGACY_SAVED_VIEWS_KEY, OLDEST_SAVED_VIEWS_KEY,
} from '../components/admin/audit/auditFilters.js'

/**
 * Denetim Logu süzgeç modeli (`auditFilters.js`) — 2026-12-25 test boşluğu incelemesine kadar birim testi yoktu.
 * Hazır pencerenin İSTEK ANINDA çözülmesi sabit bir "şimdi" ile sınanır (saat bombası yok).
 */
const NOW = Date.parse('2026-06-15T12:00:00Z')

describe('auditFilters — normalizeFilters', () => {
  it('bilinmeyen pencere / sonuç temizlenir; olay türleri tekrarsız', () => {
    const f = normalizeFilters({ range: '90d', outcome: 'WEIRD', eventType: 'LOGIN, LOGIN ,LOGOUT,', anomalyOnly: 'true' })
    expect(f.range).toBe('')
    expect(f.outcome).toBe('')
    expect(f.eventType).toBe('LOGIN,LOGOUT')
    expect(f.anomalyOnly).toBe(true)
  })

  it('eski bağlantı: a_range yok ama since/until var → özel aralık; hazır pencerede mutlak sınırlar atılır', () => {
    expect(normalizeFilters({ since: '2026-06-01T00:00:00' })).toMatchObject({ range: 'custom', since: '2026-06-01T00:00:00' })
    expect(normalizeFilters({ range: '24h', since: '2026-06-01T00:00:00', until: 'x' })).toMatchObject({ range: '24h', since: '', until: '' })
  })

  it('boş / bozuk giriş güvenli boş süzgeç', () => {
    expect(normalizeFilters(null)).toEqual(EMPTY_FILTERS)
    expect(normalizeFilters('x')).toEqual(EMPTY_FILTERS)
  })
})

describe('auditFilters — adres eşlemesi', () => {
  it('readUrlFilters yalnız a_ önekli anahtarları okur', () => {
    const f = readUrlFilters('?a_actor=ayse&a_range=7d&actor=baska&a_anomalyOnly=1&tab=system')
    expect(f).toMatchObject({ actor: 'ayse', range: '7d', anomalyOnly: true })
  })

  it('filtersToUrlParams → filtersFromUrlParams gidiş-dönüşü aynı süzgeci verir; boşlar yazılmaz', () => {
    const f = normalizeFilters({ actor: 'ayse', outcome: 'BLOCKED', range: 'custom', since: '2026-06-01T00:00:00', anomalyOnly: true })
    const params = filtersToUrlParams(f)
    expect(params).toEqual({
      a_actor: 'ayse', a_outcome: 'BLOCKED', a_range: 'custom', a_since: '2026-06-01T00:00:00', a_anomalyOnly: '1',
    })
    expect(sameFilters(filtersFromUrlParams(params), f)).toBe(true)
  })

  it('writeUrlFilters diğer parametrelere dokunmaz, boşları siler, geçmişe kayıt eklemez', () => {
    window.history.replaceState(null, '', '/?tab=system&a_ip=1.2.3.4&keep=1')
    const before = window.history.length
    writeUrlFilters({ ...EMPTY_FILTERS, actor: 'ali' })
    const p = new URLSearchParams(window.location.search)
    expect(p.get('tab')).toBe('system')
    expect(p.get('keep')).toBe('1')
    expect(p.get('a_actor')).toBe('ali')
    expect(p.has('a_ip')).toBe(false)
    expect(window.history.length).toBe(before)
  })
})

describe('auditFilters — sunucu parametreleri (sabit saat)', () => {
  it('hazır pencere istek anında göreli çözülür (UTC, ek yok)', () => {
    const p = toApiParams(normalizeFilters({ range: '24h' }), NOW)
    expect(p.since).toBe('2026-06-14T12:00:00')
    expect(p.until).toBe('')
    expect(toApiParams(normalizeFilters({ range: '1h' }), NOW).since).toBe('2026-06-15T11:00:00')
  })

  it('özel aralık olduğu gibi gider; metin alanları kırpılır', () => {
    const p = toApiParams(normalizeFilters({ range: 'custom', since: 'A', until: 'B', actor: '  ali ', ip: ' 1.2.3.4 ' }), NOW)
    expect(p).toMatchObject({ since: 'A', until: 'B', actor: 'ali', ip: '1.2.3.4' })
  })

  it('pencere yoksa zaman sınırı gönderilmez', () => {
    expect(toApiParams(normalizeFilters({ actor: 'x' }), NOW)).toMatchObject({ since: '', until: '' })
  })
})

describe('auditFilters — sayım ve çipler', () => {
  const labels = {
    t: (k, ...a) => `${k}(${a.join('|')})`,
    eventLabel: (e) => `ev:${e}`,
    outcomeLabel: (o) => `oc:${o}`,
    fmtTime: (s) => `tm:${s}`,
  }

  it('kaynak türü + kimliği TEK grup sayılır', () => {
    const f = normalizeFilters({ q: 'x', resourceType: 'USER', resourceId: '7', range: '7d', anomalyOnly: true })
    expect(activeFilterCount(f)).toBe(4)
    expect(activeFilterCount(EMPTY_FILTERS)).toBe(0)
  })

  it('her çipin clear\'ı yalnız kendi alanını temizler', () => {
    const f = normalizeFilters({ eventType: 'LOGIN,LOGOUT', actor: 'ali', range: 'custom', since: 'S' })
    const chips = filterChips(f, labels)
    expect(chips.map((c) => c.key)).toEqual(['eventType', 'actor', 'range'])
    expect(chips[0].label).toBe('audit.chip.events(ev:LOGIN|1)')
    expect(chips[2].label).toBe('audit.chip.range(audit.chip.custom(tm:S|…))')
    const cleared = chips.find((c) => c.key === 'range').clear(f)
    expect(cleared).toMatchObject({ range: '', since: '', until: '', actor: 'ali', eventType: 'LOGIN,LOGOUT' })
  })

  it('splitTypes boş ve tekrarı atar', () => {
    expect(splitTypes(' A,,B,A ')).toEqual(['A', 'B'])
    expect(splitTypes(null)).toEqual([])
  })
})

describe('auditFilters — eski kayıtlı görünümler', () => {
  beforeEach(() => { localStorage.clear() })

  it('iki eski anahtar birleşir, aynı ad (Türkçe büyük/küçük harf duyarsız) bir kez, yenisi kazanır; bozuk kayıt atlanır', () => {
    localStorage.setItem(LEGACY_SAVED_VIEWS_KEY, JSON.stringify([
      { name: 'İzin değişiklikleri', filters: { eventType: 'PERMISSION_UPDATE' } },
      { name: '', filters: {} },
    ]))
    localStorage.setItem(OLDEST_SAVED_VIEWS_KEY, JSON.stringify([
      { name: 'izin değişiklikleri', filters: { eventType: 'USER_UPDATE' } },
      { name: 'Başarısız girişler', filters: { eventType: 'LOGIN_FAILED' } },
    ]))
    const views = legacyAuditViews()
    expect(views).toEqual([
      { name: 'İzin değişiklikleri', params: { a_eventType: 'PERMISSION_UPDATE' } },
      { name: 'Başarısız girişler', params: { a_eventType: 'LOGIN_FAILED' } },
    ])
  })

  it('okunamayan depo boş liste', () => {
    localStorage.setItem(LEGACY_SAVED_VIEWS_KEY, '{bozuk')
    expect(legacyAuditViews()).toEqual([])
  })
})
