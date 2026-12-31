// Panom + TV / duvar ekranı kipi (2026-10-11, kullanıcı kararı "Yeni 'Panom' sekmesi"). Gerçek tarayıcıda 390 (dokunmatik) /
// 768 (dokunmatik) / 1280: varsayılan kutular verileriyle, uzun takım / kişi adları kesilmez, yatay taşma yok; düzenleme
// kipinde dokunmatik hedefler ≥ 40 px ve taşı / boyut / kaldır doğru tercih gövdesiyle kaydedilir; TV kipi ekranı kaplar,
// sayfalar arasında geçer, Esc / Çık ile kapanır. API mock'lu (bildirim yok).
import { test, expect } from '@playwright/test'
import { STAT_DEFS } from '../src/components/mydash/statDefs.js'

const LONG_TEAM = 'Dijital Kanallar Mobil Bankacılık ve Uzun Adlı Uygulama Geliştirme Ekibi (Teknoloji / Kanal Yönetimi)'
const LONG_PERSON = 'Ayşegül Nur Karaosmanoğlu-Yıldırımtekin (Teknoloji Servis Yönetimi Bölüm Başkanı)'
const LONG_SERVICE = 'Kurumsal İnternet Bankacılığı Ödeme ve Fatura Tahsilat Hizmetleri (Çağrı Merkezi Entegrasyonu)'

// Takım × tür matrisi için izleme satırları: uzun AD takım adları, her türden, sorunlu / gecikmiş / sağlıklı karışık
const MATRIX_TEAMS = [[5, LONG_TEAM], [6, 'Ödeme Sistemleri ve Kart Operasyonları (Bireysel / Kurumsal Kanallar)'], [7, 'Altyapı'], [8, 'Çağrı Merkezi']]
const MATRIX_MONITORS = MATRIX_TEAMS.flatMap(([id, name], i) => ['http', 'ping', 'dns', 'pagespeed', 'scripted', 'dbquery']
  .filter((_, j) => (i + j) % 4 !== 3)
  .map((type, j) => ({ id: id * 100 + j, team_id: id, team_name: name, type, active: true, status: (i + j) % 5 === 0 ? 'down' : (i + j) % 7 === 0 ? 'stale' : 'up' })))
  .concat([{ id: 999, team_id: null, team_name: null, type: 'http', active: true, status: 'up' }])

// Zaman serisi kutuları (2026-11-14): alarm eğilimi, favorilerin yanıt süresi, 7 günlük erişilebilirlik — gerçek uzunlukta adlar
const LONG_MONITOR = 'Kurumsal İnternet Şubesi — Ödeme Onay Servisi Sağlık Kontrolü (Dijital Kanallar / Bireysel ve Kurumsal Bankacılık)'
const SERIES_FAVORITES = [
  { type: 'http', id: 11, name: LONG_MONITOR }, { type: 'ping', id: 12, name: 'Çekirdek yönlendirici (veri merkezi A)' },
  { type: 'dns', id: 13, name: 'kurumsal.example.com A kaydı' }, { type: 'http', id: 14, name: 'Kart başvuru formu' },
  { type: 'domain', id: 15, name: 'example.com' },
]
const hourAgo = (h) => new Date(Math.floor(Date.now() / 3_600_000) * 3_600_000 - h * 3_600_000).toISOString().slice(0, 13)
function sparkOf(seed, { failing = false, gaps = false } = {}) {
  const buckets = []
  for (let h = 23; h >= 0; h--) {
    if (gaps && h % 5 === 2) continue                                  // kontrolü olmayan saatler — çizgide boşluk
    const allFail = failing && h < 2
    buckets.push({ t: hourAgo(h), n: 6, fail: allFail ? 6 : 0, ms: allFail ? null : 90 + seed * 40 + ((h * 37 + seed * 11) % 70) })
  }
  return { n: buckets.length * 6, fail: failing ? 12 : 0, up_pct: failing ? 91.3 : 100, buckets,
    last: [{ at: new Date().toISOString().slice(0, 19), ok: !failing, ms: failing ? null : 128 + seed * 40 }] }
}
function trendOf(range) {
  const week = range === '7d'
  const n = week ? 7 : 24
  const step = week ? 86_400_000 : 3_600_000
  // Günlük kovalar İstanbul günü: UTC 21:00 = İstanbul gece yarısı
  const end = week ? Math.floor((Date.now() + 3 * 3_600_000) / step) * step - 3 * 3_600_000 : Math.floor(Date.now() / step) * step
  const buckets = Array.from({ length: n }, (_, i) => {
    const at = end - (n - 1 - i) * step
    return { t: new Date(at).toISOString().slice(0, 19), ...(week ? { day: new Date(at + 3 * 3_600_000).toISOString().slice(0, 10) } : {}),
      opened: week ? 3 + ((i * 5) % 9) : (i % 6 === 1 ? 4 : i % 4 === 0 ? 1 : 0), closed: week ? 2 + ((i * 3) % 7) : (i % 6 === 2 ? 3 : 0) }
  })
  const sum = (k) => buckets.reduce((a, b) => a + b[k], 0)
  return { visible: true, range: week ? '7d' : '24h', bucket: week ? 'day' : 'hour', from: buckets[0].t, to: new Date().toISOString().slice(0, 19),
    buckets, totals: { opened: sum('opened'), closed: sum('closed'), critical: 2, closed_silent: 1 } }
}
const SERIES_DASHBOARD = { v: 1, widgets: [
  { id: 'alert-trend', type: 'alert_trend', size: 'md' }, { id: 'availability-week', type: 'availability_week', size: 'sm' },
  { id: 'fav-response', type: 'fav_response', size: 'md' }] }

// Yeni kutular (P-B, 2026-12-24): not, hızlı bağlantılar ve MEVCUT uçlardan okuyan altı veri kutusu. Uçlar yalnız `pb`
// seçeneğiyle cevaplanır (diğer testler etkilenmez); gövdeler `data` içinde, nabız listesi düz dizi.
const PB_TODAY = new Date(Date.now() + 3 * 3_600_000).toISOString().slice(0, 10)
const PB_SOON = () => new Date(Date.now() + 2 * 3_600_000).toISOString()
const PB_LATER = () => new Date(Date.now() + 3 * 86_400_000).toISOString()
const PB_NOTE = 'Nöbet devrinde önce ödeme servislerinin sağlık kontrollerine bakılacak.\nYedek iletişim: Kurumsal İnternet Şubesi Operasyon Masası (Dijital Kanallar / Bireysel ve Kurumsal Bankacılık)'
const PB_URL_LABEL = 'Ödeme ve fatura tahsilat servislerinin durum sayfası'
const PB_DASHBOARD = { v: 1, widgets: [
  { id: 'p-note', type: 'note', size: 'md', note: PB_NOTE },
  { id: 'p-ql', type: 'quick_links', size: 'md', links: [
    { label: PB_URL_LABEL, url: 'https://durum.example.com.tr/servisler/odeme-ve-fatura-tahsilat-hizmetleri?bolge=istanbul' },
    { label: 'Nabız izlemeleri', tab: 'heartbeat' },
    { label: 'Açık alarmlar', tab: 'alerthistory', params: { view: 'open' } },
  ] },
  { id: 'p-hb', type: 'heartbeat_late', size: 'md' },
  { id: 'p-wk', type: 'weekly_report', size: 'md' },
  { id: 'p-rp', type: 'renewal_plans_week', size: 'md' },
  { id: 'p-rc', type: 'recent_changes', size: 'md' },
  { id: 'p-nz', type: 'noisy_monitors', size: 'md' },
  { id: 'p-mu', type: 'maintenance_upcoming', size: 'md' },
] }
const PB_RESPONSES = {
  '/api/monitoring/heartbeat': () => ({ success: true, ingest_silent: false, data: [
    { id: 12, name: LONG_MONITOR, state: 'FAILED', active: true, team_name: LONG_TEAM, deadline_at: new Date(Date.now() - 600_000).toISOString() },
    { id: 13, name: 'Gece Mutabakat İşi (Kart Ödemeleri / Tahsilat Uzlaşma)', state: 'LATE', active: true, team_name: LONG_TEAM, deadline_at: new Date(Date.now() - 300_000).toISOString() },
    { id: 14, name: 'Saatlik Yedekleme', state: 'UP', active: true, team_name: LONG_TEAM },
  ] }),
  // Haftalık kutu YALNIZ /this-week okur (geçen hafta + kim sunucudan; rapor listesi okunmaz — P-B incelemesi 2026-12-25)
  '/api/weekly-reports/this-week': () => ({ success: true, data: { year: 2026, week: 52, prev_year: 2026, prev_week: 51,
    due_at: '2026-12-25T17:00:00', is_past: false, teams: [
      { team_id: 5, team_name: LONG_TEAM, status: 'DRAFT', report_id: 90, sent_at: null, who: LONG_PERSON,
        prev: { status: 'APPROVED', report_id: 51, sent_at: '2026-12-18T10:00:00', who: LONG_PERSON } },
      { team_id: 6, team_name: 'Kart Ödeme Sistemleri ve Uzlaşma Operasyonları Ekibi (Teknoloji)', status: 'APPROVED', report_id: 91,
        sent_at: '2026-12-23T10:00:00', who: LONG_PERSON, prev: { status: 'MISSING', report_id: null, sent_at: null, who: null } },
    ] } }),
  '/api/weekly-reports': () => { weeklyListCalls += 1; return { success: true, data: [] } },
  '/api/forecast': () => ({ success: true, data: {
    certs: [{ domain: 'odeme-onay-servisi.kurumsal-internet-subesi.example.com.tr', renewal_planned_at: PB_TODAY, renewal_plan_state: 'planned', team_name: LONG_TEAM, renewal_planned_by: LONG_PERSON }],
    domains: [{ id: 42, name: 'Kurumsal ana alan adı (Dijital Kanallar)', domain: 'kurumsal-banka.example.com.tr', renewal_planned_at: PB_TODAY, team_name: LONG_TEAM }],
  } }),
  '/api/monitoring/changes/recent': () => ({ success: true, data: { total: 2, changes: [
    { seq: 3, kind: 'PING', resource_id: 5, resource_name: LONG_MONITOR, event_type: 'UPDATE', team_name: LONG_TEAM, actor_name: LONG_PERSON, changes: '{"interval":{"from":60,"to":30}}', at: new Date(Date.now() - 900_000).toISOString() },
    { seq: 1, kind: 'HTTP', resource_id: 9, resource_name: 'Silinen Eski Ödeme Sayfası İzlemesi', event_type: 'DELETE', team_name: LONG_TEAM, actor_name: LONG_PERSON, changes: '{}', at: new Date(Date.now() - 3_600_000).toISOString(), resource_deleted: true },
  ] } }),
  '/api/admin/alerts/noise': () => ({ success: true, data: { top: [
    { domain: 'odeme-onay-servisi.kurumsal-internet-subesi.example.com.tr', type: 'HTTP_SLOW', count: 37, monitor_type: 'http', team_name: LONG_TEAM },
    { domain: '10.20.30.40', type: 'PING_DOWN', count: 12, monitor_type: 'ping', team_name: LONG_TEAM },
  ] } }),
  '/api/monitoring/maintenance': () => ({ success: true, data: [
    { id: 2, name: 'Ödeme Altyapısı Veritabanı Sürüm Yükseltmesi (Gece Bakım Penceresi / Kart Sistemleri)', next_occurrence: PB_SOON(), duration_minutes: 90, all_monitors: false, target_count: 14, status: 'scheduled', active: true },
    { id: 3, name: 'Çağrı Merkezi Santral Bakımı', next_occurrence: PB_LATER(), duration_minutes: 1500, all_monitors: true, status: 'scheduled', active: true },
  ] }),
}

let saved = []
let seriesCalls = []
let weeklyListCalls = 0
let alertsExtra = []
let alertsCalls = 0
let mailPuts = []
async function mock(page, { dashboard = null, noc = false, favorites = null, pb = false, teamBoards = null, tvAlarms = false, mail = null } = {}) {
  saved = []
  seriesCalls = []
  weeklyListCalls = 0
  alertsExtra = []
  alertsCalls = 0
  mailPuts = []
  await page.addInitScript(() => {
    try { localStorage.setItem('sm.tour', JSON.stringify({ status: 'dismissed', version: 99 })) } catch { /* yoksay */ }
  })
  await page.route((u) => new URL(u).pathname.startsWith('/api/'), async (route) => {
    const req = route.request()
    const p = new URL(req.url()).pathname
    let body = { success: true, data: [] }
    if (p === '/api/me') {
      body = { success: true, username: 'demo', system_role: 'ADMIN', global_admin: true, team_id: 5, team_ids: [5], tour: { status: 'dismissed', version: 99 },
        ...(noc ? { noc_operator: true, noc_can_write: true } : {}) }
    } else if (p === '/api/me/permissions') {
      body = { success: true, data: { 'alerts.read': { view: true }, 'monitoring.read': { view: true }, 'oncall.read': { view: true }, 'system_health.read': { view: true }, 'data_quality.view': { view: true },
        ...(noc ? { 'maintenance.view': { view: true }, 'incidents.view': { view: true } } : {}),
        ...(pb ? { 'maintenance.view': { view: true }, 'weekly_reports.read': { view: true }, 'inventory.list': { view: true } } : {}),
        ...(teamBoards ? { 'mydash.team_publish': { view: true } } : {}) } }
    } else if (p === '/api/me/preferences') {
      if (req.method() === 'PUT') {
        const b = JSON.parse(req.postData() || '{}')
        saved.push(b)
        body = { success: true, prefs: { ...(dashboard ? { dashboard } : {}), ...(favorites ? { favorites } : {}), ...b } }
      } else body = { success: true, prefs: { ...(dashboard ? { dashboard } : {}), ...(favorites ? { favorites } : {}) } }
    } else if (p === '/api/me/alert-trend') {
      const range = new URL(req.url()).searchParams.get('range') || '24h'
      seriesCalls.push(`trend:${range}`)
      body = { success: true, data: trendOf(range) }
    } else if (p === '/api/monitoring/availability-week') {
      seriesCalls.push('availability')
      body = { success: true, data: { days: 7, target_pct: 99.9, monitors: 118, unmeasured: 2, checks: 1184320, failed: 6514, availability_pct: 99.45,
        meets_target: false, below_target: 7, by_type: [{ type: 'http', monitors: 60, checks: 600000, failed: 5000, availability_pct: 99.17, below_target: 5 }],
        worst: [
          { type: 'http', id: 11, name: LONG_MONITOR, up_pct: 97.52, checks: 20160, failed: 500, bad_hours: 14 },
          { type: 'ping', id: 12, name: 'Çekirdek yönlendirici (veri merkezi A)', up_pct: 99.31, checks: 10080, failed: 70, bad_hours: 5 },
          { type: 'dbquery', id: 31, name: 'Başarısız ödeme işlemleri — son 15 dakika', up_pct: 99.6, checks: 2016, failed: 8, bad_hours: 3 }],
        generated_at: new Date().toISOString().slice(0, 19) } }
    } else if (p === '/api/monitoring/sparklines') {
      const u = new URL(req.url())
      const type = u.searchParams.get('type')
      seriesCalls.push(`spark:${type}:${u.searchParams.get('ids') || ''}`)
      const data = type === 'http' ? { 11: sparkOf(1, { gaps: true }), 14: sparkOf(3) }
        : type === 'ping' ? { 12: sparkOf(0, { failing: true }) } : {}       // dns:13 yanıtta yok → "bulunamadı"
      body = { success: true, type, hours: 24, data }
    } else if (p === '/api/me/open-alerts') {
      const team = new URL(req.url()).searchParams.get('team')
      if (team) seriesCalls.push(`alerts:${team}`)
      alertsCalls += 1
      const extra = tvAlarms ? alertsExtra : []
      body = { success: true, data: { ...(team ? { scope_teams: team.split(',').map(Number), scope_dropped: 0 } : {}), ...(tvAlarms ? { visible: true } : {}), total: 3 + extra.length, oldest_open_at: '2026-10-11T05:00:00', oldest_severe_at: '2026-10-11T07:00:00', tabs: { http: { count: 3 + extra.length, unacked: 2 + extra.length, levels: { critical: 1 + extra.length, high: 1, warning: 1, other: 0 }, items: [
        ...extra,
        { id: 7, domain: 'odeme-servisleri-uzun-alan-adi.kurumsal.example.com', alert_type: 'HTTP_DOWN', alert_level: 'CRITICAL', created_at: '2026-10-11T08:00:00', team_name: LONG_TEAM },
        { id: 8, domain: 'kart.example.com', alert_type: 'PING_DOWN', alert_level: 'HIGH', created_at: '2026-10-11T07:00:00', team_name: 'Kartlar' }] } } } }
    } else if (mail && p === '/api/me/mydash-mail') {
      if (req.method() === 'PUT') {
        const b = JSON.parse(req.postData() || '{}')
        mailPuts.push(b)
        const { version, ...applied } = b
        body = { success: true, data: { ...mail, ...applied, version: (version || 0) + 1 } }
      } else body = { success: true, data: mail }
    } else if (p === '/api/monitoring/overview') {
      body = { success: true, data: { totals: { active: 120, down: 3, stale: 2, unknown: 1, success_rate_window: 98.4 },
        types: [{ type: 'http', total: 60, active: 60, down: 2, stale: 0 }, { type: 'ping', total: 40, active: 40, down: 1, stale: 2 },
          { type: 'dns', total: 20, active: 20, down: 0, stale: 0 }, { type: 'pagespeed', total: 4, active: 4 }, { type: 'scripted', total: 3, active: 3, unknown: 1 },
          { type: 'dbquery', total: 5, active: 5, down: 1 }],
        monitors: MATRIX_MONITORS } }
    } else if (p === '/api/stats') {
      body = { success: true, data: { total_certificates: 240, valid_count: 220, expired: 1, expiring_in_7_days: 2, expiring_in_30_days: 6, error_count: 1,
        expired_domains: ['eski-sertifika.example.com'], critical_domains: ['kart-odeme-yonetim-paneli.kurumsal.example.com'] } }
    } else if (p === '/api/status-page') {
      body = { success: true, data: { overall: { state: 'partial_outage' }, services: [
        { key: 'a', name: LONG_SERVICE, team_name: LONG_TEAM, state: 'partial_outage', since: '2026-10-11T07:00:00' },
        { key: 'b', name: 'Mobil Bankacılık', team_name: 'Mobil', state: 'degraded', maintenance: 3, monitors_visible: true }, { key: 'c', name: 'Kartlar', state: 'operational' }],
        maintenance: { active: [{ id: 1, name: 'Veri merkezi ağ anahtarlarının yazılım güncellemesi ve yedekli hat geçiş testi (gece bakımı)', state: 'active',
          starts_at: '2026-10-11T06:00:00Z', ends_at: '2026-10-11T10:00:00Z', all_monitors: false, monitor_count: 3, team_name: LONG_TEAM }],
          active_total: 1, active_hidden: 0, upcoming: [{ id: 2, name: 'Kart sistemi', state: 'upcoming', starts_at: '2026-10-14T21:00:00Z',
            ends_at: '2026-10-14T23:00:00Z', all_monitors: true, team_name: 'Kartlar' }], upcoming_total: 1, upcoming_hidden: 0, days: 7 },
        incidents: { active: [{ id: 41, title: 'Mobil uygulamada giriş yapılamıyor — kimlik doğrulama servisi zaman aşımına düşüyor', severity: 'CRITICAL',
          status: 'INVESTIGATING', started_at: '2026-10-11T07:10:00', team_name: LONG_TEAM }], active_total: 2, active_visible: 1, active_hidden: 1 } } }
    } else if (p === '/api/noc/console') {
      body = { success: true, data: { kpis: { not_called: 2 }, total: 2, items: [
        { id: 8, domain: 'kart.example.com', level: 'HIGH', team_name: 'Kartlar', call_count: 0, created_at: new Date().toISOString(),
          noc: { sent_at: new Date().toISOString() } },
        { id: 7, domain: 'odeme-servisleri-uzun-alan-adi.kurumsal.example.com', level: 'CRITICAL', team_name: LONG_TEAM, call_count: 0,
          created_at: '2026-10-11T07:00:00', noc: { sent_at: '2026-10-11T07:01:00' } }] } }
    } else if (p === '/api/monitoring/storm/status') {
      body = { success: true, data: { settings: { enabled: true }, totals: { storming: 1, near: 0 }, teams: [{ team_id: 5, team_name: LONG_TEAM, status: 'STORM', window_targets: 7 }] } }
    } else if (p === '/api/teams/directory') {
      body = { success: true, data: [{ id: 5, name: LONG_TEAM, active: true }, { id: 6, name: 'Ödeme Sistemleri', active: true }] }
    } else if (p === '/api/oncall/current') {
      body = { success: true, data: [{ team_id: 5, user_id: 'u-1', name: LONG_PERSON, until: '2026-10-12T06:00:00', active: true, override: false }] }
    } else if (p === '/api/activity') {
      body = { success: true, data: [
        { id: 1, monitor_type: 'http', monitor_name: 'Kurumsal Ödeme Servisi Sağlık Kontrolü (Üretim / Dış Erişim)', target: 'odeme.example.com', result_status: 'ERROR', activity_time: '2026-10-11T08:00:00' },
        { id: 2, monitor_type: 'ping', monitor_name: 'Kart Ağ Geçidi', target: '10.0.0.1', result_status: 'SUCCESS', activity_time: '2026-10-11T07:59:00' }] }
    } else if (p === '/api/admin/system/watchdog') {
      body = { success: true, data: { enabled: true, status: 'DEGRADED', stale: false, checks: [{ key: 'push', label: 'Push kuyruğu', status: 'PROBLEM', severity: 'WARNING', detail: 'Kuyrukta 15 dakikadan eski 12 bildirim bekliyor.' }] } }
    } else if (p === '/api/data-quality') {
      body = { success: true, data: { org: { score: 81, band: 'NEEDS_ATTENTION', findings: 34, delta_7d: -2 }, teams: [{ id: 5, name: LONG_TEAM, score: 62, band: 'POOR' }] } }
    } else if (teamBoards && p === '/api/mydash/team-dashboards') {
      body = { success: true, data: { items: teamBoards, manageable: [], can_publish: false, max_name: 40 } }
    } else if (pb && PB_RESPONSES[p]) {
      body = PB_RESPONSES[p](new URL(req.url()))
    }
    await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(body) })
  })
}

function smallTargets(sel) {
  const root = document.querySelector(sel)
  if (!root) return ['NO_ROOT']
  const out = []
  for (const b of root.querySelectorAll('button, select')) {
    const r = b.getBoundingClientRect()
    if (r.width === 0 || r.height === 0 || b.disabled) continue
    // Görünmez ::after vuruş alanı (HintPopover, shadcn Checkbox deseni) da hedefe sayılır — gateChecks.js ile aynı kural
    const after = getComputedStyle(b, '::after')
    let h = r.height
    if (after.position === 'absolute' && after.content !== 'none') {
      const ah = parseFloat(after.height)
      h = Math.max(h, ah || (r.height - (parseFloat(after.top) || 0) - (parseFloat(after.bottom) || 0)))
    }
    if (h < 39.5) out.push(`"${(b.getAttribute('aria-label') || b.textContent || '').trim().slice(0, 30)}" ${Math.round(h)}`)
  }
  return out
}

function clipped(sel) {
  const root = document.querySelector(sel)
  if (!root) return ['NO_ROOT']
  return [...root.querySelectorAll('span, p, li')]
    // Ekran okuyucuya özel metin (sr-only) kasıtlı olarak 1 px'tir — kırpılma sayılmaz
    .filter((n) => n.childElementCount === 0 && n.textContent.trim().length > 20 && !n.closest('.sr-only')
      && (n.scrollWidth > n.clientWidth + 1 || getComputedStyle(n).textOverflow === 'ellipsis')).map((n) => n.textContent.slice(0, 30))
}

const VIEWPORTS = [
  { name: 'phone', width: 390, height: 844, touch: true },
  { name: 'tablet', width: 768, height: 1024, touch: true },
  { name: 'laptop', width: 1280, height: 800, touch: false },
]

for (const vp of VIEWPORTS) {
  test.describe(`Panom — ${vp.name} ${vp.width}`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch })

    test('varsayılan kutular; adlar kesilmez, sayfa taşmaz; düzenleme kaydedilir', async ({ page }) => {
      test.setTimeout(120_000)
      await mock(page)
      await page.goto('/?tab=mydash')
      const root = page.locator('[data-slot="mydash-page"]')
      await expect(root.locator('[data-slot="mydash-widget"]')).toHaveCount(7, { timeout: 20_000 })
      await expect(root.locator('[data-slot="mydash-widget"][data-type="oncall"]')).toContainText(LONG_PERSON)
      await expect(root.locator('[data-slot="mydash-widget"][data-type="status_services"]')).toContainText(LONG_SERVICE)
      await expect(root.locator('[data-slot="mydash-widget"][data-type="alerts_open"] [data-slot="mydash-alerts-total"]')).toContainText('3')
      await page.waitForTimeout(300)
      expect(await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth), 'yatay taşma').toBeLessThanOrEqual(1)
      expect(await page.evaluate(clipped, '[data-slot="mydash-page"]'), 'kırpılan metin').toEqual([])
      // Kutular kabın dışına taşmaz
      const overflow = await page.evaluate(() => [...document.querySelectorAll('[data-slot="mydash-widget"]')]
        .filter((w) => w.scrollWidth > w.clientWidth + 1).map((w) => w.getAttribute('data-type')))
      expect(overflow, 'kutu içi taşma').toEqual([])

      await page.locator('[data-slot="mydash-edit"]').click()
      await expect(root.locator('[data-slot="mydash-widget-tools"]')).toHaveCount(7)
      if (vp.touch) expect(await page.evaluate(smallTargets, '[data-slot="mydash-page"]'), 'küçük hedef').toEqual([])
      const first = root.locator('[data-slot="mydash-widget"]').first()
      await first.getByRole('button', { name: /one place later|bir sonraya/ }).click()
      // Telefonda (P-C, 2026-12-24) düzenleme TELEFON düzenini düzenler: sıra / gizleme `phoneWidgets`e yazılır, masaüstü değişmez
      const phoneTypes = () => { const d = saved.at(-1)?.dashboard; return (d?.phoneWidgets || []).map((id) => d.widgets.find((w) => w.id === id)?.type) }
      if (vp.width < 768) {
        await expect.poll(() => phoneTypes().slice(0, 2)).toEqual(['cert_expiring', 'alerts_open'])
        expect(saved.at(-1).dashboard.widgets.map((w) => w.type).slice(0, 2)).toEqual(['alerts_open', 'cert_expiring'])
      } else {
        await expect.poll(() => saved.at(-1)?.dashboard?.widgets?.map((w) => w.type).slice(0, 2)).toEqual(['cert_expiring', 'alerts_open'])
        await root.locator('[data-slot="mydash-widget"][data-type="cert_expiring"]').getByRole('radio', { name: /^(Wide|Geniş)$/ }).click()
        await expect.poll(() => saved.at(-1)?.dashboard?.widgets?.find((w) => w.type === 'cert_expiring')?.size).toBe('lg')
      }
      await root.locator('[data-slot="mydash-widget"][data-type="storms"] [data-slot="mydash-remove"]').click()
      await expect(root.locator('[data-slot="mydash-widget"]')).toHaveCount(6)
      if (vp.width < 768) {
        // Telefonda "kaldır" kutuyu yalnız telefonda gizler; gizlenenler bölümünden geri gösterilir
        await expect.poll(() => phoneTypes().includes('storms')).toBe(false)
        expect(saved.at(-1).dashboard.widgets.some((w) => w.type === 'storms')).toBe(true)
        await expect(root.locator('[data-slot="mydash-phone-hidden-item"][data-type="storms"]')).toBeVisible()
      } else {
        await expect.poll(() => saved.at(-1)?.dashboard?.widgets?.some((w) => w.type === 'storms')).toBe(false)
      }

      // Katalog: ekranda sığar, kaldırılan kutu yeniden eklenebilir (telefonda gizlenen kutu panoda durur — katalogda yok)
      await page.locator('[data-slot="mydash-add"]').click()
      const cat = page.locator('[data-slot="mydash-catalog"]')
      await expect(cat.locator('[data-slot="mydash-catalog-item"][data-type="storms"]')).toHaveCount(vp.width < 768 ? 0 : 1)
      await expect(cat.locator('[data-slot="mydash-catalog-item"][data-type="watchdog"]')).toBeVisible()
      const box = await page.getByRole('dialog').boundingBox()
      expect(box.x).toBeGreaterThanOrEqual(-1)
      expect(box.x + box.width).toBeLessThanOrEqual(vp.width + 1)
      if (vp.touch) expect(await page.evaluate(smallTargets, '[data-slot="mydash-catalog"]'), 'katalog küçük hedef').toEqual([])
      await cat.locator('[data-slot="mydash-catalog-item"][data-type="watchdog"]').getByRole('button').click()
      await expect.poll(() => saved.at(-1)?.dashboard?.widgets?.at(-1)?.type).toBe('watchdog')
      // Telefon listesi ayrıyken yeni kutu iki düzene de eklenir
      if (vp.width < 768) expect(phoneTypes()).toContain('watchdog')
      // Tam sayfa görüntüsü EN SONDA: Chromium'da fullPage çekim dokunmatik öykünmeyi sıfırlıyor (sonraki ölçümler yanılırdı)
      await page.keyboard.press('Escape')
      await page.screenshot({ path: `test-results/mydash-${vp.name}.png`, fullPage: true })
    })

    test('2026-10-13: 7/24 komuta düzeni + renkli panel görünümü; kesilme / taşma yok, hedefler ≥ 40 px', async ({ page }) => {
      test.setTimeout(120_000)
      await mock(page, { noc: true })
      await page.goto('/?tab=mydash')
      const root = page.locator('[data-slot="mydash-page"]')
      await expect(root.locator('[data-slot="mydash-widget"]')).toHaveCount(7, { timeout: 20_000 })
      await page.locator('[data-slot="mydash-edit"]').click()
      await page.locator('[data-slot="mydash-add"]').click()
      await page.locator('[data-slot="mydash-preset-apply"]').click()
      await page.getByRole('dialog', { name: /Apply the 24.7 command layout|7.24 komuta düzeni uygulansın/ })
        .getByRole('button', { name: /Apply this layout|Bu düzeni uygula/ }).click()
      await expect.poll(() => saved.at(-1)?.dashboard?.widgets?.map((w) => w.type)).toEqual(['noc_light', 'noc_uncalled', 'alerts_open', 'maintenance',
        'monitor_health', 'storms', 'incidents_open', 'oncall', 'status_services'])
      await expect(root.locator('[data-slot="mydash-widget"]')).toHaveCount(9)
      const light = root.locator('[data-slot="mydash-widget"][data-type="noc_light"]')
      await expect(light.locator('[data-slot="mydash-light"]')).toHaveAttribute('data-tone', 'danger')
      await expect(root.locator('[data-slot="mydash-widget"][data-type="noc_uncalled"]')).toHaveAttribute('data-tone', 'danger')
      // Bakım kutusu küçük (sm): liste yok, sayılar var — süren 1, bakımdaki izleme 3
      await expect(root.locator('[data-slot="mydash-widget"][data-type="maintenance"] [data-slot="mydash-maint-active"]')).toContainText('1')
      await expect(root.locator('[data-slot="mydash-widget"][data-type="maintenance"] [data-slot="mydash-maint-monitors"]')).toContainText('3')
      await expect(root.locator('[data-slot="mydash-widget"][data-type="maintenance"]')).toHaveAttribute('data-tone', 'warning')
      await expect(root.locator('[data-slot="mydash-widget"][data-type="incidents_open"]')).toContainText('Mobil uygulamada giriş yapılamıyor')
      if (vp.touch) expect(await page.evaluate(smallTargets, '[data-slot="mydash-page"]'), 'küçük hedef (düzenleme)').toEqual([])
      // Renkli panel: kutu başına; kaydedilir; zemin durum renginde
      const alerts = root.locator('[data-slot="mydash-widget"][data-type="alerts_open"]')
      await alerts.locator('[data-slot="mydash-style"]').click()
      await expect.poll(() => saved.at(-1)?.dashboard?.widgets?.find((w) => w.type === 'alerts_open')?.style).toBe('stat')
      await expect(alerts).toHaveAttribute('data-stat', 'on')
      await page.locator('[data-slot="mydash-edit"]').click()
      await expect(alerts.locator('[data-slot="mydash-stat-value"]')).toHaveText('3')
      await page.waitForTimeout(300)
      expect(await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth), 'yatay taşma').toBeLessThanOrEqual(1)
      expect(await page.evaluate(clipped, '[data-slot="mydash-page"]'), 'kırpılan metin').toEqual([])
      const overflow = await page.evaluate(() => [...document.querySelectorAll('[data-slot="mydash-widget"]')]
        .filter((w) => w.scrollWidth > w.clientWidth + 1).map((w) => w.getAttribute('data-type')))
      expect(overflow, 'kutu içi taşma').toEqual([])
      if (vp.touch) expect(await page.evaluate(smallTargets, '[data-slot="mydash-page"]'), 'küçük hedef').toEqual([])
      // Bağlantı düğmeleri tarayıcının varsayılan (2 px kabarık) kenarlığını almaz — sıfırlama `[data-slot]` üzerinden
      expect(await page.evaluate(() => [...document.querySelectorAll('[data-slot="mydash-page"] [data-link="true"]')]
        .filter((b) => !b.hasAttribute('data-slot') || getComputedStyle(b).borderTopWidth !== '0px').map((b) => b.textContent.slice(0, 30))), 'kenarlıklı bağlantı').toEqual([])
      // Tam sayfa görüntüsü dokunmatik ölçümlerden SONRA (fullPage dokunmatik öykünmeyi sıfırlar); tıklama bundan etkilenmez
      await page.screenshot({ path: `test-results/mydash-noc-${vp.name}.png`, fullPage: true })
      // Renkli panele tıklamak süzülmüş listeyi açar
      await alerts.locator('[data-slot="mydash-stat"]').click()
      await expect(page).toHaveURL(/tab=alerthistory/)
    })

    test('2026-10-13: Grafana ızgaraları — hizmet ızgarası, tür ısı haritası, takım × tür matrisi; taşma / kesilme yok, hedefler ≥ 40 px', async ({ page }) => {
      test.setTimeout(120_000)
      const dashboard = { v: 1, widgets: [
        { id: 'team-matrix', type: 'team_matrix', size: 'lg' }, { id: 'service-grid', type: 'service_grid', size: 'md' },
        { id: 'type-heatmap', type: 'type_heatmap', size: 'sm' }] }
      await mock(page, { dashboard })
      await page.goto('/?tab=mydash')
      const root = page.locator('[data-slot="mydash-page"]')
      const matrix = root.locator('[data-slot="mydash-widget"][data-type="team_matrix"]')
      await expect(matrix.locator('[data-slot="mydash-matrix-card"]').first()).toBeAttached({ timeout: 20_000 })
      // Geniş kapta matris, dar kapta takım kartları (yatay kaydırma yok)
      if (vp.width >= 1024) {
        await expect(matrix.locator('[data-slot="mydash-matrix"]')).toBeVisible()
        await expect(matrix.locator('[data-slot="mydash-matrix-cards"]')).toBeHidden()
      } else {
        await expect(matrix.locator('[data-slot="mydash-matrix-cards"]')).toBeVisible()
        await expect(matrix.locator('[data-slot="mydash-matrix"]')).toBeHidden()
      }
      await expect(matrix).toContainText(LONG_TEAM)
      await expect(root.locator('[data-slot="mydash-widget"][data-type="service_grid"] [data-slot="mydash-grid-service"]').first()).toBeVisible()
      await expect(root.locator('[data-slot="mydash-widget"][data-type="type_heatmap"] [data-slot="mydash-heat-cell"]')).toHaveCount(6)   // 6 tür (veritabanı sorgusu dahil; izlemesi olmayan tür gizli)
      await page.waitForTimeout(300)
      expect(await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth), 'yatay taşma').toBeLessThanOrEqual(1)
      expect(await page.evaluate(clipped, '[data-slot="mydash-page"]'), 'kırpılan metin').toEqual([])
      const overflow = await page.evaluate(() => [...document.querySelectorAll('[data-slot="mydash-widget"]')]
        .filter((w) => w.scrollWidth > w.clientWidth + 1).map((w) => w.getAttribute('data-type')))
      expect(overflow, 'kutu içi taşma').toEqual([])
      if (vp.touch) expect(await page.evaluate(smallTargets, '[data-slot="mydash-page"]'), 'küçük hedef').toEqual([])
      expect(await page.evaluate(() => [...document.querySelectorAll('[data-slot="mydash-page"] [data-link="true"]')]
        .filter((b) => !b.hasAttribute('data-slot') || getComputedStyle(b).borderTopWidth !== '0px').map((b) => b.textContent.slice(0, 30))), 'kenarlıklı bağlantı').toEqual([])
      await page.screenshot({ path: `test-results/mydash-grids-${vp.name}.png`, fullPage: true })
      // Hücre tıklaması süzülmüş İzleme Panosu'nu açar
      await root.locator('[data-slot="mydash-widget"][data-type="type_heatmap"] [data-slot="mydash-heat-cell"][data-type="http"] button').click()
      await expect(page).toHaveURL(/tab=monitoring/)
      await expect(page).toHaveURL(/mo_type=http/)
    })

    test('2026-10-13: renkli panel duvarı — 14 tek göstergeli panel; renkli zemin, kesilme / taşma yok, hedefler ≥ 40 px', async ({ page }) => {
      test.setTimeout(120_000)
      await mock(page, { noc: true })
      await page.goto('/?tab=mydash')
      const root = page.locator('[data-slot="mydash-page"]')
      await expect(root.locator('[data-slot="mydash-widget"]')).toHaveCount(7, { timeout: 20_000 })
      await page.locator('[data-slot="mydash-edit"]').click()
      await page.locator('[data-slot="mydash-add"]').click()
      await expect(page.locator('[data-slot="mydash-catalog-group"][data-group="stats"]')).toBeVisible()
      await page.locator('[data-slot="mydash-preset-stat-apply"]').click()
      await page.getByRole('dialog', { name: /Apply the colour panel wall|Renkli panel duvarı uygulansın/ })
        .getByRole('button', { name: /^(Apply this layout|Bu düzeni uygula)$/ }).click()
      await expect.poll(() => saved.at(-1)?.dashboard?.widgets?.length).toBe(14)
      await page.locator('[data-slot="mydash-edit"]').click()
      await expect(root.locator('[data-slot="mydash-widget"][data-type^="stat_"]')).toHaveCount(14)
      // Kritik alarm kırmızı, 30 gün turuncu, 7 gün kırmızı; renkli zeminli paneller
      await expect(root.locator('[data-slot="mydash-widget"][data-type="stat_alarms_critical"]')).toHaveAttribute('data-stat', 'on')
      await expect(root.locator('[data-slot="mydash-widget"][data-type="stat_alarms_critical"]')).toHaveAttribute('data-tone', 'danger')
      await expect(root.locator('[data-slot="mydash-widget"][data-type="stat_certs_month"]')).toHaveAttribute('data-tone', 'warning')
      await page.waitForTimeout(300)
      expect(await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth), 'yatay taşma').toBeLessThanOrEqual(1)
      expect(await page.evaluate(clipped, '[data-slot="mydash-page"]'), 'kırpılan metin').toEqual([])
      const overflow = await page.evaluate(() => [...document.querySelectorAll('[data-slot="mydash-widget"]')]
        .filter((w) => w.scrollWidth > w.clientWidth + 1).map((w) => w.getAttribute('data-type')))
      expect(overflow, 'kutu içi taşma').toEqual([])
      if (vp.touch) expect(await page.evaluate(smallTargets, '[data-slot="mydash-page"]'), 'küçük hedef').toEqual([])
      await page.screenshot({ path: `test-results/mydash-statwall-${vp.name}.png`, fullPage: true })
      await root.locator('[data-slot="mydash-widget"][data-type="stat_certs_month"] [data-slot="mydash-stat"]').click()
      await expect(page).toHaveURL(/c_win=30/)
    })

    test('2026-11-14: zaman serisi kutuları — alarm eğilimi, favorilerin yanıt süresi, 7 günlük erişilebilirlik; taşma / kesilme yok, hedefler ≥ 40 px', async ({ page }) => {
      test.setTimeout(120_000)
      await mock(page, { dashboard: SERIES_DASHBOARD, favorites: SERIES_FAVORITES })
      await page.goto('/?tab=mydash')
      const root = page.locator('[data-slot="mydash-page"]')
      const trend = root.locator('[data-slot="mydash-widget"][data-type="alert_trend"]')
      const avail = root.locator('[data-slot="mydash-widget"][data-type="availability_week"]')
      const fav = root.locator('[data-slot="mydash-widget"][data-type="fav_response"]')
      // Alarm eğilimi: 24 saatlik kovalar, seyrek eksen etiketleri birbirine değmez ve grafiğin içinde kalır
      await expect(trend.locator('[data-slot="mydash-trend-col"]')).toHaveCount(24, { timeout: 20_000 })
      await expect(trend.locator('[data-slot="mydash-trend-opened"]')).toBeVisible()
      // Erişilebilirlik: hedefin altında (turuncu), değer göstergenin içinde
      await expect(avail).toHaveAttribute('data-tone', 'warning')
      await expect(avail.locator('[data-slot="mydash-avail-value"]')).toContainText('99')
      // Favoriler: süre ölçen 4 favori (alan adı kaydı listelenmez, notu var); hata veren önde; uzun ad sarar
      await expect(fav.locator('[data-slot="mydash-fav-row"]')).toHaveCount(4)
      await expect(fav.locator('[data-slot="mydash-fav-row"]').first()).toContainText('Çekirdek yönlendirici')
      await expect(fav).toContainText(LONG_MONITOR)
      await expect(fav.locator('[data-slot="mydash-fav-skipped"]')).toBeVisible()
      await expect(fav).toHaveAttribute('data-tone', 'danger')
      // tür başına tek istek, yalnız favori kimlikleriyle; alan adı kaydı istenmez
      expect([...new Set(seriesCalls.filter((c) => c.startsWith('spark:')))].sort()).toEqual(['spark:dns:13', 'spark:http:11,14', 'spark:ping:12'])
      await page.waitForTimeout(300)

      const measure = async (label) => {
        expect(await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth), `${label}: yatay taşma`).toBeLessThanOrEqual(1)
        expect(await page.evaluate(clipped, '[data-slot="mydash-page"]'), `${label}: kırpılan metin`).toEqual([])
        const overflow = await page.evaluate(() => [...document.querySelectorAll('[data-slot="mydash-widget"]')]
          .filter((w) => w.scrollWidth > w.clientWidth + 1).map((w) => w.getAttribute('data-type')))
        expect(overflow, `${label}: kutu içi taşma`).toEqual([])
        if (vp.touch) expect(await page.evaluate(smallTargets, '[data-slot="mydash-page"]'), `${label}: küçük hedef`).toEqual([])
        // Çizimler kartın içinde: eksen etiketleri çarpışmaz / taşmaz, mini grafik ve gösterge kutudan çıkmaz
        const geo = await page.evaluate(() => {
          const out = []
          const chart = document.querySelector('[data-slot="mydash-trend-chart"]')
          if (chart) {
            const cr = chart.getBoundingClientRect()
            const ticks = [...chart.querySelectorAll('[data-slot="mydash-trend-tick"]')].map((el) => el.getBoundingClientRect())
            ticks.forEach((r, i) => {
              if (r.left < cr.left - 1 || r.right > cr.right + 1) out.push(`etiket ${i} grafiğin dışında`)
              if (i > 0 && r.left < ticks[i - 1].right + 2) out.push(`etiket ${i} öncekine değiyor`)
            })
            if (!ticks.length) out.push('eksen etiketi yok')
          }
          for (const sel of ['[data-slot="mydash-spark"]', '[data-slot="mydash-gauge"]', '[data-slot="mydash-avail-value"]', '[data-slot="mydash-fav-last"]']) {
            for (const el of document.querySelectorAll(sel)) {
              const card = el.closest('[data-slot="card"]').getBoundingClientRect()
              const r = el.getBoundingClientRect()
              if (r.width === 0 || r.left < card.left - 1 || r.right > card.right + 1 || r.bottom > card.bottom + 1) out.push(`${sel} kartın dışında`)
              // Mini grafik kendi boyutunda (düğme içindeki svg kuralı 16 px'e indirmesin)
              if (sel.includes('spark') && (r.width < 80 || r.height < 24)) out.push(`mini grafik küçülmüş ${Math.round(r.width)}x${Math.round(r.height)}`)
            }
          }
          // Gösterge sayısı yayın dışına taşmaz
          const g = document.querySelector('[data-slot="mydash-gauge"]')?.getBoundingClientRect()
          const v = document.querySelector('[data-slot="mydash-avail-value"]')?.getBoundingClientRect()
          if (g && v && (v.left < g.left - 1 || v.right > g.right + 1 || v.top < g.top - 1)) out.push('gösterge değeri yayın dışında')
          return out
        })
        expect(geo, `${label}: çizim yerleşimi`).toEqual([])
      }
      await measure('24 saat')
      expect(await page.evaluate(() => [...document.querySelectorAll('[data-slot="mydash-page"] [data-link="true"]')]
        .filter((b) => !b.hasAttribute('data-slot') || getComputedStyle(b).borderTopWidth !== '0px').map((b) => b.textContent.slice(0, 30))), 'kenarlıklı bağlantı').toEqual([])

      // Dönem değişimi: 7 gün (günlük kovalar); seçim tarayıcıda saklanır
      await trend.locator('[data-slot="mydash-trend-range"]').getByRole('radio', { name: /^(7 days|7 gün)$/ }).click()
      await expect(trend.locator('[data-slot="mydash-trend-col"]')).toHaveCount(7)
      await expect(trend.locator('[data-slot="mydash-trend-tick"]')).toHaveCount(7)
      expect(seriesCalls).toContain('trend:7d')
      expect(await page.evaluate(() => localStorage.getItem('sm.mydash.trend'))).toBe('7d')
      await page.waitForTimeout(200)
      await measure('7 gün')

      // Düzenleme kipi: araç çubukları dahil dokunmatik hedefler; erişilebilirlik kutusunda renkli panel düğmesi var, diğer ikisinde yok
      await page.locator('[data-slot="mydash-edit"]').click()
      await expect(root.locator('[data-slot="mydash-widget-tools"]')).toHaveCount(3)
      await expect(avail.locator('[data-slot="mydash-style"]')).toBeVisible()
      await expect(trend.locator('[data-slot="mydash-style"]')).toHaveCount(0)
      await expect(fav.locator('[data-slot="mydash-style"]')).toHaveCount(0)
      if (vp.touch) expect(await page.evaluate(smallTargets, '[data-slot="mydash-page"]'), 'küçük hedef (düzenleme)').toEqual([])
      // "Kutu ekle" kaldırılan kutuyu adıyla yeniden sunar; eklenince sona gelir ve verisiyle dolar. Telefonda (P-C) "kaldır" kutuyu
      // yalnız telefonda gizler — gizlenenler bölümündeki "Telefonda göster" geri getirir
      await fav.locator('[data-slot="mydash-remove"]').click()
      await expect(root.locator('[data-slot="mydash-widget"]')).toHaveCount(2)
      if (vp.width < 768) {
        const hiddenFav = root.locator('[data-slot="mydash-phone-hidden-item"][data-type="fav_response"]')
        await expect(hiddenFav).toContainText(/Favourites: response time|Favorilerin yanıt süresi/)
        await hiddenFav.locator('[data-slot="mydash-phone-show"]').click()
        await expect.poll(() => saved.at(-1)?.dashboard?.phoneWidgets?.at(-1)).toBe('fav-response')
        expect(saved.at(-1).dashboard.widgets.map((w) => w.type)).toEqual(['alert_trend', 'availability_week', 'fav_response'])
      } else {
        await page.locator('[data-slot="mydash-add"]').click()
        const item = page.locator('[data-slot="mydash-catalog-item"][data-type="fav_response"]')
        await expect(item).toBeVisible()
        await expect(item).toContainText(/Favourites: response time|Favorilerin yanıt süresi/)
        await item.getByRole('button').click()
        await expect.poll(() => saved.at(-1)?.dashboard?.widgets?.map((w) => w.type)).toEqual(['alert_trend', 'availability_week', 'fav_response'])
        await page.keyboard.press('Escape')
      }
      await page.locator('[data-slot="mydash-edit"]').click()
      await expect(fav.locator('[data-slot="mydash-fav-row"]')).toHaveCount(4)
      // Tam sayfa görüntüsü dokunmatik ölçümlerden SONRA (fullPage dokunmatik öykünmeyi sıfırlar)
      await page.screenshot({ path: `test-results/mydash-series-${vp.name}.png`, fullPage: true })
      // Sayı Alarm Geçmişi'ni dönem başlangıcıyla açar
      await trend.locator('[data-slot="mydash-trend-closed"]').click()
      await expect(page).toHaveURL(/tab=alerthistory/)
      await expect(page).toHaveURL(/view=closed/)
      await expect(page).toHaveURL(/from=\d{4}-\d\d-\d\dT/)
    })

    test('TV kipi ekranı kaplar, sayfalar döner, Esc ile kapanır', async ({ page }) => {
      test.setTimeout(120_000)
      const dashboard = { v: 1, widgets: [
        { id: 'alerts-open', type: 'alerts_open', size: 'md' }, { id: 'monitor-health', type: 'monitor_health', size: 'md' },
        { id: 'status-services', type: 'status_services', size: 'lg' }, { id: 'oncall', type: 'oncall', size: 'sm' },
        { id: 'watchdog', type: 'watchdog', size: 'sm' }, { id: 'data-quality', type: 'data_quality', size: 'sm' },
        { id: 'cert-expiring', type: 'cert_expiring', size: 'sm' }, { id: 'activity', type: 'activity', size: 'md' }] }
      await mock(page, { dashboard })
      await page.goto('/?tab=mydash')
      await expect(page.locator('[data-slot="mydash-widget"]')).toHaveCount(8, { timeout: 20_000 })
      await page.locator('[data-slot="mydash-tv-open"]').click()
      const tv = page.locator('[data-slot="mydash-tv"]')
      await expect(tv).toBeVisible()
      await expect(page).toHaveURL(/md_tv=1/)
      const box = await tv.boundingBox()
      expect(Math.round(box.width)).toBe(vp.width)
      expect(Math.round(box.height)).toBe(vp.height)
      const pages = Number(await tv.getAttribute('data-pages'))
      expect(pages).toBeGreaterThan(1)
      await expect(tv.locator('[data-slot="mydash-tv-page"]:visible [data-slot="mydash-widget"]').first()).toBeVisible()
      // 2026-10-13: TV'de renkli paneller varsayılan (büyük sayısı olan kutular); düğmeyle ayrıntılıya döner
      await expect(tv.locator('[data-slot="mydash-widget"][data-stat="on"]').first()).toBeVisible()
      expect(await page.evaluate(clipped, '[data-slot="mydash-tv"]'), 'TV kırpılan metin').toEqual([])
      if (vp.touch) expect(await page.evaluate(smallTargets, '[data-slot="mydash-tv-bar"]'), 'TV küçük hedef').toEqual([])
      await page.screenshot({ path: `test-results/mydash-tv-${vp.name}.png` })
      await tv.locator('[data-slot="mydash-tv-next"]').click()
      await expect(tv).toHaveAttribute('data-page', '2')
      await expect(tv.locator('[data-slot="mydash-tv-page"][data-index="1"]')).toBeVisible()
      await expect(tv.locator('[data-slot="mydash-tv-page"][data-index="0"]')).toBeHidden()
      // Denetimler hareketsizlikte gizlenir, dokunuş/fare geri getirir
      await page.waitForTimeout(4500)
      await expect(tv).toHaveAttribute('data-controls', 'hidden')
      await page.mouse.move(vp.width / 2, vp.height / 2)
      await expect(tv).toHaveAttribute('data-controls', 'shown')
      await tv.locator('[data-slot="mydash-tv-panels"]').click()
      await expect(tv.locator('[data-slot="mydash-widget"][data-stat="on"]')).toHaveCount(0)
      await tv.locator('[data-slot="mydash-tv-panels"]').click()
      await expect(tv.locator('[data-slot="mydash-tv-page"][data-active="true"] [data-slot="mydash-widget"][data-stat="on"]').first()).toBeVisible()
      await page.keyboard.press('Escape')
      await expect(tv).toHaveCount(0)
      await expect(page).not.toHaveURL(/md_tv=1/)
    })
  })
}

// Duvar ekranı (1920×1080): her sayfa ekrana sığar — kaydırma gerekmez (duvarda kimse kaydırmaz), metin kesilmez.
test.describe('Panom TV — 1920×1080 duvar ekranı', () => {
  test.use({ viewport: { width: 1920, height: 1080 } })
  test('her sayfa kaydırmasız sığar', async ({ page }) => {
    test.setTimeout(120_000)
    const dashboard = { v: 1, widgets: [
      { id: 'alerts-open', type: 'alerts_open', size: 'md' }, { id: 'cert-expiring', type: 'cert_expiring', size: 'sm' },
      { id: 'oncall', type: 'oncall', size: 'sm' }, { id: 'monitor-health', type: 'monitor_health', size: 'md' },
      { id: 'storms', type: 'storms', size: 'sm' }, { id: 'watchdog', type: 'watchdog', size: 'sm' },
      { id: 'status-services', type: 'status_services', size: 'lg' }, { id: 'data-quality', type: 'data_quality', size: 'sm' },
      { id: 'activity', type: 'activity', size: 'md' }, { id: 'team-matrix', type: 'team_matrix', size: 'lg' },
      { id: 'service-grid', type: 'service_grid', size: 'md' }, { id: 'type-heatmap', type: 'type_heatmap', size: 'sm' },
      // Zaman serisi kutuları (2026-11-14): eğilim ve favoriler ayrıntılı kutu, erişilebilirlik tek hücrelik renkli panel
      { id: 'alert-trend', type: 'alert_trend', size: 'md' }, { id: 'fav-response', type: 'fav_response', size: 'md' },
      { id: 'availability-week', type: 'availability_week', size: 'sm' }] }
    await mock(page, { dashboard, favorites: SERIES_FAVORITES })
    await page.goto('/?tab=mydash&md_tv=1')
    const tv = page.locator('[data-slot="mydash-tv"]')
    await expect(tv.locator('[data-slot="mydash-widget"]').first()).toBeVisible({ timeout: 20_000 })
    await expect(tv.locator('[data-slot="mydash-widget-foot"]').first()).toBeVisible()
    // Üç kutu da TV'de çizilir: eğilim grafiğiyle, favoriler satırlarıyla (tıklanmaz), erişilebilirlik renkli panel olarak
    await expect(tv.locator('[data-slot="mydash-widget"][data-type="alert_trend"] [data-slot="mydash-trend-col"]')).toHaveCount(24)
    await expect(tv.locator('[data-slot="mydash-widget"][data-type="alert_trend"] [data-slot="mydash-trend-range"]')).toHaveCount(0)
    await expect(tv.locator('[data-slot="mydash-widget"][data-type="fav_response"] [data-slot="mydash-fav-row"]')).toHaveCount(3)   // TV: orta kutu 3 satır
    await expect(tv.locator('[data-slot="mydash-widget"][data-type="availability_week"]')).toHaveAttribute('data-stat', 'on')
    await expect(tv.locator('[data-slot="mydash-widget"][data-type="alert_trend"] [data-link="true"], [data-slot="mydash-widget"][data-type="fav_response"] [data-link="true"]')).toHaveCount(0)
    const pages = Number(await tv.getAttribute('data-pages'))
    for (let i = 0; i < pages; i++) {
      await expect(tv).toHaveAttribute('data-page', String(i + 1))
      await page.waitForTimeout(250)
      // Görsel sığma: etkin sayfanın (ölçekli) alt kenarı ekranın içinde; ölçek okunur sınırın üstünde
      const fit = await page.evaluate(() => {
        const m = document.querySelector('[data-slot="mydash-tv"] main')
        const g = m.querySelector('[data-slot="mydash-tv-page"][data-active="true"]')
        return { over: Math.round(g.getBoundingClientRect().bottom - m.getBoundingClientRect().bottom), scale: Number(m.getAttribute('data-fit')) }
      })
      expect(fit.over, `sayfa ${i + 1} taşıyor`).toBeLessThanOrEqual(1)
      expect(fit.scale, `sayfa ${i + 1} çok küçültüldü`).toBeGreaterThanOrEqual(0.85)
      expect(await page.evaluate(clipped, '[data-slot="mydash-tv"]'), 'kırpılan metin').toEqual([])
      await page.screenshot({ path: `test-results/mydash-tv-1080-p${i + 1}.png` })
      if (i < pages - 1) await tv.locator('[data-slot="mydash-tv-next"]').click()
    }
  })
})

// TV yoğunluğu (2026-10-13, kullanıcı isteği: "TV modunda bir ekranda daha fazla kutu; büyüklüğü ona göre; boş alanlar
// kullanılsın"): 1920 × 1080'de 14 renkli panel varsayılan "Sık"ta TEK ekrana sığar (eski düzende iki sayfa), "Rahat" iki
// sayfa, "Çok sık" tek; az kutulu sayfa ekranı doldurur; yazılar hücreyle ölçeklenir, kesilmez, taşmaz.
test.describe('Panom TV — yoğunluk 1920×1080', () => {
  test.use({ viewport: { width: 1920, height: 1080 } })
  test('daha çok kutu tek ekranda; seyrek sayfa ekranı doldurur; okunur yazı', async ({ page }) => {
    test.setTimeout(120_000)
    const dashboard = { v: 1, widgets: STAT_DEFS.map((d) => ({ id: d.type.replace(/_/g, '-'), type: d.type, size: 'sm' })) }
    await mock(page, { dashboard, noc: true })
    await page.goto('/?tab=mydash&md_tv=1')
    const tv = page.locator('[data-slot="mydash-tv"]')
    await expect(tv.locator('[data-slot="mydash-widget"][data-stat="on"]').first()).toBeVisible({ timeout: 20_000 })
    await expect(tv.locator('[data-slot="mydash-tv-density"]')).toHaveValue('compact')
    await expect(tv).toHaveAttribute('data-pages', '1')
    const active = tv.locator('[data-slot="mydash-tv-page"][data-active="true"]')
    await expect(active.locator('[data-slot="mydash-widget"]')).toHaveCount(14)
    await page.waitForTimeout(400)
    const check = async (label) => {
      const r = await page.evaluate(() => {
        const m = document.querySelector('[data-slot="mydash-tv"] main')
        const g = m.querySelector('[data-slot="mydash-tv-page"][data-active="true"]')
        const mr = m.getBoundingClientRect()
        const cs = getComputedStyle(m)
        const innerBottom = mr.bottom - parseFloat(cs.paddingBottom)
        const values = [...g.querySelectorAll('[data-slot="mydash-stat-value"]')].map((v) => parseFloat(getComputedStyle(v).fontSize))
        const outside = [...g.querySelectorAll('[data-slot="mydash-widget"]')]
          .filter((w) => { const b = w.getBoundingClientRect(); return b.bottom > innerBottom + 1 || b.right > mr.right + 1 }).length
        const overflow = [...g.querySelectorAll('[data-slot="mydash-widget"] [data-slot="card"]')]
          .filter((c) => c.scrollHeight > c.clientHeight + 1 || c.scrollWidth > c.clientWidth + 1)
          .map((c) => `${c.closest('[data-slot="mydash-widget"]').getAttribute('data-type')} ${c.scrollHeight}/${c.clientHeight}`)
        return { fit: Number(m.getAttribute('data-fit')), gap: Math.round(innerBottom - g.getBoundingClientRect().bottom),
          minFont: Math.min(...values), outside, overflow }
      })
      expect(r.fit, `${label}: ölçeklenmedi`).toBe(1)
      expect(r.outside, `${label}: ekran dışında kutu`).toBe(0)
      expect(r.overflow, `${label}: kart içi taşma`).toEqual([])
      expect(r.gap, `${label}: sayfa ekranı doldurur (alt boşluk)`).toBeLessThanOrEqual(24)
      expect(r.minFont, `${label}: değer okunur`).toBeGreaterThanOrEqual(28)
      expect(await page.evaluate(clipped, '[data-slot="mydash-tv"]'), `${label}: kırpılan metin`).toEqual([])
    }
    await check('Sık')
    await page.screenshot({ path: 'test-results/mydash-tv-density-compact.png' })

    await tv.locator('[data-slot="mydash-tv-density"]').selectOption('comfortable')
    await expect(tv).toHaveAttribute('data-pages', '2')
    await expect(tv).toHaveAttribute('data-page', '1')
    await page.waitForTimeout(300)
    await check('Rahat s1')
    await tv.locator('[data-slot="mydash-tv-next"]').click()
    await expect(tv).toHaveAttribute('data-page', '2')
    // Son sayfadaki 6 panel 4 × 2 ızgarada iki boş hücre bırakmaz — kendi ızgarası (3 × 2) ekranı doldurur
    await expect(tv.locator('[data-slot="mydash-tv-page"][data-active="true"]')).toHaveAttribute('data-cols', '3')
    await page.waitForTimeout(300)
    await check('Rahat s2')
    await page.screenshot({ path: 'test-results/mydash-tv-density-comfortable-p2.png' })

    await tv.locator('[data-slot="mydash-tv-density"]').selectOption('dense')
    await expect(tv).toHaveAttribute('data-pages', '1')
    await page.waitForTimeout(300)
    await check('Çok sık')
    expect(await page.evaluate(() => JSON.parse(localStorage.getItem('sm.mydash.tv')).density)).toBe('dense')
  })
})

// Küçük duvar ekranları (inceleme 2026-10-13): Çok sık / Sık yoğunlukta 1366 × 768 ve 1280 × 720'de uzun alt satırlı paneller
// (bakım, olaylar, izleme sağlığı) dahil HİÇBİR kart taşmaz / kırpılmaz, sayfa küçültülmez; panel hücresinde liste gövdesi yok.
const WALL_TITLE = 'Ödeme ve Kart Kanalı Kritik Alarmları (Mobil + İnternet Şb.)'
for (const vp of [{ width: 1366, height: 768 }, { width: 1280, height: 720 }, { width: 1440, height: 900, failAlerts: true }]) {
  test.describe(`Panom TV — küçük duvar ${vp.width}×${vp.height}`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height } })
    test('Çok sık ve Sık: taşma, kırpılma, küçültme yok', async ({ page }) => {
      test.setTimeout(120_000)
      const extra = ['maintenance', 'incidents_open', 'monitor_health', 'noc_light', 'storms', 'data_quality']
      // Kişiselleştirme (P-C inceleme 2026-12-24): 60 karakterlik özel başlık + eşik notu taşan küçük hücreye de sığmalı
      expect([...WALL_TITLE].length).toBe(60)
      const personal = (d) => (d.type === 'stat_alarms_critical' ? { title: WALL_TITLE, thresholds: { warn: 2, crit: 5 } } : {})
      const dashboard = { v: 1, widgets: [
        ...STAT_DEFS.map((d) => ({ id: d.type.replace(/_/g, '-'), type: d.type, size: 'sm', ...personal(d) })),
        ...extra.map((type) => ({ id: type.replace(/_/g, '-'), type, size: 'md' })),
      ] }
      await mock(page, { dashboard, noc: true })
      // 1440 × 900: alarm özeti ilk yüklemede 500 — panel hücrelerinde hata durumu da sığmalı (inceleme 2026-10-13)
      if (vp.failAlerts) {
        await page.route((u) => new URL(u).pathname === '/api/me/open-alerts', (route) => route.fulfill({
          status: 500, contentType: 'application/json', body: JSON.stringify({ success: false, code: 'INTERNAL', error: 'Sunucu şu an yanıt vermiyor; birkaç dakika sonra yeniden deneyin.' }),
        }))
      }
      await page.addInitScript(() => { try { localStorage.setItem('sm.mydash.tv', JSON.stringify({ interval: 0, panels: 'stat', density: 'dense' })) } catch { /* yok */ } })
      await page.goto('/?tab=mydash&md_tv=1')
      const tv = page.locator('[data-slot="mydash-tv"]')
      await expect(tv.locator('[data-slot="mydash-widget"]').first()).toBeVisible({ timeout: 20_000 })
      for (const density of ['dense', 'compact']) {
        await tv.locator('[data-slot="mydash-tv-density"]').selectOption(density)
        const pages = Number(await tv.getAttribute('data-pages'))
        let customSeen = 0
        for (let i = 0; i < pages; i++) {
          await expect(tv).toHaveAttribute('data-page', String(i + 1))
          await page.waitForTimeout(350)
          const r = await page.evaluate(() => {
            const m = document.querySelector('[data-slot="mydash-tv"] main')
            const g = m.querySelector('[data-slot="mydash-tv-page"][data-active="true"]')
            // Dikdörtgen denetimi: kartın HER görünür öğesi kartın içinde (scrollHeight, içeriğin alt satırla çakışmasını görmez)
            const over = []
            for (const c of g.querySelectorAll('[data-slot="mydash-widget"] [data-slot="card"]')) {
              const cr = c.getBoundingClientRect()
              const bad = [...c.querySelectorAll('*')].filter((el) => {
                if (el.closest('.sr-only')) return false
                const r = el.getBoundingClientRect()
                return r.width > 0 && r.height > 0 && (r.bottom > cr.bottom + 1 || r.right > cr.right + 1 || r.top < cr.top - 1)
              })
              if (bad.length) over.push(`${c.closest('[data-slot="mydash-widget"]').getAttribute('data-type')} ${bad[0].tagName}`)
            }
            const listInCell = [...g.querySelectorAll('[data-slot="mydash-widget"]')]
              .filter((w) => w.querySelector('[data-slot="card"]')?.style.containerType === 'size'
                && w.querySelector('[data-slot="mydash-widget-body"]:not([data-placeholder]) ul, [data-slot="mydash-widget-body"]:not([data-placeholder]) table'))
              .map((w) => w.getAttribute('data-type'))
            return { fit: Number(m.getAttribute('data-fit')), clipped: m.hasAttribute('data-clipped'), over, listInCell }
          })
          const label = `${density} s${i + 1}`
          expect(r.over, `${label}: kart taşması`).toEqual([])
          expect(r.listInCell, `${label}: panel hücresinde liste`).toEqual([])
          expect(r.clipped, `${label}: sayfa kayıyor`).toBe(false)
          expect(r.fit, `${label}: çok küçültüldü`).toBeGreaterThanOrEqual(0.85)
          expect(await page.evaluate(clipped, '[data-slot="mydash-tv"]'), `${label}: kırpılan metin`).toEqual([])
          if (i === 0) await page.screenshot({ path: `test-results/mydash-tv-small-${vp.width}-${density}.png` })
          if (vp.failAlerts && i === 0) await expect(tv.locator('[data-slot="mydash-widget-failed"][data-short="true"]').first()).toBeVisible()
          // Özel başlıklı kutu bu sayfadaysa: başlığı tam (kırpma / taşma denetimi yukarıda), eşik notu görünür
          const custom = tv.locator('[data-slot="mydash-tv-page"][data-active="true"] [data-slot="mydash-widget"][data-type="stat_alarms_critical"]')
          if (await custom.count()) {
            customSeen += 1
            await expect(custom.locator('[data-slot="mydash-widget-title"]')).toContainText(WALL_TITLE)
            if (!vp.failAlerts) await expect(custom.locator('[data-slot="mydash-stat-thresholds"]')).toBeVisible()
          }
          if (i < pages - 1) await tv.locator('[data-slot="mydash-tv-next"]').click()
        }
        expect(customSeen, `${density}: özel başlıklı kutu çizilmedi`).toBe(1)
      }
    })
  })
}

// Zaman serisi kutuları küçük duvar ekranlarında (2026-11-14): eğilim ve favoriler AYRINTILI kutudur (tek hücreye inmez) —
// sıkı TV düzeniyle ~300 px'lik hücreye sığmalı: hiçbir öğe kartının dışına taşmaz, sayfa okunmaz ölçüde küçültülmez, kaymaz.
for (const vp of [{ width: 1366, height: 768 }, { width: 1280, height: 720 }]) {
  test.describe(`Panom TV — zaman serisi küçük duvar ${vp.width}×${vp.height}`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height } })
    test('eğilim + favoriler + erişilebilirlik: taşma, kırpılma, aşırı küçültme yok', async ({ page }) => {
      test.setTimeout(120_000)
      const dashboard = { v: 1, widgets: [
        { id: 'alert-trend', type: 'alert_trend', size: 'md' }, { id: 'availability-week', type: 'availability_week', size: 'sm' },
        { id: 'fav-response', type: 'fav_response', size: 'md' }, { id: 'alerts-open', type: 'alerts_open', size: 'md' },
        { id: 'monitor-health', type: 'monitor_health', size: 'md' }, { id: 'cert-expiring', type: 'cert_expiring', size: 'sm' }] }
      await mock(page, { dashboard, favorites: SERIES_FAVORITES })
      await page.addInitScript(() => { try { localStorage.setItem('sm.mydash.tv', JSON.stringify({ interval: 0, panels: 'stat', density: 'compact' })) } catch { /* yok */ } })
      await page.goto('/?tab=mydash&md_tv=1')
      const tv = page.locator('[data-slot="mydash-tv"]')
      await expect(tv.locator('[data-slot="mydash-widget"][data-type="alert_trend"] [data-slot="mydash-trend-col"]')).toHaveCount(24, { timeout: 20_000 })
      await expect(tv.locator('[data-slot="mydash-widget"][data-type="fav_response"] [data-slot="mydash-fav-row"]')).toHaveCount(3)
      for (const panels of ['stat', 'detail']) {
        if (panels === 'detail') {
          // Ayrıntılı görünüm: erişilebilirlik de gösterge olarak çizilir (liste / ölçüm satırı yok). Küçük ekranda kutu başka
          // sayfaya düşebilir (tüm sayfalar DOM'da kalır) — görünürlük değil, çizilmiş olması denetlenir; yerleşim aşağıda sayfa sayfa
          await tv.locator('[data-slot="mydash-tv-panels"]').click()
          const detail = tv.locator('[data-slot="mydash-widget"][data-type="availability_week"]')
          await expect(detail.locator('[data-slot="mydash-gauge"]')).toBeAttached()
          await expect(detail.locator('[data-slot="mydash-avail-worst"], [data-slot="mydash-avail-measured"]')).toHaveCount(0)
        }
        const pages = Number(await tv.getAttribute('data-pages'))
        for (let i = 0; i < pages; i++) {
          await expect(tv).toHaveAttribute('data-page', String(i + 1))
          await page.waitForTimeout(350)
          const r = await page.evaluate(() => {
            const m = document.querySelector('[data-slot="mydash-tv"] main')
            const g = m.querySelector('[data-slot="mydash-tv-page"][data-active="true"]')
            const over = []
            for (const c of g.querySelectorAll('[data-slot="mydash-widget"] [data-slot="card"]')) {
              const cr = c.getBoundingClientRect()
              const bad = [...c.querySelectorAll('*')].filter((el) => {
                if (el.closest('.sr-only')) return false
                const b = el.getBoundingClientRect()
                return b.width > 0 && b.height > 0 && (b.bottom > cr.bottom + 1 || b.right > cr.right + 1 || b.top < cr.top - 1 || b.left < cr.left - 1)
              })
              if (bad.length) over.push(`${c.closest('[data-slot="mydash-widget"]').getAttribute('data-type')} ${bad[0].tagName}.${bad[0].getAttribute('data-slot') || ''}`)
            }
            // Eğilim çubukları gerçekten çizildi (esnek yükseklik yüzde yüksekliği sıfırlamadı)
            const bars = [...g.querySelectorAll('[data-slot="mydash-trend-col"][data-opened="4"] span')].map((b) => Math.round(b.getBoundingClientRect().height))
            return { fit: Number(m.getAttribute('data-fit')), clipped: m.hasAttribute('data-clipped'), over, bars }
          })
          const label = `${panels} s${i + 1}`
          expect(r.over, `${label}: kart taşması`).toEqual([])
          expect(r.clipped, `${label}: sayfa kayıyor`).toBe(false)
          expect(r.fit, `${label}: çok küçültüldü`).toBeGreaterThanOrEqual(0.85)
          if (r.bars.length) expect(Math.max(...r.bars), `${label}: eğilim çubuğu çizilmedi`).toBeGreaterThanOrEqual(30)
          expect(await page.evaluate(clipped, '[data-slot="mydash-tv"]'), `${label}: kırpılan metin`).toEqual([])
          if (i === 0) await page.screenshot({ path: `test-results/mydash-tv-series-${vp.width}-${panels}.png` })
          if (i < pages - 1) await tv.locator('[data-slot="mydash-tv-next"]').click()
        }
        // Renkli panel ayarı değişince TV birinci sayfadan başlar (sayfa kümesi değişir) — sonraki tur için geri dönmek gerekmez
      }
    })
  })
}

// R3 öneri 9 (2026-12-10): kutu başına kapsam — başlıkta takım / tür çipleri sarılır, sayfa taşmaz, kapsam penceresi
// sığar; sunucu daraltmalı kutu `team` parametresiyle sorar; TV'de çipler hücreye sığar.
const SCOPED_DASHBOARD = { v: 1, widgets: [
  { id: 'w-heat', type: 'type_heatmap', size: 'md', scope: { team_ids: [5, 6], types: ['http', 'ping'] } },
  { id: 'w-alerts', type: 'alerts_open', size: 'md', scope: { team_ids: [5] } },
  { id: 'w-health', type: 'monitor_health', size: 'sm' },
] }

for (const vp of VIEWPORTS) {
  test.describe(`Panom kutu kapsamı — ${vp.name} ${vp.width}`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch })

    test('çipler sarılır, sunucu daraltması team ile, kapsam penceresi sığar ve kayıt kapsamı taşır', async ({ page }) => {
      test.setTimeout(120_000)
      await mock(page, { dashboard: SCOPED_DASHBOARD })
      await page.goto('/?tab=mydash')
      const root = page.locator('[data-slot="mydash-page"]')
      await expect(root.locator('[data-slot="mydash-widget"]')).toHaveCount(3, { timeout: 20_000 })
      const heat = root.locator('[data-slot="mydash-widget"][data-type="type_heatmap"]')
      await expect(heat.locator('[data-slot="mydash-scope-chip"]').first()).toBeVisible()
      await expect(heat.locator('[data-slot="mydash-scope-chips"]')).toContainText(LONG_TEAM)
      await expect.poll(() => seriesCalls.includes('alerts:5')).toBe(true)
      await page.waitForTimeout(300)
      expect(await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth), 'yatay taşma').toBeLessThanOrEqual(1)
      expect(await page.evaluate(clipped, '[data-slot="mydash-page"]'), 'kırpılan metin').toEqual([])
      const chipOverflow = await page.evaluate(() => [...document.querySelectorAll('[data-slot="mydash-scope-chip"]')]
        .filter((c) => c.scrollWidth > c.clientWidth + 1).map((c) => c.textContent.slice(0, 30)))
      expect(chipOverflow, 'çip kırpılması').toEqual([])

      // Düzenleme → Kapsam penceresi
      await root.locator('[data-slot="mydash-edit"]').click()
      await heat.locator('[data-slot="mydash-scope-edit"]').click()
      const dlg = page.locator('[data-slot="mydash-scope-dialog"]')
      await expect(dlg).toBeVisible()
      const box = await dlg.boundingBox()
      expect(box.x).toBeGreaterThanOrEqual(-1)
      expect(box.x + box.width).toBeLessThanOrEqual(vp.width + 1)
      if (vp.touch) expect(await page.evaluate(smallTargets, '[role="dialog"]'), 'küçük dokunma hedefi').toEqual([])
      const shell = await page.getByRole('dialog').boundingBox()
      expect(shell.x + shell.width).toBeLessThanOrEqual(vp.width + 1)
      await page.locator('[data-slot="mydash-scope-save"]').click()
      await expect(dlg).toBeHidden()
      await expect.poll(() => saved.length).toBeGreaterThan(0)
      const last = saved[saved.length - 1]
      const w = last.dashboard.widgets.find((x) => x.id === 'w-heat')
      expect(w.scope.team_ids).toEqual([5, 6])
    })
  })
}

test.describe('Panom kutu kapsamı — TV 1920×1080', () => {
  test.use({ viewport: { width: 1920, height: 1080 } })
  test('TV kutusunda kapsam çipleri hücreye sığar', async ({ page }) => {
    test.setTimeout(120_000)
    await mock(page, { dashboard: SCOPED_DASHBOARD })
    await page.goto('/?tab=mydash')
    await expect(page.locator('[data-slot="mydash-widget"]')).toHaveCount(3, { timeout: 20_000 })
    await page.locator('[data-slot="mydash-tv-open"]').click()
    const tv = page.locator('[data-slot="mydash-tv"]')
    await expect(tv).toBeVisible({ timeout: 20_000 })
    await expect(tv.locator('[data-slot="mydash-tv-page"]:visible [data-slot="mydash-scope-chip"]').first()).toBeVisible()
    const out = await page.evaluate(() => [...document.querySelectorAll('[data-slot="mydash-tv"] [data-slot="mydash-scope-chip"]')]
      .filter((c) => {
        const r = c.getBoundingClientRect()
        const card = c.closest('[data-slot="mydash-widget"]')
        const cr = card ? card.getBoundingClientRect() : null
        return c.scrollWidth > c.clientWidth + 1 || (cr && (r.right > cr.right + 1 || r.left < cr.left - 1))
      }).map((c) => c.textContent.slice(0, 30)))
    expect(out, 'TV çip taşması').toEqual([])
  })
})

// Kişiselleştirme (P-C, 2026-12-24): kutuya özel ad (uzun, sarar) + kendi renk eşiği, pano dönemi (Alarm eğilimi izler),
// yenileme sıklığı, ayrı telefon düzeni (390'da yalnız telefon sırası; TV her zaman masaüstü düzeni). Ayar penceresi sığar,
// dokunmatik hedefler ≥ 40 px, kayıt özel adı taşır.
const CUSTOM_TITLE = 'Ödeme Kanalı Kritik Alarmları (Mobil + İnternet Şubesi / Bireysel)'
const PERSONAL_DASHBOARD = { v: 1, range: '7d', refreshSec: 120, phoneWidgets: ['w-trend', 'w-crit'], widgets: [
  { id: 'w-crit', type: 'stat_alarms_critical', size: 'sm', title: CUSTOM_TITLE.slice(0, 60), thresholds: { warn: 1, crit: 5 } },
  { id: 'w-trend', type: 'alert_trend', size: 'md' },
  { id: 'w-health', type: 'monitor_health', size: 'sm' },
] }
const PERSONAL_TITLE = PERSONAL_DASHBOARD.widgets[0].title

for (const vp of VIEWPORTS) {
  test.describe(`Panom kişiselleştirme — ${vp.name} ${vp.width}`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch })

    test('özel ad + eşik, pano dönemi, yenileme, telefon düzeni; ayar penceresi sığar ve kaydeder', async ({ page }) => {
      test.setTimeout(150_000)
      await mock(page, { dashboard: PERSONAL_DASHBOARD })
      await page.goto('/?tab=mydash')
      const root = page.locator('[data-slot="mydash-page"]')
      const phone = vp.width < 768
      await expect(root.locator('[data-slot="mydash-widget"]')).toHaveCount(phone ? 2 : 3, { timeout: 20_000 })
      await expect(root).toHaveAttribute('data-layout', phone ? 'phone' : 'desktop')
      if (phone) {
        // Telefonda telefon sırası: önce Alarm eğilimi, izleme sağlığı gizli
        expect(await root.locator('[data-slot="mydash-widget"]').evaluateAll((els) => els.map((e) => e.getAttribute('data-type'))))
          .toEqual(['alert_trend', 'stat_alarms_critical'])
      }
      const crit = root.locator('[data-slot="mydash-widget"][data-type="stat_alarms_critical"]')
      await expect(crit.locator('[data-slot="mydash-widget-title"]')).toContainText(PERSONAL_TITLE)
      await expect(crit).toHaveAttribute('data-tone', 'warning')
      await expect(crit.locator('[data-slot="mydash-stat-thresholds"]')).toBeVisible()
      // Pano dönemi: Alarm eğilimi 7 günü ister ve "pano dönemini izliyor" der
      await expect.poll(() => seriesCalls.includes('trend:7d')).toBe(true)
      expect(seriesCalls.includes('trend:24h')).toBe(false)
      await expect(root.locator('[data-slot="mydash-trend-follows"]')).toBeVisible()
      await expect(root.locator('[data-slot="mydash-range"] [data-value="7d"]')).toHaveAttribute('data-state', 'on')
      await expect(root.locator('[data-slot="mydash-refresh-interval"]')).toHaveValue('120')
      await page.waitForTimeout(300)
      expect(await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth), 'yatay taşma').toBeLessThanOrEqual(1)
      expect(await page.evaluate(clipped, '[data-slot="mydash-page"]'), 'kırpılan metin').toEqual([])
      const titleOverflow = await page.evaluate(() => [...document.querySelectorAll('[data-slot="mydash-widget-title"]')].filter((n) => {
        const r = n.getBoundingClientRect()
        const card = n.closest('[data-slot="mydash-widget"]').getBoundingClientRect()
        return n.scrollWidth > n.clientWidth + 1 || r.right > card.right + 1
      }).map((n) => n.textContent.slice(0, 30)))
      expect(titleOverflow, 'başlık taşması').toEqual([])
      if (vp.touch) expect(await page.evaluate(smallTargets, '[data-slot="mydash-settings"]'), 'küçük dokunma hedefi (ayarlar)').toEqual([])

      // Düzenleme: hangi düzenin düzenlendiği söylenir; telefonda "gizle" ve gizlenenler bölümü
      await root.locator('[data-slot="mydash-edit"]').click()
      const band = root.locator('[data-slot="mydash-layout-mode"]')
      await expect(band).toHaveAttribute('data-mode', phone ? 'phone' : 'desktop')
      await expect(band).toHaveAttribute('data-separate', 'true')
      if (phone) {
        await expect(root.locator('[data-slot="mydash-phone-hidden-item"]')).toHaveCount(1)
        await expect(root.locator('[data-slot="mydash-copy-desktop"]').first()).toBeVisible()
      }
      if (vp.touch) expect(await page.evaluate(smallTargets, '[data-slot="mydash-page"]'), 'küçük dokunma hedefi (düzenleme)').toEqual([])
      expect(await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth), 'yatay taşma (düzenleme)').toBeLessThanOrEqual(1)

      // Ayar penceresi: sığar, dokunmatik hedefler, ad değişikliği kaydedilir
      await crit.locator('[data-slot="mydash-widget-settings"]').click()
      const dlg = page.getByRole('dialog')
      await expect(dlg.locator('[data-slot="mydash-wset"]')).toBeVisible()
      await expect(dlg.locator('[data-slot="mydash-wset-th-warn"]')).toHaveValue('1')
      const box = await dlg.boundingBox()
      expect(box.x).toBeGreaterThanOrEqual(-1)
      expect(box.x + box.width).toBeLessThanOrEqual(vp.width + 1)
      if (vp.touch) expect(await page.evaluate(smallTargets, '[role="dialog"]'), 'küçük dokunma hedefi (pencere)').toEqual([])
      // Kural dışı eşik → alanın altında hata, kayıt yok
      await dlg.locator('[data-slot="mydash-wset-th-crit"]').fill('abc')
      const before = saved.length
      await dlg.locator('[data-slot="mydash-wset-save"]').click()
      await expect(dlg.locator('[data-field="th.crit"]')).toContainText(/whole number|tam sayı/)
      expect(saved.length).toBe(before)
      await dlg.locator('[data-slot="mydash-wset-th-crit"]').fill('5')
      await dlg.locator('[data-slot="mydash-wset-title"]').fill('Kritik alarmlar — Ödeme')
      await dlg.locator('[data-slot="mydash-wset-save"]').click()
      await expect(dlg).toBeHidden()
      await expect.poll(() => saved.length).toBeGreaterThan(before)
      const last = saved[saved.length - 1].dashboard
      expect(last.widgets.find((x) => x.id === 'w-crit')).toMatchObject({ title: 'Kritik alarmlar — Ödeme', thresholds: { warn: 1, crit: 5 } })
      expect(last.phoneWidgets).toEqual(['w-trend', 'w-crit'])
      expect(last.range).toBe('7d')
      expect(last.refreshSec).toBe(120)
      await expect(crit.locator('[data-slot="mydash-widget-title"]')).toContainText('Kritik alarmlar — Ödeme')

      // TV her zaman masaüstü düzeni: telefonda gizlenen kutu da TV'de
      await root.locator('[data-slot="mydash-edit"]').click()
      await root.locator('[data-slot="mydash-tv-open"]').click()
      const tv = page.locator('[data-slot="mydash-tv"]')
      await expect(tv).toBeVisible({ timeout: 20_000 })
      await expect(tv.locator('[data-slot="mydash-widget"]')).toHaveCount(3)
      await expect(tv.locator('[data-slot="mydash-widget"][data-type="stat_alarms_critical"] [data-slot="mydash-widget-title"]')).toContainText('Kritik alarmlar — Ödeme')
    })
  })
}

test.describe('Panom kişiselleştirme — TV 1920×1080', () => {
  test.use({ viewport: { width: 1920, height: 1080 } })
  test('özel ad ve eşik notu TV hücresine sığar; telefon düzeni TV\'ye uygulanmaz', async ({ page }) => {
    test.setTimeout(120_000)
    await mock(page, { dashboard: PERSONAL_DASHBOARD })
    await page.goto('/?tab=mydash')
    await expect(page.locator('[data-slot="mydash-widget"]')).toHaveCount(3, { timeout: 20_000 })
    await page.locator('[data-slot="mydash-tv-open"]').click()
    const tv = page.locator('[data-slot="mydash-tv"]')
    await expect(tv).toBeVisible({ timeout: 20_000 })
    await expect(tv.locator('[data-slot="mydash-widget"]')).toHaveCount(3)
    const cell = tv.locator('[data-slot="mydash-widget"][data-type="stat_alarms_critical"]')
    await expect(cell.locator('[data-slot="mydash-widget-title"]')).toContainText(PERSONAL_TITLE)
    await expect(cell).toHaveAttribute('data-tone', 'warning')
    await page.waitForTimeout(300)
    const out = await page.evaluate(() => [...document.querySelectorAll('[data-slot="mydash-tv"] [data-slot="mydash-widget-title"], [data-slot="mydash-tv"] [data-slot="mydash-stat-thresholds"]')]
      .filter((n) => {
        const r = n.getBoundingClientRect()
        const card = n.closest('[data-slot="mydash-widget"]').getBoundingClientRect()
        return r.width > 0 && (r.right > card.right + 1 || r.left < card.left - 1 || r.bottom > card.bottom + 1)
      }).map((n) => n.textContent.slice(0, 30)))
    expect(out, 'TV hücresi taşması').toEqual([])
    expect(seriesCalls.includes('trend:7d')).toBe(true)
  })
})

// Yeni kutular (P-B, 2026-12-24): sekiz kutu gerçek uzunlukta adlarla; satırlar tıklanır, dış bağlantı yeni sekmede güvenli
// açılır, düzenlemede hızlı bağlantı eklenir ve kaydedilir. Sayfa taşmaz, metin kırpılmaz, dokunmatik hedefler ≥ 40 px.
const PB_TYPES = PB_DASHBOARD.widgets.map((w) => w.type)
for (const vp of VIEWPORTS) {
  test.describe(`Panom yeni kutular — ${vp.name} ${vp.width}`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch })

    test('sekiz kutu çizilir, sığar; hızlı bağlantı eklenir; satır tıklanır', async ({ page }) => {
      test.setTimeout(150_000)
      await mock(page, { dashboard: PB_DASHBOARD, pb: true })
      await page.goto('/?tab=mydash')
      const root = page.locator('[data-slot="mydash-page"]')
      await expect(root.locator('[data-slot="mydash-widget"]')).toHaveCount(PB_TYPES.length, { timeout: 20_000 })
      const w = (type) => root.locator(`[data-slot="mydash-widget"][data-type="${type}"]`)
      await expect(w('heartbeat_late').locator('[data-slot="mydash-hb-row"]')).toHaveCount(2)
      await expect(w('heartbeat_late')).toHaveAttribute('data-tone', 'danger')
      await expect(w('weekly_report').locator('[data-slot="mydash-wk-row"]')).toHaveCount(2)
      await expect(w('weekly_report').locator('[data-slot="mydash-wk-last"]').first()).toContainText(LONG_PERSON)
      expect(weeklyListCalls, 'haftalık kutu rapor listesini okumaz').toBe(0)
      await expect(w('renewal_plans_week').locator('[data-slot="mydash-rp-row"]')).toHaveCount(2)
      await expect(w('recent_changes').locator('[data-slot="mydash-rc-row"]')).toHaveCount(2)
      await expect(w('noisy_monitors').locator('[data-slot="mydash-nz-row"]')).toHaveCount(2)
      await expect(w('maintenance_upcoming').locator('[data-slot="mydash-mu-row"]')).toHaveCount(2)
      await expect(w('note').locator('[data-slot="mydash-note-text"]')).toContainText('Yedek iletişim')
      expect(await w('note').locator('[data-slot="mydash-note-text"]').evaluate((n) => getComputedStyle(n).whiteSpace)).toBe('pre-wrap')
      // Dış bağlantı: yeni sekme + noopener noreferrer; uygulama içi bağlantılar düğme
      const ext = w('quick_links').locator('[data-slot="mydash-ql-item"][data-kind="url"] a')
      await expect(ext).toHaveAttribute('target', '_blank')
      const rel = await ext.getAttribute('rel')
      expect(rel).toContain('noopener')
      expect(rel).toContain('noreferrer')
      await expect(w('quick_links').locator('[data-slot="mydash-ql-item"][data-kind="tab"] button')).toHaveCount(2)
      // Hiçbir kutu "bilinmiyor" iken yeşil değildir; okunan veriyle beklenen tonlar
      await expect(w('maintenance_upcoming')).not.toHaveAttribute('data-failed', 'true')
      await page.waitForTimeout(300)
      expect(await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth), 'yatay taşma').toBeLessThanOrEqual(1)
      expect(await page.evaluate(clipped, '[data-slot="mydash-page"]'), 'kırpılan metin').toEqual([])
      const overflow = await page.evaluate(() => [...document.querySelectorAll('[data-slot="mydash-widget"]')]
        .filter((el) => el.scrollWidth > el.clientWidth + 1).map((el) => el.getAttribute('data-type')))
      expect(overflow, 'kutu içi taşma').toEqual([])
      if (vp.touch) {
        expect(await page.evaluate(smallTargets, '[data-slot="mydash-page"]'), 'küçük dokunma hedefi').toEqual([])
        const smallLinks = await page.evaluate(() => [...document.querySelectorAll('[data-slot="mydash-ql-item"] a')]
          .filter((a) => a.getBoundingClientRect().height < 39.5).map((a) => a.textContent.slice(0, 30)))
        expect(smallLinks, 'küçük bağlantı').toEqual([])
      }
      await page.screenshot({ path: `test-results/mydash-pb-${vp.width}.png`, fullPage: false })

      // Düzenleme: hızlı bağlantılar ayar penceresi sığar; yeni dış bağlantı eklenip kaydedilir
      await root.locator('[data-slot="mydash-edit"]').click()
      if (vp.touch) expect(await page.evaluate(smallTargets, '[data-slot="mydash-page"]'), 'küçük hedef (düzenleme)').toEqual([])
      await expect(w('quick_links').locator('[data-slot="mydash-ql-item"] a, [data-slot="mydash-ql-item"] button')).toHaveCount(0)
      await w('quick_links').locator('[data-slot="mydash-widget-settings"]').click()
      const dlg = page.getByRole('dialog')
      await expect(dlg.locator('[data-slot="mydash-ql-editor"]')).toBeVisible()
      await expect(dlg.locator('[data-slot="mydash-ql-row"]')).toHaveCount(3)
      const box = await dlg.boundingBox()
      expect(box.x).toBeGreaterThanOrEqual(-1)
      expect(box.x + box.width).toBeLessThanOrEqual(vp.width + 1)
      if (vp.touch) expect(await page.evaluate(smallTargets, '[role="dialog"]'), 'küçük dokunma hedefi (pencere)').toEqual([])
      await dlg.locator('[data-slot="mydash-ql-add"]').click()
      const row = dlg.locator('[data-slot="mydash-ql-row"]').nth(3)
      await row.locator('[data-slot="mydash-ql-kind-url"]').click()
      await row.locator('[data-slot="mydash-ql-label"]').fill('Olay yönetimi wiki sayfası')
      await row.locator('[data-slot="mydash-ql-url"]').fill('https://wiki.example.com.tr/olay-yonetimi')
      const before = saved.length
      await dlg.locator('[data-slot="mydash-wset-save"]').click()
      await expect(dlg).toBeHidden()
      await expect.poll(() => saved.length).toBeGreaterThan(before)
      const links = saved.at(-1).dashboard.widgets.find((x) => x.id === 'p-ql').links
      expect(links).toHaveLength(4)
      expect(links[3]).toMatchObject({ label: 'Olay yönetimi wiki sayfası', url: 'https://wiki.example.com.tr/olay-yonetimi' })
      await root.locator('[data-slot="mydash-edit"]').click()
      await expect(w('quick_links').locator('[data-slot="mydash-ql-item"]')).toHaveCount(4)

      // Satır tıklanır: nabız satırı izleme ayrıntısını açar
      await w('heartbeat_late').locator('[data-slot="mydash-hb-row"] [data-link="true"]').first().click()
      await expect.poll(() => new URL(page.url()).searchParams.get('tab')).toBe('heartbeat')
      expect(new URL(page.url()).searchParams.get('monitor')).toBe('12')
    })
  })
}

test.describe('Panom yeni kutular — TV 1920×1080', () => {
  test.use({ viewport: { width: 1920, height: 1080 } })
  test('sekiz kutu sayfalara sığar, kırpılmaz; TV\'de bağlantı yok', async ({ page }) => {
    test.setTimeout(150_000)
    await mock(page, { dashboard: PB_DASHBOARD, pb: true })
    await page.addInitScript(() => { try { localStorage.setItem('sm.mydash.tv', JSON.stringify({ interval: 0, panels: 'stat', density: 'compact' })) } catch { /* yok */ } })
    await page.goto('/?tab=mydash&md_tv=1')
    const tv = page.locator('[data-slot="mydash-tv"]')
    await expect(tv.locator('[data-slot="mydash-widget"]')).toHaveCount(PB_TYPES.length, { timeout: 20_000 })
    await expect(tv.locator('[data-slot="mydash-widget"][data-type="noisy_monitors"] [data-slot="mydash-nz-row"]')).toHaveCount(2)
    expect(await tv.locator('[data-link="true"]').count(), 'TV\'de tıklanır satır').toBe(0)
    expect(await tv.locator('[data-slot="mydash-ql-item"] a').count(), 'TV\'de bağlantı').toBe(0)
    const pages = Number(await tv.getAttribute('data-pages'))
    for (let i = 0; i < pages; i++) {
      await expect(tv).toHaveAttribute('data-page', String(i + 1))
      await page.waitForTimeout(350)
      const r = await page.evaluate(() => {
        const m = document.querySelector('[data-slot="mydash-tv"] main')
        const g = m.querySelector('[data-slot="mydash-tv-page"][data-active="true"]')
        const over = []
        for (const c of g.querySelectorAll('[data-slot="mydash-widget"] [data-slot="card"]')) {
          const cr = c.getBoundingClientRect()
          const bad = [...c.querySelectorAll('*')].filter((el) => {
            if (el.closest('.sr-only')) return false
            const b = el.getBoundingClientRect()
            return b.width > 0 && b.height > 0 && (b.bottom > cr.bottom + 1 || b.right > cr.right + 1 || b.top < cr.top - 1 || b.left < cr.left - 1)
          })
          if (bad.length) over.push(`${c.closest('[data-slot="mydash-widget"]').getAttribute('data-type')} ${bad[0].tagName}.${bad[0].getAttribute('data-slot') || ''}`)
        }
        return { fit: Number(m.getAttribute('data-fit')), clipped: m.hasAttribute('data-clipped'), over }
      })
      const label = `s${i + 1}`
      expect(r.over, `${label}: kart taşması`).toEqual([])
      expect(r.clipped, `${label}: sayfa kayıyor`).toBe(false)
      expect(r.fit, `${label}: çok küçültüldü`).toBeGreaterThanOrEqual(0.85)
      expect(await page.evaluate(clipped, '[data-slot="mydash-tv"]'), `${label}: kırpılan metin`).toEqual([])
      if (i === 0) await page.screenshot({ path: 'test-results/mydash-pb-tv.png' })
      if (i < pages - 1) await tv.locator('[data-slot="mydash-tv-next"]').click()
    }
  })
})

// Birden çok pano (P-A, 2026-12-25): sekme şeridi (telefonda seçim kutusu), gerçek uzunlukta adlar sarar, yeni pano penceresi
// sığar ve kaydedilen tercih gövdesi `dashboard.dashboards` taşır; takım panosu salt okunur sekme olarak gelir. TV'de panolar
// arasında dönülür. Sayfa taşmaz, metin kırpılmaz, dokunmatik hedefler ≥ 40 px.
const PA_EXTRA_NAME = 'Gece vardiyası kritik ödeme hizmetleri'
const PA_DASHBOARD = { v: 1, name: 'Operasyon ana ekranı', active: 'main', widgets: [{ id: 'a-act', type: 'activity', size: 'md' }],
  dashboards: [{ id: 'gece', name: PA_EXTRA_NAME, widgets: [{ id: 'g-st', type: 'storms', size: 'md' }] }] }
const PA_TEAM_BOARDS = [{ team_id: 5, team_name: LONG_TEAM, name: 'Ekip ortak izleme ekranı (üretim)', version: 2, can_manage: false,
  published_by_name: LONG_PERSON, published_at: '2026-12-24T09:30:00', layout: { v: 1, widgets: [{ id: 't-st', type: 'storms', size: 'md' }] } }]

async function pickBoard(page, vp, id) {
  if (vp.width < 640) await page.locator('[data-slot="mydash-board-select"]').selectOption(id)
  else await page.locator(`[data-slot="mydash-board-tab"][data-board="${id}"]`).click()
  await expect(page.locator('[data-slot="mydash-page"]')).toHaveAttribute('data-board', id)
}

async function fitsNoClip(page, vp, label) {
  await page.waitForTimeout(300)
  expect(await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth), `${label}: yatay taşma`).toBeLessThanOrEqual(1)
  expect(await page.evaluate(clipped, '[data-slot="mydash-page"]'), `${label}: kırpılan metin`).toEqual([])
  if (vp.touch) expect(await page.evaluate(smallTargets, '[data-slot="mydash-page"]'), `${label}: küçük dokunma hedefi`).toEqual([])
}

for (const vp of VIEWPORTS) {
  test.describe(`Panom birden çok pano — ${vp.name} ${vp.width}`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch })

    test('sekmeler / seçim kutusu sığar; yeni pano kaydedilir; takım panosu salt okunur', async ({ page }) => {
      test.setTimeout(150_000)
      await mock(page, { dashboard: PA_DASHBOARD, teamBoards: PA_TEAM_BOARDS })
      await page.goto('/?tab=mydash')
      const root = page.locator('[data-slot="mydash-page"]')
      await expect(root.locator('[data-slot="mydash-widget"][data-type="activity"]')).toBeVisible({ timeout: 20_000 })
      await expect(root).toHaveAttribute('data-board', 'main')
      if (vp.width < 640) {
        await expect(page.locator('[data-slot="mydash-board-select"]')).toBeVisible()
        await expect(page.locator('[data-slot="mydash-board-select"] option')).toHaveCount(3)
        await expect(page.locator('[data-slot="mydash-board-tabs"]')).toBeHidden()
      } else {
        await expect(page.locator('[data-slot="mydash-board-tab"]')).toHaveCount(3)
        await expect(page.locator('[data-slot="mydash-board-tab"][data-kind="team"]')).toContainText(LONG_TEAM)
        await expect(page.locator('[data-slot="mydash-board-select-wrap"]')).toBeHidden()
        // Uzun takım adı sekmede sarar, sekme kabın dışına taşmaz
        const over = await page.evaluate(() => {
          const list = document.querySelector('[data-slot="mydash-board-tabs"]').getBoundingClientRect()
          return [...document.querySelectorAll('[data-slot="mydash-board-tab"]')].filter((tb) => tb.getBoundingClientRect().right > list.right + 1).map((tb) => tb.dataset.board)
        })
        expect(over, 'sekme taşması').toEqual([])
      }
      await expect(root.locator('h1, [data-slot="page-title"]').first()).toContainText('Operasyon ana ekranı')
      await fitsNoClip(page, vp, 'ana pano')

      // Ek panoya geç: adres ve başlık panoyu söyler, kutular o panonun
      await pickBoard(page, vp, 'gece')
      await expect.poll(() => new URL(page.url()).searchParams.get('md_d')).toBe('gece')
      await expect(root.locator('[data-slot="mydash-widget"][data-type="storms"]')).toBeVisible()
      await expect(root.locator('[data-slot="mydash-widget"][data-type="activity"]')).toHaveCount(0)
      await expect(root.locator('h1, [data-slot="page-title"]').first()).toContainText(PA_EXTRA_NAME)

      // Pano menüsü ekrana sığar, öğeler dokunmatikte ≥ 40 px
      await root.locator('[data-slot="mydash-boards-menu"]').click()
      const menu = page.locator('[data-slot="mydash-boards-menu-content"]')
      await expect(menu).toBeVisible()
      const mb = await menu.boundingBox()
      expect(mb.x).toBeGreaterThanOrEqual(-1)
      expect(mb.x + mb.width).toBeLessThanOrEqual(vp.width + 1)
      if (vp.touch) {
        // offsetHeight: açılış animasyonunun ölçeği (zoom-in-95) ölçümü küçültmez
        const small = await page.evaluate(() => [...document.querySelectorAll('[data-slot="mydash-boards-menu-content"] [role="menuitem"]')]
          .filter((m) => m.offsetHeight < 39.5).map((m) => m.textContent.trim().slice(0, 30)))
        expect(small, 'küçük menü öğesi').toEqual([])
      }
      await menu.locator('[data-action="board-new"]').click()
      const dlg = page.getByRole('dialog')
      await expect(dlg.locator('[data-slot="mydash-board-name-input"]')).toBeVisible()
      const db = await dlg.boundingBox()
      expect(db.x).toBeGreaterThanOrEqual(-1)
      expect(db.x + db.width).toBeLessThanOrEqual(vp.width + 1)
      if (vp.touch) expect(await page.evaluate(smallTargets, '[role="dialog"]'), 'küçük dokunma hedefi (pencere)').toEqual([])
      await dlg.locator('[data-slot="mydash-board-name-input"]').fill('Hafta sonu ödeme servisleri ekranı')
      const before = saved.length
      await dlg.locator('[data-slot="mydash-board-name-save"]').click()
      await expect(dlg).toBeHidden()
      await expect.poll(() => saved.length).toBeGreaterThan(before)
      const doc = saved.at(-1).dashboard
      expect(doc.dashboards.map((d) => d.name)).toEqual([PA_EXTRA_NAME, 'Hafta sonu ödeme servisleri ekranı'])
      expect(doc.dashboards.some((d) => String(d.id).startsWith('team-')), 'takım panosu kişisel belgeye yazılmaz').toBe(false)
      expect(doc.active).toBe(doc.dashboards[1].id)
      if (vp.width < 640) await expect(page.locator('[data-slot="mydash-board-select"] option')).toHaveCount(4)
      else await expect(page.locator('[data-slot="mydash-board-tab"]')).toHaveCount(4)
      await expect(root).toHaveAttribute('data-board', doc.dashboards[1].id)
      await page.keyboard.press('Escape')

      // Takım panosu: salt okunur bant, yayımlayan kişi sarar, Düzenle kapalı
      await pickBoard(page, vp, 'team-5')
      const banner = root.locator('[data-slot="mydash-team-banner"]')
      await expect(banner).toBeVisible()
      await expect(banner).toContainText(LONG_PERSON)
      await expect(root.locator('[data-slot="mydash-widget"][data-type="storms"]')).toBeVisible()
      await expect(root.locator('[data-slot="mydash-edit"]')).toBeDisabled()
      await expect(root.locator('[data-slot="mydash-team-unpublish"]')).toHaveCount(0)
      // Bant metni dar bir sütuna sıkışmaz (düğmeler metnin altında): başlık bandın genişliğinin çoğunu kullanır
      const ratio = await banner.evaluate((el) => {
        const title = el.querySelector('[data-slot="alert-title"]')
        return title.getBoundingClientRect().width / el.getBoundingClientRect().width
      })
      expect(ratio, 'bant başlığı sıkışmış').toBeGreaterThan(0.6)
      await fitsNoClip(page, vp, 'takım panosu')
      await page.screenshot({ path: `test-results/mydash-pa-${vp.width}.png`, fullPage: false })
    })
  })
}

test.describe('Panom birden çok pano — TV 1920×1080', () => {
  test.use({ viewport: { width: 1920, height: 1080 } })
  test('TV panolar arasında döner; başlık panonun adını söyler', async ({ page }) => {
    test.setTimeout(120_000)
    await mock(page, { dashboard: PA_DASHBOARD })
    await page.addInitScript(() => {
      try {
        localStorage.setItem('sm.mydash.tv', JSON.stringify({ interval: 0, panels: 'stat', density: 'compact' }))
        // Kişisel anahtar: sahip aynı değilse girişte silinir — oturum kullanıcısı (demo) sahip olarak yazılır
        localStorage.setItem('sm.storage.owner', 'demo')
        localStorage.setItem('sm.mydash.tvBoards', JSON.stringify({ mode: 'rotate', ids: [] }))
      } catch { /* yok */ }
    })
    await page.goto('/?tab=mydash&md_tv=1')
    const tv = page.locator('[data-slot="mydash-tv"]')
    const boardOf = () => tv.locator('[data-slot="mydash-tv-board"]').getAttribute('data-board')
    await expect(tv.locator('[data-slot="mydash-widget"][data-type="activity"]')).toBeVisible({ timeout: 20_000 })
    await expect.poll(boardOf).toBe('main')
    await expect(tv.locator('[data-slot="mydash-tv-board"]')).toContainText('Operasyon ana ekranı')
    await expect(tv.locator('[data-slot="mydash-tv-boards-mode"]')).toHaveValue('rotate')
    await page.mouse.move(400, 300)
    await tv.locator('[data-slot="mydash-tv-next"]').click()
    await expect.poll(boardOf).toBe('gece')
    await expect(tv.locator('[data-slot="mydash-tv-board"]')).toContainText(PA_EXTRA_NAME)
    await expect(tv.locator('[data-slot="mydash-widget"][data-type="storms"]')).toBeVisible()
    await expect(tv.locator('[data-slot="mydash-widget"][data-type="activity"]')).toHaveCount(0)
    expect(await page.evaluate(clipped, '[data-slot="mydash-tv"]'), 'kırpılan metin').toEqual([])
    await page.screenshot({ path: 'test-results/mydash-pa-tv.png' })
    await page.mouse.move(420, 320)
    await tv.locator('[data-slot="mydash-tv-next"]').click()
    await expect.poll(boardOf).toBe('main')
  })
})

// ── P-D: TV yeni kritik alarm şeridi, anlık görüntü menüsü ve sabah özeti (2026-12-25) ──
const TV_NEW_DOMAIN = 'kurumsal-internet-subesi-odeme-onay-servisi-uzun-alan-adi.dijital-kanallar.example.com'

test.describe('Panom TV — yeni kritik alarm şeridi 1920×1080', () => {
  test.use({ viewport: { width: 1920, height: 1080 } })
  test('açılıştaki alarmlar uyarmaz; sonradan gelen kritik alarm şeritte görünür, kapatılır', async ({ page }) => {
    test.setTimeout(120_000)
    await mock(page, { dashboard: PA_DASHBOARD, tvAlarms: true })
    await page.addInitScript(() => {
      try {
        localStorage.setItem('sm.mydash.tv', JSON.stringify({ interval: 0, panels: 'stat', density: 'compact', sound: false }))
        localStorage.setItem('sm.storage.owner', 'demo')
      } catch { /* yok */ }
    })
    await page.goto('/?tab=mydash&md_tv=1')
    const tv = page.locator('[data-slot="mydash-tv"]')
    await expect(tv.locator('[data-slot="mydash-widget"][data-type="activity"]')).toBeVisible({ timeout: 20_000 })
    // İlk yanıt taban çizgisidir: o andaki kritik / yüksek alarmlar şeride girmez
    await expect.poll(() => alertsCalls, { timeout: 20_000 }).toBeGreaterThan(0)
    await page.waitForTimeout(1500)
    await expect(tv.locator('[data-slot="mydash-tv-alarms"]')).toHaveCount(0)
    alertsExtra = [{ id: 99, domain: TV_NEW_DOMAIN, alert_type: 'HTTP_DOWN', alert_level: 'CRITICAL', created_at: '2026-12-25T09:00:00', team_name: LONG_TEAM }]
    const before = alertsCalls
    await page.evaluate(() => window.dispatchEvent(new CustomEvent('sm:alerts-changed')))
    await expect.poll(() => alertsCalls, { timeout: 10_000 }).toBeGreaterThan(before)
    const strip = tv.locator('[data-slot="mydash-tv-alarms"]')
    await expect(strip).toBeVisible({ timeout: 10_000 })
    await expect(strip).toHaveAttribute('data-count', '1')
    const row = strip.locator('[data-slot="mydash-tv-alarm"][data-id="99"]')
    await expect(row).toHaveAttribute('data-level', 'CRITICAL')
    await expect(row.locator('[data-slot="mydash-tv-alarm-text"]')).toContainText(TV_NEW_DOMAIN)
    // Eski alarmlar (7, 8) şeride girmedi
    await expect(strip.locator('[data-slot="mydash-tv-alarm"]')).toHaveCount(1)
    const box = await strip.boundingBox()
    expect(box.x).toBeGreaterThanOrEqual(0)
    expect(box.x + box.width).toBeLessThanOrEqual(1920 + 1)
    expect(await page.evaluate(clipped, '[data-slot="mydash-tv"]'), 'kırpılan metin').toEqual([])
    expect(await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth)).toBeLessThanOrEqual(1)
    await page.screenshot({ path: 'test-results/mydash-tv-alarm-1080.png' })
    await row.locator('[data-slot="mydash-tv-alarm-dismiss"]').click()
    await expect(tv.locator('[data-slot="mydash-tv-alarms"]')).toHaveCount(0)
    // Kapatılan alarm sonraki yoklamada geri gelmez
    const again = alertsCalls
    await page.evaluate(() => window.dispatchEvent(new CustomEvent('sm:alerts-changed')))
    await expect.poll(() => alertsCalls, { timeout: 10_000 }).toBeGreaterThan(again)
    await page.waitForTimeout(800)
    await expect(tv.locator('[data-slot="mydash-tv-alarms"]')).toHaveCount(0)
  })
})

const MAIL_VIEW_A = 'Kart ödeme servisleri — açık kritik alarmlar (gece vardiyası, Bireysel / Kurumsal Kanallar)'
const MAIL_VIEW_B = 'Üretim ortamı — gecikmiş ve sorunlu HTTP izlemeleri (dış erişim, Dijital Kanallar)'
const MAIL_DATA = {
  enabled: false, time: '08:00', weekdays_only: true, dashboard_id: 'main', saved_views: [{ list: 'alerthistory', name: MAIL_VIEW_A }],
  version: 2, updated_at: '2026-12-24T07:00:00', service_enabled: true, time_zone: 'Europe/Istanbul', has_email: true,
  last: { day: '2026-12-24', status: 'SENT', reason: null, at: '2026-12-24T05:00:12' }, next_send: '2026-12-28T05:00:00Z',
  prefs_unreadable: false,
  dashboards: [{ id: 'main', name: 'Operasyon ana ekranı' }, { id: 'gece', name: PA_EXTRA_NAME }],
  views: [{ list: 'alerthistory', name: MAIL_VIEW_A }, { list: 'monitoring', name: MAIL_VIEW_B }],
  limits: { max_views: 5, send_window_hours: 3 },
}

for (const vp of VIEWPORTS) {
  test.describe(`Panom anlık görüntü ve sabah özeti — ${vp.name} ${vp.width}`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch })

    test('menüde PDF / PNG ve sabah özeti; pencere sığar; yalnız değişen alan gönderilir', async ({ page }) => {
      test.setTimeout(120_000)
      await mock(page, { dashboard: PA_DASHBOARD, mail: MAIL_DATA })
      await page.goto('/?tab=mydash')
      const root = page.locator('[data-slot="mydash-page"]')
      await expect(root.locator('[data-slot="mydash-widget"][data-type="activity"]')).toBeVisible({ timeout: 20_000 })
      await root.locator('[data-slot="mydash-boards-menu"]').click()
      const menu = page.locator('[data-slot="mydash-boards-menu-content"]')
      await expect(menu.locator('[data-action="board-snapshot-pdf"]')).toBeVisible()
      await expect(menu.locator('[data-action="board-snapshot-png"]')).toBeVisible()
      await expect(menu.locator('[data-action="board-mail"]')).toBeVisible()
      if (vp.touch) {
        const small = await menu.locator('[role="menuitem"]').evaluateAll((els) => els.filter((e) => e.offsetHeight < 39.5).map((e) => e.textContent.trim()))
        expect(small, 'küçük menü öğesi').toEqual([])
      }
      await menu.locator('[data-action="board-mail"]').click()
      const dlg = page.locator('[data-slot="mydash-mail"]')
      await expect(dlg).toHaveAttribute('data-state', 'ok', { timeout: 10_000 })
      await expect(page).toHaveURL(/md_mail=1/)
      await expect(dlg.locator('[data-slot="mydash-mail-view"]')).toHaveCount(2)
      await expect(dlg).toContainText(MAIL_VIEW_A)
      const dialog = page.getByRole('dialog')
      const box = await dialog.boundingBox()
      expect(box.x).toBeGreaterThanOrEqual(-1)
      expect(box.x + box.width).toBeLessThanOrEqual(vp.width + 1)
      expect(await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth), 'yatay taşma').toBeLessThanOrEqual(1)
      expect(await page.evaluate(clipped, '[role="dialog"]'), 'kırpılan metin').toEqual([])
      if (vp.touch) expect(await page.evaluate(smallTargets, '[role="dialog"]'), 'küçük dokunma hedefi').toEqual([])
      await page.screenshot({ path: `test-results/mydash-mail-${vp.width}.png` })
      await dlg.locator('[data-slot="mydash-mail-enabled"]').click()
      // Kaydet düğmesi pencerenin alt çubuğunda (gövde dışında)
      await dialog.locator('[data-slot="mydash-mail-save"]').click()
      await expect.poll(() => mailPuts.length).toBe(1)
      expect(mailPuts[0]).toEqual({ enabled: true, version: 2 })
      await expect(dlg).toHaveCount(0)
      await expect(page).not.toHaveURL(/md_mail=1/)
    })
  })
}
