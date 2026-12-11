/**
 * Nöbet rutini sorun yönetimi (2026-12-11, paket B) — saf kurallar: çözüm süresi (SLA) görünümü, tekrarlayan sorun metni,
 * izleme / alarm bağı hedefi ve seçici araması kuralları. Sunucu sözleşmesi: kart alanları `sla`, `recurring`, `link`
 * (YALNIZ uygulanınca gelir; yoksa bugünkü kart), `PUT /problems/{id}/link`, `GET /teams/{id}/link-search`.
 */

/** Sunucu `OnCallRoutineProblemRules` durumları. */
export const SLA_STATES = Object.freeze(['ok', 'overdue', 'escalated'])
/** Bağ türleri (sunucu `OnCallRoutineCodes.LINK_KINDS`). */
export const LINK_KINDS = Object.freeze(['MONITOR', 'ALERT'])
/** Bağlanabilen izleme türleri (sunucu `NocType`, küçük harf) — sekme kimliği = tür (SSL → Sertifika Panosu). */
export const LINK_MONITOR_TYPES = Object.freeze([
  'ssl', 'ping', 'http', 'keyword', 'page', 'pagespeed', 'scripted', 'dns', 'port', 'domain', 'dbquery', 'heartbeat',
])
/** Arama metni sınırı (sunucu `OnCallRoutineProblemLinks.SEARCH_MAX_CHARS`). */
export const LINK_SEARCH_MAX_CHARS = 100
/** Yazmayı bekleme süresi (ms) — her tuşta istek gitmez. */
export const LINK_SEARCH_DEBOUNCE_MS = 300

function msOf(iso) {
  if (typeof iso !== 'string' || !iso) return NaN
  return Date.parse(/[zZ]$|[+-]\d\d:?\d\d$/.test(iso) ? iso : `${iso}Z`)
}

/** Süre metni: "45 dk" / "5 sa" / "3 gün" (48 saatten sonra gün). */
export function durationText(t, ms) {
  const m = Math.max(0, Math.floor(Number(ms) / 60000))
  if (!Number.isFinite(m)) return ''
  if (m < 60) return t('or.pm.min', Math.max(1, m))
  const h = Math.floor(m / 60)
  if (h < 48) return t('or.pm.hours', h)
  return t('or.pm.days', Math.floor(h / 24))
}

/**
 * Kartın `sla` alanından görünüm: `{state, tone, hours, overMs, leftMs}` ya da null (alan yok / okunamaz → kart bugünkü
 * yaş metnini gösterir — nötr). Ton: süre içinde nötr, doldu dikkat, iki katı tehlike. Durum SUNUCUNUN kararıdır; geçen /
 * kalan süre şimdiki zamana göre yazılır.
 */
export function slaView(sla, nowMs = Date.now()) {
  if (!sla || typeof sla !== 'object' || !SLA_STATES.includes(sla.state)) return null
  const due = msOf(sla.due_at)
  const esc = msOf(sla.escalate_at)
  const hours = Number(sla.hours)
  if (!Number.isFinite(due) || !Number.isFinite(hours)) return null
  const tone = sla.state === 'escalated' ? 'destructive' : sla.state === 'overdue' ? 'warning' : 'neutral'
  return {
    state: sla.state, tone, hours,
    leftMs: Math.max(0, due - nowMs),
    overMs: Math.max(0, nowMs - due),
    escalateLeftMs: Number.isFinite(esc) ? Math.max(0, esc - nowMs) : null,
  }
}

/** SLA rozet metni (ekran + liste). */
export function slaText(t, view) {
  if (!view) return ''
  if (view.state === 'escalated') return t('or.pm.slaEscalated', durationText(t, view.overMs))
  if (view.state === 'overdue') return t('or.pm.slaOverdue', durationText(t, view.overMs))
  return t('or.pm.slaLeft', durationText(t, view.leftMs))
}

/** Tekrarlayan sorun metni ("Bu görevde son 30 günde 4 sorun açıldı"); alan yoksa null. */
export function recurringText(t, rec) {
  if (!rec || typeof rec !== 'object') return null
  const n = Number(rec.count), d = Number(rec.days)
  if (!Number.isFinite(n) || !Number.isFinite(d) || n < 2) return null
  return t('or.pm.recurring', n, d)
}

/** Bağın durumu: görünür / gizli / silinmiş / okunamadı; bağ yoksa null. */
export function linkState(link) {
  if (!link || typeof link !== 'object') return null
  if (link.unavailable) return 'unavailable'
  if (link.hidden) return 'hidden'
  if (link.missing || link.id == null) return 'missing'
  return 'visible'
}

/** Görünür bağın gideceği yer: `{tab, params}`; gizli / silinmiş / bilinmeyen tür → null (gezinme yok). */
export function linkTarget(link) {
  if (linkState(link) !== 'visible') return null
  if (link.kind === 'ALERT') return { tab: 'alerthistory', params: { alert: String(link.id) } }
  if (link.kind !== 'MONITOR' || !LINK_MONITOR_TYPES.includes(link.type)) return null
  if (link.type === 'ssl') {
    const domain = link.target || link.name
    return domain ? { tab: 'dashboard', params: { domain: String(domain), open: 'cert' } } : null
  }
  return { tab: link.type, params: { monitor: String(link.id) } }
}

/** İzleme türünün okunur adı (Alarm Geçmişi adları; SSL = Sertifika). */
export function monitorTypeLabel(t, type) {
  if (!LINK_MONITOR_TYPES.includes(type)) return t('or.pm.monitorGeneric')
  return t(`alh.mtype.${type === 'ssl' ? 'cert' : type}`)
}

/** Aramaya gidecek metin: kırpılmış, sınırlı; yetersizse null (istek gitmez). İzleme ≥ 2; alarm `#id` / sayı ya da ≥ 2. */
export function searchQuery(kind, raw) {
  const q = String(raw ?? '').trim().slice(0, LINK_SEARCH_MAX_CHARS)
  if (kind === 'ALERT' && /^#?\d{1,18}$/.test(q)) return q
  return q.length >= 2 ? q : null
}

/** PUT gövdesi: seçilen kayıt (ya da null = bağı kaldır) + sürüm. */
export function linkBody(version, item) {
  if (!item) return { version, link: null }
  const link = { kind: item.kind, id: item.id }
  if (item.kind === 'MONITOR') link.type = item.type
  return { version, link }
}
