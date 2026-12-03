import { describe, it, expect, beforeEach } from 'vitest'
import {
  defaultViewOf, setDefaultView, upsertView, renameView, viewLink, urlDefaultViewParams, URL_VIEW_TABS, searchHasOnlyTab,
  searchIsCleanFor, mergeLegacyViews, isViewsMigrated, markViewsMigrated, resolveDeviceLanding, MAX_VIEWS_PER_LIST,
  LOCAL_PREF_KEYS,
} from '../hooks/userPrefsModel.js'
import {
  parseDesktopPref, quietDefers, levelPasses, pickNotifications, titlePrefix, getNotifyPrefs, setTitlePref, setDesktopPref,
  readShown, addShown, SHOWN_MAX, publishInboxUnread, getInboxUnread, anyTabRecentlyVisible, markTabVisible, VISIBLE_FRESH_MS,
} from '../utils/notifyPrefs.js'
import { PERSONAL_PREFIXES, clearPersonalStorage } from '../utils/personalStorage.js'

/** D2 (2026-12-03): kişiselleştirme ve mobil — saf model kuralları. */

beforeEach(() => { localStorage.clear() })

describe('varsayılan görünüm', () => {
  const sv = { http: [{ name: 'A', params: { q: 'x' } }, { name: 'B', params: { stat: 'down' } }] }

  it('setDefaultView liste başına tek varsayılan; null kaldırır; listede olmayan ad belgeyi değiştirmez', () => {
    const a = setDefaultView(sv, 'http', 'B')
    expect(defaultViewOf(a, 'http')).toEqual({ name: 'B', params: { stat: 'down' }, default: true })
    const b = setDefaultView(a, 'http', 'A')
    expect(b.http.filter((v) => v.default).map((v) => v.name)).toEqual(['A'])
    const c = setDefaultView(b, 'http', null)
    expect(defaultViewOf(c, 'http')).toBeNull()
    expect(c.http.every((v) => !('default' in v))).toBe(true)
    expect(setDefaultView(sv, 'http', 'YOK')).toBe(sv)
  })

  it('kaydetme (aynı ad) ve yeniden adlandırma varsayılan işaretini korur', () => {
    const d = setDefaultView(sv, 'http', 'A')
    const up = upsertView(d, 'http', 'A', { q: 'yeni' }).savedViews
    expect(defaultViewOf(up, 'http')).toEqual({ name: 'A', params: { q: 'yeni' }, default: true })
    const rn = renameView(up, 'http', 'A', 'A2').savedViews
    expect(defaultViewOf(rn, 'http')?.name).toBe('A2')
  })

  it('urlDefaultViewParams yalnız adres-tabanlı sekmeler için; boş parametreli varsayılan yok sayılır', () => {
    const d = { http: [{ name: 'A', params: { q: 'x' }, default: true }], all: [{ name: 'C', params: { c_win: '90' }, default: true }] }
    expect(urlDefaultViewParams(d, 'http')).toEqual({ q: 'x' })
    expect(urlDefaultViewParams(d, 'all')).toBeNull()          // durum-tabanlı: bileşen uygular
    expect(urlDefaultViewParams({ http: [{ name: 'A', params: {}, default: true }] }, 'http')).toBeNull()
    expect(URL_VIEW_TABS).toContain('heartbeat')
    expect(URL_VIEW_TABS).not.toContain('domains')
  })
})

describe('bağlantı ve temiz adres', () => {
  it('viewLink: sekme + ek + parametreler; linkKeys / önek verilince yalnız onlar', () => {
    expect(viewLink('http', { q: 'a b', stat: 'down' }, { origin: 'https://x', path: '/' })).toBe('https://x/?tab=http&q=a+b&stat=down')
    expect(viewLink('admin', { g_q: 'ali', cols: 'a' }, { extra: { g_tab: 'users' }, linkKeys: ['g_q'] })).toBe('/?tab=admin&g_tab=users&g_q=ali')
    expect(viewLink('all', { c_win: '90', c_cols: 'x', domain: 'y' }, { linkKeys: ['c_win'] })).toBe('/?tab=all&c_win=90')
    expect(viewLink('system', { a_outcome: 'BLOCKED', tab: 'x' }, { linkPrefix: 'a_' })).toBe('/?tab=system&a_outcome=BLOCKED')
  })

  it('searchHasOnlyTab / searchIsCleanFor', () => {
    expect(searchHasOnlyTab('?tab=http')).toBe(true)
    expect(searchHasOnlyTab('?tab=http&session=expired')).toBe(true)
    expect(searchHasOnlyTab('?tab=http&monitor=4')).toBe(false)
    expect(searchIsCleanFor('?tab=all&domain=x', { keys: ['domain'], prefix: 'c_' })).toBe(false)
    expect(searchIsCleanFor('?tab=all&c_win=7', { keys: ['domain'], prefix: 'c_' })).toBe(false)
    expect(searchIsCleanFor('?tab=all&open=1', { keys: ['domain'], prefix: 'c_' })).toBe(true)
    // anahtar / önek verilmezse temkinli: temiz sayılmaz (varsayılan uygulanmaz)
    expect(searchIsCleanFor('?tab=all', {})).toBe(false)
  })
})

describe('eski kayıtların taşınması', () => {
  it('mergeLegacyViews: yeni yapı kazanır, ad çakışması (Türkçe büyük/küçük) atlanır, tavan ve değer sınırı uygulanır', () => {
    const cur = [{ name: 'İzmir', params: {} }]
    const legacy = [{ name: 'izmir', params: { a: '1' } }, { name: 'Uzun', params: { a: 'x'.repeat(501), b: '2' } }, { name: '  ', params: {} }]
    expect(mergeLegacyViews(cur, legacy)).toEqual([{ name: 'İzmir', params: {} }, { name: 'Uzun', params: { b: '2' } }])
    const many = Array.from({ length: 60 }, (_, i) => ({ name: 'v' + i, params: {} }))
    expect(mergeLegacyViews([], many)).toHaveLength(MAX_VIEWS_PER_LIST)
  })

  it('işaret liste anahtarı listesidir; tercih aynasıyla cihazlar arası taşınır, kişiseldir (çıkışta silinir)', () => {
    localStorage.setItem('sm.storage.owner', 'ali')
    expect(isViewsMigrated('domains')).toBe(false)
    markViewsMigrated('domains')
    markViewsMigrated('domains')
    expect(isViewsMigrated('domains')).toBe(true)
    expect(JSON.parse(localStorage.getItem('sm.views.migrated'))).toEqual(['domains'])
    // Eski kayıtlar (certtable-presets, inventory-saved-views, sm.audit.savedViews) zaten aynalanıyor: işaret de
    // aynalanmazsa başka cihazda silinmiş eski görünümler geri gelirdi.
    expect(LOCAL_PREF_KEYS).toContain('sm.views.migrated')
    expect(PERSONAL_PREFIXES).toContain('sm.views.migrated')
    clearPersonalStorage()
    expect(isViewsMigrated('domains')).toBe(false)
    // Bozuk değer = taşınmamış (hata fırlatmaz)
    localStorage.setItem('sm.views.migrated', '{bozuk')
    expect(isViewsMigrated('domains')).toBe(false)
  })
})

describe('telefonda farklı açılış', () => {
  const allowed = ['dashboard', 'http', 'monitoring', 'alerthistory']
  it('telefonda önce landingTabPhone, geçersizse genel açılış; masaüstünde yalnız genel', () => {
    expect(resolveDeviceLanding({ landingTab: 'http', landingTabPhone: 'monitoring' }, allowed, true)).toBe('monitoring')
    expect(resolveDeviceLanding({ landingTab: 'http', landingTabPhone: 'monitoring' }, allowed, false)).toBe('http')
    expect(resolveDeviceLanding({ landingTab: 'http', landingTabPhone: 'admin' }, allowed, true)).toBe('http')
    expect(resolveDeviceLanding({ landingTab: null, landingTabPhone: null }, allowed, true)).toBeNull()
  })
})

describe('bildirim tercihleri', () => {
  it('parseDesktopPref: bozuk / bilinmeyen = kapalı, seviye varsayılanı KRİTİK', () => {
    expect(parseDesktopPref(null)).toEqual({ on: false, minLevel: 'CRITICAL' })
    expect(parseDesktopPref('{bozuk')).toEqual({ on: false, minLevel: 'CRITICAL' })
    expect(parseDesktopPref('{"on":"yes","minLevel":"X"}')).toEqual({ on: false, minLevel: 'CRITICAL' })
    expect(parseDesktopPref('{"on":true,"minLevel":"HIGH"}')).toEqual({ on: true, minLevel: 'HIGH' })
  })

  it('varsayılan KAPALI; yazılan değer okunur; kapalı + varsayılan seviye anahtarı siler (bugünkü durum)', () => {
    expect(getNotifyPrefs()).toEqual({ title: false, desktop: { on: false, minLevel: 'CRITICAL' } })
    setTitlePref(true)
    setDesktopPref({ on: true, minLevel: 'WARNING' })
    expect(getNotifyPrefs()).toEqual({ title: true, desktop: { on: true, minLevel: 'WARNING' } })
    expect(getNotifyPrefs()).toBe(getNotifyPrefs())          // kararlı nesne (useSyncExternalStore)
    setTitlePref(false)
    setDesktopPref({ on: false, minLevel: 'CRITICAL' })
    expect(localStorage.getItem('sm.notify.title')).toBeNull()
    expect(localStorage.getItem('sm.notify.desktop')).toBeNull()
    expect(LOCAL_PREF_KEYS).toEqual(expect.arrayContaining(['sm.notify.title', 'sm.notify.desktop']))
    expect(LOCAL_PREF_KEYS).not.toContain('sm.notify.shown')
  })

  it('titlePrefix: kapalı / 0 / bilinmiyor → boş; 99 üstü 99+', () => {
    expect(titlePrefix(false, 3)).toBe('')
    expect(titlePrefix(true, 0)).toBe('')
    expect(titlePrefix(true, null)).toBe('')
    expect(titlePrefix(true, 3)).toBe('(3) ')
    expect(titlePrefix(true, 140)).toBe('(99+) ')
  })

  it('levelPasses: KRİTİK > YÜKSEK > UYARI; bilinmeyen seviye UYARI sayılır', () => {
    expect(levelPasses('CRITICAL', 'CRITICAL')).toBe(true)
    expect(levelPasses('HIGH', 'CRITICAL')).toBe(false)
    expect(levelPasses('HIGH', 'HIGH')).toBe(true)
    expect(levelPasses('WARNING', 'HIGH')).toBe(false)
    expect(levelPasses(null, 'WARNING')).toBe(true)
  })
})

/** İstanbul yerel saatini (UTC+3) UTC zaman damgasına çevirir. */
const ist = (iso) => Date.parse(iso + 'Z') - 3 * 3_600_000

describe('kişisel sessiz saat (sunucu QuietHours aynası)', () => {
  // 2026-12-07 Pazartesi
  const night = { start: '22:00', end: '07:00', days: '', min_level: 'HIGH' }
  const table = [
    // [pencere, seviye, İstanbul saati, ertelenir mi]
    [night, 'WARNING', '2026-12-07T23:30:00', true],
    [night, 'WARNING', '2026-12-08T06:59:00', true],
    [night, 'WARNING', '2026-12-08T07:00:00', false],
    [night, 'WARNING', '2026-12-07T21:59:00', false],
    [night, 'HIGH', '2026-12-07T23:30:00', false],                                  // HIGH eşiği: yalnız UYARI
    [{ ...night, min_level: 'CRITICAL' }, 'HIGH', '2026-12-07T23:30:00', true],     // CRITICAL eşiği: UYARI + YÜKSEK
    [{ ...night, min_level: 'CRITICAL' }, 'CRITICAL', '2026-12-07T23:30:00', false], // KRİTİK asla
    [{ ...night, days: 'MON' }, 'WARNING', '2026-12-08T03:00:00', true],            // pazartesi başlayan pencere salı sabahı
    [{ ...night, days: 'TUE' }, 'WARNING', '2026-12-08T03:00:00', false],
    [{ ...night, days: 'XYZ' }, 'WARNING', '2026-12-07T23:30:00', false],           // bozuk gün listesi = pencere yok
    [{ start: '09:00', end: '09:00' }, 'WARNING', '2026-12-07T09:00:00', false],    // başlangıç = bitiş: pencere yok
    [null, 'WARNING', '2026-12-07T23:30:00', false],
  ]
  it.each(table)('%#', (q, level, at, want) => {
    expect(quietDefers(q, level, ist(at))).toBe(want)
  })
})

describe('pickNotifications', () => {
  const items = [
    { key: 'alert:1', kind: 'alert_open', level: 'CRITICAL' },
    { key: 'alert:2', kind: 'alert_open', level: 'HIGH' },
    { key: 'alert:3', kind: 'alert_resolved', level: 'OK' },
    { key: 'alert:4', kind: 'alert_open', level: 'WARNING' },
    { key: 'alert:5', kind: 'alert_open', level: 'CRITICAL' },
    { key: 'alert:6', kind: 'alert_open', level: 'CRITICAL' },
  ]
  it('yalnız yeni alarm açılışları, seviye eşiği, taban / okundu / temizlendi / gösterildi düşer', () => {
    const r = pickNotifications(items, {
      minLevel: 'CRITICAL', baseline: new Set(['alert:5']), seen: new Set(['alert:6']), dismissed: new Set(), shown: new Set(), quiet: null,
    })
    expect(r.show.map((i) => i.key)).toEqual(['alert:1'])
    expect(r.skipped).toEqual([])
    const all = pickNotifications(items, { minLevel: 'WARNING', baseline: new Set(), seen: new Set(), dismissed: new Set(['alert:4']), shown: new Set(['alert:2']) })
    expect(all.show.map((i) => i.key)).toEqual(['alert:1', 'alert:5', 'alert:6'])
  })

  it('sessiz saatte ertelenen ayrı listede (gösterilmez, sonra da gösterilmez)', () => {
    const r = pickNotifications(items, {
      minLevel: 'WARNING', baseline: new Set(), seen: new Set(), dismissed: new Set(), shown: new Set(),
      quiet: { start: '22:00', end: '07:00', min_level: 'CRITICAL' }, now: ist('2026-12-07T23:00:00'),
    })
    expect(r.show.map((i) => i.key)).toEqual(['alert:1', 'alert:5', 'alert:6'])
    expect(r.skipped.map((i) => i.key)).toEqual(['alert:2', 'alert:4'])
  })
})

describe('gösterilenler kümesi, görünür sekme damgası, okunmamış veri yolu', () => {
  it('addShown kullanıcıya göre ayrı ve sınırlı; çıkışta silinir', () => {
    addShown('ali', ['a', 'b'])
    addShown('ali', ['b', 'c'])
    expect([...readShown('ali')]).toEqual(['a', 'b', 'c'])
    expect(readShown('veli').size).toBe(0)
    addShown('ali', Array.from({ length: SHOWN_MAX + 20 }, (_, i) => 'k' + i))
    expect(readShown('ali').size).toBe(SHOWN_MAX)
    clearPersonalStorage()
    expect(readShown('ali').size).toBe(0)
  })

  it('görünür sekme damgası 45 sn taze; gelecekteki damga taze sayılmaz', () => {
    const now = 1_800_000_000_000
    markTabVisible(now)
    expect(anyTabRecentlyVisible(now + 1000)).toBe(true)
    expect(anyTabRecentlyVisible(now + VISIBLE_FRESH_MS + 1)).toBe(false)
    expect(anyTabRecentlyVisible(now - 5000)).toBe(false)
  })

  it('okunmamış sayı: örneklerin en büyüğü; null bildiren örnek çıkar', () => {
    publishInboxUnread('a', 2)
    publishInboxUnread('b', 5)
    expect(getInboxUnread()).toBe(5)
    publishInboxUnread('b', null)
    expect(getInboxUnread()).toBe(2)
    publishInboxUnread('a', null)
    expect(getInboxUnread()).toBe(0)
  })
})
