/**
 * "Özeti kopyala" (2026-12-03, D1 — paylaşılabilir alarm / olay özeti). Alarm ayrıntısı, Olaylar penceresi ve 7/24
 * konsolu satırı için arayüz dilinde DÜZ METİN + aynı içeriğin MARKDOWN biçimi üretilir; sunucuya gidilmez.
 *
 * <p><b>Yalnız ekranda zaten görünen alanlar.</b> İnsan adı / telefon / e-posta YOK: sahiplenen, çözen, bilgilendirilen
 * kişiler, nöbetçi, arama kayıtları ve arayanlar özete girmez (`resolved_by` bir sicil / ad olabilir — yazılmaz; yalnız
 * "sahiplenildi" durumu). Paylaşımla okuyan (grant-only) kişide sunucunun maskelediği alanlar zaten maskeli gelir; özet
 * onları yeniden açmaz. İleti metni tek satıra indirilir ve {@link FIELD_MAX} karakterde kesilir; Markdown'da özel
 * karakterler kaçırılır (bir alan adındaki `_` kalın / italik yapmaz), bağlantı yalnız http(s) ise bağlantı olur.
 */
import { alertTypeLabel } from './alertTypeMeta.js'
import { monitorTypeOfAlert } from './monitorAlertTypes.js'
import { durationMs, formatDuration, formatIncidentTime } from './incidentMeta.js'

/** Tek alan üst sınırı (ileti metni uzun olabilir; özet bir sohbet mesajına sığsın). */
export const FIELD_MAX = 500
const LEVEL_KEY = { CRITICAL: 'alh.level.critical', HIGH: 'alh.level.high', WARNING: 'alh.level.warning' }
const INCIDENT_TYPE_KEY = {
  http: 'nav.http', ping: 'nav.ping', port: 'nav.port', dns: 'nav.dns', domain: 'nav.domainmon', keyword: 'nav.keyword',
  page: 'nav.page', pagespeed: 'nav.pagespeed', scripted: 'nav.scripted', dbquery: 'nav.dbquery', heartbeat: 'nav.heartbeat',
  cert: 'incov.typeCert',
}

/** Boşlukları teke indirir, satır sonlarını kaldırır, uzunsa "…" ile keser (vekil çift bölünmez). */
export function oneLine(v, max = FIELD_MAX) {
  const s = String(v ?? '').replace(/\s+/g, ' ').trim()
  if (s.length <= max) return s
  let cut = max - 1
  const code = s.charCodeAt(cut - 1)
  if (code >= 0xd800 && code <= 0xdbff) cut -= 1
  return `${s.slice(0, cut)}…`
}

/**
 * Markdown özel karakterlerini kaçırır (doğrusal tek geçiş). Yalnız SATIR İÇİNDE anlam taşıyanlar (vurgu, kod, bağlantı,
 * tablo, HTML, üstü çizili): değerler hep `- **Etiket:** ` ardından gelir, satır başı işaretleri (`#`, `+`, `-`, `1.`)
 * etkisizdir — gereksiz ters bölü Teams / Slack gibi yerlerde olduğu gibi görünür ("GMT\+3").
 */
export function mdEscape(v) {
  return String(v ?? '').replace(/[\\`*_[\]<>|~]/g, (c) => `\\${c}`)
}

function safeLink(link) {
  const s = String(link ?? '').trim()
  return /^https?:\/\/[^\s]+$/i.test(s) ? s : null
}

/**
 * Ortak biçimleyici: `{ title, rows: [{label, value}], link, linkLabel }` → `{ text, markdown }`. Değeri boş satır atlanır.
 */
export function buildSummary({ title, rows = [], link = null, linkLabel = '' }) {
  const kept = rows
    .map((r) => ({ label: oneLine(r?.label, 80), value: oneLine(r?.value) }))
    .filter((r) => r.label && r.value)
  const url = safeLink(link)
  const head = oneLine(title, 200)
  const text = [head, ...kept.map((r) => `${r.label}: ${r.value}`), ...(url ? [url] : [])].join('\n')
  const markdown = [
    `**${mdEscape(head)}**`,
    ...kept.map((r) => `- **${mdEscape(r.label)}:** ${mdEscape(r.value)}`),
    ...(url ? [`[${mdEscape(linkLabel || url)}](${url.replace(/\(/g, '%28').replace(/\)/g, '%29')})`] : []),
  ].join('\n')
  return { text, markdown }
}

function levelText(t, level) {
  const key = LEVEL_KEY[String(level || '').toUpperCase()]
  return key ? t(key) : null
}

/**
 * Takım satırı: çözülmüş ad → satırın kendi adı → SY / UG adları → (takım kimliği VAR ama adı okunamadı → null: satır
 * yazılmaz, "Takımsız" uydurulmaz) → gerçekten takımsızsa "Takımsız".
 */
function teamText(t, { teamName, rowName, teamId, syName, ugName }) {
  if (teamName) return teamName
  if (rowName) return rowName
  const parts = []
  if (syName) parts.push(`${t('alh.syTeam')}: ${syName}`)
  if (ugName) parts.push(`${t('alh.ugTeam')}: ${ugName}`)
  if (parts.length) return parts.join(' · ')
  return teamId != null ? null : t('sum.noTeam')
}

function stateText(t, { resolved, acknowledged }) {
  if (resolved) return t('sum.state.resolved')
  return acknowledged ? t('sum.state.acked') : t('sum.state.open')
}

/** Alarm ayrıntısı (Alarm Geçmişi / gömülü pencere). */
export function alertSummary(a, { t, locale, nowMs = Date.now(), teamName = null, link = null, monitorName = null }) {
  if (!a) return null
  const mtype = monitorTypeOfAlert(a.alert_type)
  const manual = mtype === 'cert' && String(a.cert_source || '').toUpperCase() === 'MANUAL'
  const resolved = Boolean(a.resolved)
  return buildSummary({
    title: t('sum.alertTitle', a.id, a.domain || '—'),
    rows: [
      { label: t('sum.state'), value: stateText(t, { resolved, acknowledged: a.acknowledged }) },
      { label: t('sum.level'), value: levelText(t, a.alert_level) },
      { label: t('sum.type'), value: alertTypeLabel(t, a.alert_type) },
      { label: t('alh.fact.monitorType'), value: mtype ? t(manual ? 'alh.mtype.manualCert' : `alh.mtype.${mtype}`) : null },
      { label: t('sum.monitor'), value: monitorName && monitorName !== a.domain ? monitorName : null },
      { label: t('sum.team'), value: teamText(t, { teamName, rowName: a.team_name, teamId: a.team_id, syName: a.sy_team_name, ugName: a.ug_team_name }) },
      { label: t('sum.opened'), value: a.created_at ? formatIncidentTime(a.created_at, locale) : null },
      { label: resolved ? t('sum.lasted') : t('sum.openFor'), value: formatDuration(durationMs(a.created_at, a.resolved_at, nowMs), t) },
      { label: t('sum.resolvedAt'), value: resolved && a.resolved_at ? formatIncidentTime(a.resolved_at, locale) : null },
      { label: t('sum.message'), value: a.message },
    ],
    link,
    linkLabel: t('sum.openInSiteMonitor'),
  })
}

/** Olaylar (alarm olayı) penceresi. */
export function incidentSummary(inc, { t, locale, nowMs = Date.now(), link = null }) {
  if (!inc) return null
  const name = inc.monitor?.name || inc.domain || '—'
  const resolved = inc.status !== 'ongoing'
  const typeKey = INCIDENT_TYPE_KEY[inc.monitor?.type] || INCIDENT_TYPE_KEY.cert
  return buildSummary({
    title: t('sum.incidentTitle', inc.id, name),
    rows: [
      { label: t('sum.state'), value: stateText(t, { resolved, acknowledged: inc.acknowledged }) },
      { label: t('sum.level'), value: levelText(t, inc.alert_level) },
      { label: t('sum.type'), value: alertTypeLabel(t, inc.alert_type) },
      { label: t('alh.fact.monitorType'), value: t(typeKey) },
      { label: t('sum.target'), value: inc.domain && inc.domain !== name ? inc.domain : null },
      { label: t('sum.team'), value: teamText(t, { rowName: inc.team_name, teamId: inc.team_id }) },
      { label: t('sum.rootCause'), value: inc.root_cause?.code || null },
      { label: t('sum.opened'), value: inc.started_at ? formatIncidentTime(inc.started_at, locale) : null },
      { label: resolved ? t('sum.lasted') : t('sum.openFor'), value: formatDuration(durationMs(inc.started_at, inc.resolved_at, nowMs), t) },
      { label: t('sum.resolvedAt'), value: resolved && inc.resolved_at ? formatIncidentTime(inc.resolved_at, locale) : null },
      { label: t('sum.message'), value: inc.message },
    ],
    link,
    linkLabel: t('sum.openInSiteMonitor'),
  })
}

/** 7/24 konsolu satırı — arama kayıtları (aranan kişi, giren operatör) özete GİRMEZ. */
export function nocRowSummary(row, { t, locale, nowMs = Date.now(), link = null }) {
  if (!row) return null
  const name = row.monitor?.name || row.domain || '—'
  const noc = row.noc
  const calls = Number(row.call_count) || (row.last_call ? 1 : 0)
  const ug = row.ug_team_name ? `${t('alh.ugTeam')}: ${row.ug_team_name}` : null
  // Takım kimliği var ama adı okunamadı → satır yazılmaz ("Takımsız" uydurulmaz, 2026-12-24 prod kapısı)
  const nocTeam = row.team_name ? (ug ? `${row.team_name} · ${ug}` : row.team_name)
    : (ug || (row.team_id != null || row.ug_team_id != null ? null : t('sum.noTeam')))
  return buildSummary({
    title: t('sum.alertTitle', row.id, name),
    rows: [
      { label: t('sum.state'), value: stateText(t, { resolved: row.resolved, acknowledged: row.acknowledged }) },
      { label: t('sum.level'), value: levelText(t, row.level) },
      { label: t('sum.type'), value: alertTypeLabel(t, row.alert_type) },
      { label: t('sum.target'), value: row.domain && row.domain !== name ? row.domain : null },
      { label: t('sum.team'), value: nocTeam },
      { label: t('sum.opened'), value: row.created_at ? formatIncidentTime(row.created_at, locale) : null },
      { label: row.resolved ? t('sum.lasted') : t('sum.openFor'), value: formatDuration(durationMs(row.created_at, row.resolved_at, nowMs), t) },
      { label: t('sum.noc'), value: noc?.sent_at ? t('sum.nocSent', formatIncidentTime(noc.sent_at, locale)) : t('sum.nocNotSent') },
      { label: t('sum.calls'), value: calls > 0 ? String(calls) : t('sum.noCall') },
    ],
    link,
    linkLabel: t('sum.openInSiteMonitor'),
  })
}
