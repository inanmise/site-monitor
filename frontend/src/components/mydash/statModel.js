/**
 * Renkli panel kutuları (2026-10-13, kullanıcı isteği: "renkli panel adetlerini arttıralım, daha çok izleme yapılacak kutu
 * olsun") — saf model. Her kutu TEK gösterge: büyük sayı + eşik rengi (Grafana "stat panel"). Veri mevcut uçlardan; aynı
 * kaynağı okuyan kutular tek istek paylaşır (useWidgetData). Bilinmeyen / okunamayan / yetkisiz veri ASLA yeşil değil.
 *
 * Okuma sonucu: `{ value, tone, text?, sub?: [key, ...args], link?: [tab, params] }`; veri yoksa `{ value: null, tone: 'muted',
 * reason }` (`reason`: noaccess | nodata | partial).
 */
import { zonedMs } from '../../utils/relativeTime.js'
import { channelCounts } from '../techerror/channelListModel.js'
import { pqcCriticalReading } from './pqcSummaryModel.js'
import { alertsSummary, certSummary, incidentsSummary, lightSummary, nocUncalledSummary, teamTypeMatrix } from './myDashModel.js'
import { customThresholds, thresholdDefaults, thresholdKind } from './dashSettingsModel.js'
import { statDef } from './statDefs.js'

export { STAT_DEFS, STAT_TYPES, statDef } from './statDefs.js'

const n = (v) => (Number.isFinite(Number(v)) ? Number(v) : 0)
const NONE = (reason) => ({ value: null, tone: 'muted', reason })

/** Başarı oranı eşikleri (%) — 24 saatlik izleme başarısı (varsayılan; kaynak statDefs `thDefault`). */
export const SUCCESS_GREEN = statDef('stat_success_rate').thDefault.warn
export const SUCCESS_AMBER = statDef('stat_success_rate').thDefault.crit
/** En eski kritik / yüksek açık alarm: bu kadar dakikayı geçince kırmızı (altı turuncu) — varsayılan. */
export const OLDEST_SEVERE_RED_MIN = statDef('stat_alarm_oldest').thDefault.crit

/**
 * Sayaçtan ton (P-C, 2026-12-24): değer ≥ `crit` kırmızı, ≥ `warn` turuncu, altı yeşil. Varsayılan eşikler (`{crit: 1}` /
 * `{warn: 1}`) bugünkü kuralla birebir aynıdır: 0 → yeşil, aksi kutunun sorun tonu.
 */
export function countToneBy(count, th) {
  if (th?.crit != null && count >= th.crit) return 'danger'
  if (th?.warn != null && count >= th.warn) return 'warning'
  return 'success'
}

/** Özel eşiğin panelde gösterilen kısa notu (`[anahtar, ...]`); yüzdede alt satır eşikleri zaten söyler → null. */
export function thresholdNote(type, th) {
  const kind = thresholdKind(type)
  if (!th || !kind) return null
  if (kind === 'age') return ['mydash.th.noteAge', th.crit]
  if (kind !== 'count') return null
  if (th.warn != null && th.crit != null) return ['mydash.th.noteCount', th.warn, th.crit]
  if (th.crit != null) return ['mydash.th.noteCrit', th.crit]
  return ['mydash.th.noteWarn', th.warn]
}

const isCount = (v) => typeof v === 'number' && Number.isFinite(v) && v >= 0

/**
 * Kanal raporu sayıları (R14 inceleme 2026-10-17): dönem özeti `GET /tech-error-reports/period-summary` →
 * `{period, active, sent, open, missing, inactive}` (sunucu sayar — channelCounts'la aynı anlam: active = AKTİF kanal);
 * eski pod bu uca sahip değilse genel bakışın `channels` listesi gelir ve burada `channelCounts` ile sayılır. İkisi de yoksa
 * ya da sayı bozuksa null (veri yok — asla yeşil değil).
 */
export function channelReportCounts(data) {
  if (!data || typeof data !== 'object') return null
  if (Array.isArray(data.channels)) {
    const c = channelCounts(data.channels)
    return { active: c.channels, sent: c.sent, missing: c.missing }
  }
  if (isCount(data.active) && isCount(data.sent) && isCount(data.missing)) {
    return { active: data.active, sent: data.sent, missing: data.missing }
  }
  return null
}

/**
 * Bir kutunun okuması. `data` = kaynağın yanıtı (`useWidgetData().data`); `nowMs` yaş hesabı için; `thresholds` = kutunun
 * özel eşiği (P-C) — yoksa / kural dışıysa / varsayılanla aynıysa varsayılan eşikler (çıktı bugünküyle BİREBİR aynı). Özel
 * eşik uygulandığında okuma `thNote` taşır (panelde "Özel eşik: …" notu). Bilinmeyen / boyanamayan değer yine gri.
 */
export function statReading(type, data, nowMs = Date.now(), thresholds = null) {
  const custom = customThresholds(type, thresholds)
  const r = readingOf(type, data, nowMs, custom || thresholdDefaults(type), !!custom)
  if (custom && r.value != null) {
    const note = thresholdNote(type, custom)
    if (note) return { ...r, thNote: note }
  }
  return r
}

function readingOf(type, data, nowMs, th, custom) {
  const ct = (count) => countToneBy(count, th)
  if (data == null) return NONE('nodata')
  switch (type) {
    case 'stat_alarms_critical': {
      if (data.visible === false) return NONE('noaccess')
      const a = alertsSummary(data, 0)
      return { value: a.critical, tone: ct(a.critical), sub: a.high ? ['mydash.st.plusHigh', a.high] : null,
        link: ['alerthistory', { level: 'CRITICAL' }] }
    }
    case 'stat_alarms_unacked': {
      if (data.visible === false) return NONE('noaccess')
      const a = alertsSummary(data, 0)
      return { value: a.unacked, tone: ct(a.unacked), sub: a.total ? ['mydash.st.ofOpen', a.total] : null,
        link: ['alerthistory', { ack: 'unack' }] }
    }
    case 'stat_alarm_oldest': {
      const l = lightSummary(data)
      if (l.hidden) return NONE('noaccess')
      if (l.severe === 0) return { value: 0, none: true, tone: 'success', sub: ['mydash.st.noSevere'], link: ['alerthistory'] }
      // Eski sunucu en eski damgayı göndermezse süre bilinmez — renk verilmez (sayı yine gösterilir)
      const ms = zonedMs(l.oldestSevere)
      if (!Number.isFinite(ms)) return { value: l.severe, tone: 'muted', sub: ['mydash.st.severeOpen', l.severe], link: ['alerthistory'] }
      const min = Math.max(0, Math.floor((nowMs - ms) / 60000))
      // Bağlantı seviyeyle SÜZMEZ (en eski alarm yüksek seviyeli olabilir — kritik süzgeci boş liste açıyordu); en eski önce
      return { value: min, minutes: true, tone: min >= th.crit ? 'danger' : 'warning',
        sub: ['mydash.st.severeOpen', l.severe], link: ['alerthistory', { sort: 'opened_asc' }] }
    }
    case 'stat_monitors_down':
    case 'stat_monitors_stale':
    case 'stat_success_rate':
    case 'stat_teams_failing': {
      const t = data.totals || {}
      const active = n(t.active)
      const unknown = n(t.unknown)
      // Ölçülmemiş izleme varken "sorun yok" yeşili verilmez (monitorSummary / healthTone kuralı — inceleme)
      const calmTone = (count) => { const tone = ct(count); return tone === 'success' && unknown > 0 ? 'muted' : tone }
      if (type === 'stat_monitors_down') {
        if (active === 0 || unknown >= active) return NONE('nodata')
        return { value: n(t.down), tone: calmTone(n(t.down)), sub: unknown ? ['mydash.st.unknownMonitors', unknown] : ['mydash.st.ofActive', active],
          link: ['monitoring', { mo_status: 'down' }] }
      }
      if (type === 'stat_monitors_stale') {
        if (active === 0 || unknown >= active) return NONE('nodata')
        return { value: n(t.stale), tone: calmTone(n(t.stale)), sub: unknown ? ['mydash.st.unknownMonitors', unknown] : ['mydash.st.ofActive', active],
          link: ['monitoring', { mo_status: 'stale' }] }
      }
      if (type === 'stat_success_rate') {
        const rate = t.success_rate_window == null ? NaN : Number(t.success_rate_window)
        if (!Number.isFinite(rate)) return NONE('nodata')
        return { value: rate, percent: true, tone: rate >= th.warn ? 'success' : rate >= th.crit ? 'warning' : 'danger',
          sub: ['mydash.st.successThresholds', th.warn, th.crit], link: ['monitoring'] }
      }
      const m = teamTypeMatrix(data, 100000)
      if (m.totalTeams === 0) return NONE('nodata')
      // Çalışmayan izlemesi olan takım sayısı (takımsız izlemeler de bir "sahip" grubu olarak sayılır)
      const failing = m.rows.filter((r) => r.live && r.worst === 'danger').length
      // Çalışmayan yoksa: ölçülmemiş (gri) takım varken yeşil verilmez — gecikmiş (turuncu) takım "çalışmayan" değildir
      const unknownTeam = m.rows.some((r) => r.live && r.worst === 'muted')
      const teamTone = ct(failing)
      return { value: failing, tone: teamTone === 'success' && unknownTeam ? 'muted' : teamTone, sub: ['mydash.st.ofTeams', m.totalTeams],
        link: ['monitoring', { mo_status: 'down' }] }
    }
    case 'stat_service_outages': {
      const services = Array.isArray(data.services) ? data.services : []
      if (services.length === 0) return NONE('nodata')
      const outage = services.filter((s) => s?.state === 'partial_outage' || s?.state === 'major_outage').length
      const degraded = services.filter((s) => s?.state === 'degraded').length
      const operational = services.filter((s) => s?.state === 'operational').length
      const maintenance = services.filter((s) => s?.state === 'maintenance').length
      // Yeşil yalnız BÜTÜN hizmetler çalışırken (statusSummary.allOk); bakımda olan → bilgi; veri yok → gri (inceleme)
      const tone = outage > 0 ? 'danger' : degraded > 0 ? 'warning' : operational === services.length ? 'success' : maintenance > 0 ? 'info' : 'muted'
      return { value: outage, tone,
        sub: degraded ? ['mydash.st.degraded', degraded] : ['mydash.st.ofServices', services.length], link: ['status'] }
    }
    case 'stat_incidents_severe': {
      const s = incidentsSummary(data)
      if (s.unavailable) return NONE('nodata')
      return { value: s.severe, tone: ct(s.severe), sub: s.visible ? ['mydash.st.ofOpenIncidents', s.visible] : null,
        link: ['incident-history', { ih_open: 'true' }] }
    }
    case 'stat_noc_overdue': {
      const s = nocUncalledSummary(data, nowMs)
      if (s.partial && s.overdue === 0) return NONE('partial')
      // Alt sınır ("N+"): gerçek sayı özel eşiği aşıyor olabilir — özel eşiğin altı yeşil değil gri (varsayılan eşikte bugünkü kural)
      const overdueTone = ct(s.overdue)
      return { value: s.overdue, atLeast: s.overdueAtLeast, tone: custom && s.overdueAtLeast && overdueTone === 'success' ? 'muted' : overdueTone,
        sub: s.total ? ['mydash.st.waitingCalls', s.total] : null,
        link: ['noc', { n_view: 'console', n_cnoc: 'sent', n_ccall: 'no', n_cst: 'open' }] }
    }
    case 'stat_certs_expired':
    case 'stat_certs_week':
    case 'stat_certs_month':
    case 'stat_cert_errors': {
      const c = certSummary(data, 0)
      if (c.total === 0) return NONE('nodata')
      if (type === 'stat_certs_expired') return { value: c.expired, tone: ct(c.expired), sub: ['mydash.st.ofCerts', c.total], link: ['all', { c_win: 'expired' }] }
      if (type === 'stat_certs_week') return { value: c.exp7, tone: ct(c.exp7), sub: ['mydash.st.ofCerts', c.total], link: ['all', { c_win: '7' }] }
      if (type === 'stat_certs_month') return { value: c.exp30, tone: ct(c.exp30), sub: ['mydash.st.ofCerts', c.total], link: ['all', { c_win: '30' }] }
      return { value: c.errors, tone: ct(c.errors), sub: ['mydash.st.ofCerts', c.total], link: ['all', { c_st: 'error' }] }
    }
    case 'stat_channel_reports_missing': {
      // Kanal teknik hata raporu (R14): dönem raporu başlanmamış AKTİF kanal — kanal listesinin "Raporu başlanmamış" sayımıyla
      // aynı kural (channelPeriodStatus → missing). 403 → yetki yok (gri); sayılar okunamadı / yok → veri yok (gri).
      // Eksik aylık rapor bir görevdir, kesinti değil → turuncu; 0 → yeşil. Bağlantı listeyi aynı süzgeçle açar.
      if (data.visible === false) return NONE('noaccess')
      const c = channelReportCounts(data)
      if (!c || c.active === 0) return NONE('nodata')
      return { value: c.missing, tone: ct(c.missing), sub: ['mydash.st.channelsSent', c.active, c.sent],
        link: ['channelreports', { te_st: 'missing' }] }
    }
    case 'stat_pqc_critical':
      // Kuantum geçişi (paket G1): kritik sertifika sayısı — yetki yok / eski sürüm / kararlaştırılmış seviye yok gri.
      return pqcCriticalReading(data)
    default:
      return NONE('nodata')
  }
}
