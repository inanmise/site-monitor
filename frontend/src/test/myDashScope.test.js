import { describe, it, expect } from 'vitest'
import {
  SCOPE_MAX_TEAMS, addWidget, addableTypes, hasSameScope, normalizeLayout, normalizeScope, sameLayout, scopeAlerts, scopeKey,
  scopeLost, scopeOverview, scopeStatus, serverScopeState, setWidgetScope, successRateOf, teamCsv, toDoc, widgetScope,
} from '../components/mydash/myDashModel.js'
import { scopeChipsOf, scopeTeamOptions, scopeTypeOptions } from '../components/mydash/scopeLabels.js'

const ALL = () => true

/**
 * Panom kutu kapsamı (R3 öneri 9, 2026-12-10): kapsam biçimi (sunucu normalizeWidgetScope ile aynı sınırlar), aynı tür farklı
 * kapsamla birden çok kez, istemci süzgeçleri (İzleme Panosu / durum sayfası / alarm türleri) sayıları seçilen satırlardan
 * YENİDEN hesaplar, sunucu kapsamının durumu (uygulandı / erişim yok / eski sürüm yok saydı) ve kayıtta düşen kapsam.
 */
describe('kutu kapsamı — biçim', () => {
  it('normalizeScope: pozitif tekil takımlar (en çok 10), [a-z_] türler; boş → null', () => {
    expect(normalizeScope(null)).toBeNull()
    expect(normalizeScope({})).toBeNull()
    expect(normalizeScope({ team_ids: [], types: [] })).toBeNull()
    expect(normalizeScope({ team_ids: [3, '4', 3, -1, 0, 1.5, 'x'] })).toEqual({ team_ids: [3, 4] })
    expect(normalizeScope({ types: ['http', 'HTTP', 'http', 'ping'] })).toEqual({ types: ['http', 'ping'] })
    const many = Array.from({ length: 14 }, (_, i) => i + 1)
    expect(normalizeScope({ team_ids: many }).team_ids).toHaveLength(SCOPE_MAX_TEAMS)
  })
  it('scopeKey sıra bağımsız; teamCsv sıralı', () => {
    expect(scopeKey({ team_ids: [5, 2], types: ['ping', 'http'] })).toBe(scopeKey({ team_ids: [2, 5], types: ['http', 'ping'] }))
    expect(scopeKey(null)).toBe('')
    expect(teamCsv([5, 2, 5])).toBe('2,5')
    expect(teamCsv([])).toBeNull()
  })
  it('widgetScope yalnız türün desteklediği parçaları verir', () => {
    expect(widgetScope({ type: 'alert_trend', scope: { team_ids: [1], types: ['http'] } })).toEqual({ team_ids: [1] })
    expect(widgetScope({ type: 'monitor_health', scope: { types: ['http'] } })).toEqual({ types: ['http'] })
    expect(widgetScope({ type: 'oncall', scope: { team_ids: [1] } })).toBeNull()
  })
})

describe('kutu kapsamı — yerleşim', () => {
  it('aynı tür farklı kapsamla iki kez kalır; aynı kapsam ikinci kez düşer; kapsam belgeye yazılır', () => {
    const doc = { v: 1, widgets: [
      { id: 'a', type: 'alerts_open', size: 'md' },
      { id: 'b', type: 'alerts_open', size: 'md', scope: { team_ids: [3] } },
      { id: 'c', type: 'alerts_open', size: 'sm', scope: { team_ids: [3] } },
      { id: 'd', type: 'oncall', size: 'sm' }, { id: 'e', type: 'oncall', size: 'sm' },
    ] }
    const l = normalizeLayout(doc)
    expect(l.map((w) => w.id)).toEqual(['a', 'b', 'd'])
    expect(toDoc(l).widgets[1]).toEqual({ id: 'b', type: 'alerts_open', size: 'md', scope: { team_ids: [3] } })
  })
  it('addableTypes kapsamlı türü panoda olsa da sunar, diğerlerini bir kez', () => {
    const list = [{ id: 'a', type: 'alerts_open', size: 'md' }, { id: 'o', type: 'oncall', size: 'sm' }]
    const add = addableTypes(list, ALL)
    expect(add).toContain('alerts_open')
    expect(add).not.toContain('oncall')
  })
  it('addWidget kapsamla ikinci kopya; aynı kapsam reddedilir; setWidgetScope çakışmada değişmez', () => {
    const one = addWidget([], 'monitor_health')
    expect(addWidget(one, 'monitor_health')).toBe(one)
    const two = addWidget(one, 'monitor_health', { team_ids: [9] })
    expect(two).toHaveLength(2)
    expect(two[1]).toEqual({ id: 'monitor-health-2', type: 'monitor_health', size: 'md', scope: { team_ids: [9] } })
    expect(addWidget(two, 'monitor_health', { team_ids: [9] })).toBe(two)
    expect(hasSameScope(two, 'monitor_health', null)).toBe(true)
    // ilk kutuya da 9 verilirse ikinciyle çakışır
    expect(setWidgetScope(two, 'monitor-health', { team_ids: [9] })).toBe(two)
    const cleared = setWidgetScope(two, 'monitor-health-2', null)
    expect(cleared).toBe(two)   // kapsamsız ilk kutuyla çakışır
    const changed = setWidgetScope(two, 'monitor-health-2', { team_ids: [4] })
    expect(changed[1].scope).toEqual({ team_ids: [4] })
    expect(sameLayout(two, changed)).toBe(false)
  })
  it('scopeLost: eski sürüm kapsamı düşürdüyse true', () => {
    const sent = [{ id: 'b', type: 'alerts_open', size: 'md', scope: { team_ids: [3] } }]
    expect(scopeLost(sent, { v: 1, widgets: [{ id: 'b', type: 'alerts_open', size: 'md' }] })).toBe(true)
    expect(scopeLost(sent, toDoc(sent))).toBe(false)
    expect(scopeLost(sent, null)).toBe(false)
  })
})

const OV = {
  totals: { active: 4, down: 1, stale: 1, unknown: 0, checks_window: 100, failed_window: 4, success_rate_window: 96 },
  types: [{ type: 'http', active: 3 }, { type: 'ping', active: 1, checks_unavailable: true }],
  monitors: [
    { type: 'http', id: 1, team_id: 3, team_name: 'A', active: true, deleted: false, status: 'down', checks_window: 50, failed_window: 3, open_alerts: 1 },
    { type: 'http', id: 2, team_id: 3, team_name: 'A', active: true, deleted: false, status: 'up', checks_window: 10, failed_window: 0 },
    { type: 'http', id: 3, team_id: 4, team_name: 'B', active: true, deleted: false, status: 'stale', checks_window: 20, failed_window: 1 },
    { type: 'ping', id: 4, team_id: null, active: true, deleted: false, status: 'up', checks_window: 20, failed_window: 0 },
    { type: 'http', id: 5, team_id: 3, active: false, deleted: false, status: 'paused' },
  ],
}

describe('kutu kapsamı — istemci süzgeçleri', () => {
  it('scopeOverview takım: yalnız o takımın satırları, sayılar yeniden; takımsız satır yok', () => {
    const o = scopeOverview(OV, { team_ids: [3] })
    expect(o.monitors.map((r) => r.id)).toEqual([1, 2, 5])
    expect(o.totals).toMatchObject({ total: 3, active: 2, paused: 1, down: 1, stale: 0, checks_window: 60, failed_window: 3, open_alerts: 1 })
    expect(o.totals.success_rate_window).toBe(95)
    expect(o.types.map((x) => x.type)).toEqual(['http'])
    expect(o.scopeEmpty).toBe(false)
  })
  it('scopeOverview tür: seçilen türün okuma hatası işareti taşınır; kapsam yoksa aynı nesne', () => {
    const o = scopeOverview(OV, { types: ['ping'] })
    expect(o.totals.checks_unavailable).toBe(true)
    expect(o.types[0]).toMatchObject({ type: 'ping', active: 1, checks_unavailable: true })
    expect(scopeOverview(OV, null)).toBe(OV)
    expect(scopeOverview(OV, { team_ids: [99] }).scopeEmpty).toBe(true)
  })
  it('successRateOf sunucu kuralı: hata varken 100 değil, ölçüm yoksa null', () => {
    expect(successRateOf(0, 0)).toBeNull()
    expect(successRateOf(10000, 1)).toBe(99.9)
    expect(successRateOf(10, 0)).toBe(100)
  })
  it('scopeStatus: takım ve tür (hizmetin türlerinden biri)', () => {
    const sp = { services: [{ key: 'a', team_id: 3, types: ['http'] }, { key: 'b', team_id: 4, types: ['ping'] }, { key: 'c', team_id: null, types: ['http'] }] }
    expect(scopeStatus(sp, { team_ids: [3] }).services.map((s) => s.key)).toEqual(['a'])
    expect(scopeStatus(sp, { types: ['http'] }).services.map((s) => s.key)).toEqual(['a', 'c'])
    expect(scopeStatus(sp, { team_ids: [7] }).scopeEmpty).toBe(true)
  })
  it('scopeAlerts: tür süzgeci sekmeleri ve toplamı yeniden kurar, en ağır en eski düşer', () => {
    const d = { total: 5, oldest_severe_at: '2026-01-01', tabs: { http: { count: 3, oldest_open_at: '2026-02-01' }, cert: { count: 2, oldest_open_at: '2026-01-05' } } }
    const s = scopeAlerts(d, { types: ['http'] })
    expect(s.total).toBe(3)
    expect(Object.keys(s.tabs)).toEqual(['http'])
    expect(s.oldest_open_at).toBe('2026-02-01')
    expect(s.oldest_severe_at).toBeUndefined()
    expect(scopeAlerts(d, { team_ids: [1] })).toBe(d)
  })
  it('serverScopeState: uygulandı / erişim yok / eski sürüm yok saydı', () => {
    const sc = { team_ids: [3] }
    expect(serverScopeState(null, {})).toEqual({ state: 'none', dropped: 0 })
    expect(serverScopeState(sc, { scope_teams: [3], scope_dropped: 1 })).toEqual({ state: 'ok', dropped: 1 })
    expect(serverScopeState(sc, { scope_teams: [], scope_dropped: 1 }).state).toBe('noAccess')
    expect(serverScopeState(sc, { total: 4 }).state).toBe('ignored')
    expect(serverScopeState(sc, { visible: false }).state).toBe('none')
  })
})

describe('kutu kapsamı — ekran adları', () => {
  const t = (k) => k
  it('çipler takım adıyla; ad yoksa "adı okunamayan", okunurken "yükleniyor" — çıplak kimlik yok', () => {
    const names = new Map([[3, 'Dijital Kanallar Mobil Bankacılık Ekibi']])
    const chips = scopeChipsOf({ team_ids: [3, 8], types: ['http'] }, { t, teamNames: names, teamsState: 'ok' })
    expect(chips.map((c) => c.label)).toEqual(['Dijital Kanallar Mobil Bankacılık Ekibi', 'mydash.wscope.teamUnnamed', 'nav.http'])
    expect(scopeChipsOf({ team_ids: [8] }, { t, teamNames: new Map(), teamsState: 'loading' })[0].label).toBe('mydash.wscope.teamLoading')
  })
  it('seçenekler: kurum geneli → etkin takımlar; kapsamlı kullanıcı → görüş + paylaşım', () => {
    const dir = [{ id: 1, name: 'Zeta', active: true }, { id: 2, name: 'Alfa', active: true }, { id: 3, name: 'Pasif', active: false }]
    expect(scopeTeamOptions(dir, null, true).map((o) => o.value)).toEqual([2, 1])
    expect(scopeTeamOptions(dir, { view_team_ids: [1], access_grants: [{ team_id: 3 }] }, false).map((o) => o.value)).toEqual([3, 1])
    expect(scopeTypeOptions('alerts_open')[0]).toBe('cert')
    expect(scopeTypeOptions('monitor_health')).not.toContain('cert')
  })
})
