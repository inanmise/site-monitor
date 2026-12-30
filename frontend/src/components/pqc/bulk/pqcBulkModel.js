// Kuantum geçişi paket B (2026-12-11) — toplu tarama ve tedarikçi listesi ekranlarının SAF kuralları.
// Bilinmeyen hiçbir yerde yeşil değil: yalnız READY "hazır" sayılır; ölçülemeyen satır UNKNOWN kalır.

import { PQC_LEVELS, reasonTexts } from '../pqcModel.js'
import { csvCell, csvNumber } from '../../../utils/csv.js'
import { isProtocolRow, normalizeVerdict, scanLine } from './pqcProtocolModel.js'
import { foldSearchText } from '../../../utils/monitorFilters.js'
import { deepText } from '../pqDeepModel.js'

/** Seviye sırası (küçük = kötü). Bilinmeyen / uygulanmaz en sonda — "sorun yok" sayılmaz, ayrı süzülür. */
export const LEVEL_RANK = { CRITICAL: 0, RISK: 1, PARTIAL: 2, UNKNOWN: 3, READY: 4, NOT_APPLICABLE: 5 }

/** Sonuç tablosu sıralamaları (ilk = varsayılan). */
export const RESULT_SORTS = ['level', 'host', 'days']

/** Tarama bitiş nedenleri = Java `PqcBulkScanService.END_REASONS`. */
export const END_REASONS = ['DEADLINE', 'CANCELLED', 'SHUTDOWN', 'STALE', 'ERROR']
/** Günlük satır durumları = Java `PqcWatchService.STATUSES`. */
export const WATCH_STATUSES = ['SCANNING', 'OK', 'ERROR', 'TIMEOUT', 'INTERRUPTED']

/** Görünüm anahtarı (URL `pqp_view`). */
export const PQP_VIEWS = ['overview', 'bulk', 'watch', 'vendors', 'compat']
export function normalizeView(v) {
  return PQP_VIEWS.includes(v) ? v : 'overview'
}

/** Koşan taramayı yoklama aralığı ve üst sınırı (sunucu süresi 15 dk + pay). */
export const POLL_MS = 2000
export const POLL_MAX_MS = 20 * 60 * 1000
/** Sunucunun kendi "bulunamadı" yanıtı (PQC_NOT_FOUND) art arda bu kadar gelirse tarama "silinmiş" sayılır. */
export const GONE_AFTER = 3

/** Dosyadan yükleme tavanı (bayt) — metin ayrıca 64 000 karakterle sınırlı. */
export const MAX_FILE_BYTES = 1024 * 1024

export function levelOf(r) {
  const l = r && typeof r.level === 'string' ? r.level : null
  return l && PQC_LEVELS.includes(l) ? l : 'UNKNOWN'
}

/**
 * Seviye sayıları — her seviye anahtarı (sıfırlar dâhil). Paket K-B: SSH / e-posta satırlarının PQC sertifika seviyesi
 * YOK (kendi kararları var) — seviye sayımına karışmaz.
 */
export function countLevels(results) {
  const out = Object.fromEntries(PQC_LEVELS.map((l) => [l, 0]))
  for (const r of results || []) if (!isProtocolRow(r)) out[levelOf(r)] += 1
  return out
}

/** Paket K-B: sonuçları TLS (sertifika) ve protokol (SSH / e-posta) satırlarına ayır — sıra korunur. */
export function splitResults(results) {
  const tls = []
  const proto = []
  for (const r of results || []) (isProtocolRow(r) ? proto : tls).push(r)
  return { tls, proto }
}

// Türkçe büyük / küçük harf ve aksanlar eşit (İ I ı i) — düz tr-TR küçültme "MAIL"i "maıl" yapar (paket K-B düzeltmesi).
function fold(s) {
  return foldSearchText(s || '')
}

/**
 * Süz + sırala. `level` = seviye kodu ya da 'all'; `q` ad içinde arar; `sort` RESULT_SORTS'tan.
 * Eşitlikte ad + port (kararlı sıra).
 */
export function filterSort(results, { level = 'all', q = '', sort = 'level' } = {}) {
  const needle = fold(q).trim()
  const rows = (results || []).filter((r) => {
    if (level !== 'all' && levelOf(r) !== level) return false
    if (needle && !fold(`${r.host}:${r.port}`).includes(needle)) return false
    return true
  })
  const byHost = (a, b) => String(a.host).localeCompare(String(b.host)) || (Number(a.port) - Number(b.port))
  const cmp = {
    level: (a, b) => (LEVEL_RANK[levelOf(a)] - LEVEL_RANK[levelOf(b)]) || byHost(a, b),
    host: byHost,
    days: (a, b) => {
      const da = Number.isFinite(a.days_remaining) ? a.days_remaining : Number.POSITIVE_INFINITY
      const db = Number.isFinite(b.days_remaining) ? b.days_remaining : Number.POSITIVE_INFINITY
      return (da - db) || byHost(a, b)
    },
  }[RESULT_SORTS.includes(sort) ? sort : 'level']
  return rows.sort(cmp)
}

/** Yüzde ilerleme (0–100) — toplam bilinmiyorsa null. */
export function progressPct(scan) {
  const total = Number(scan?.total)
  const done = Number(scan?.done)
  if (!Number.isFinite(total) || total <= 0 || !Number.isFinite(done)) return null
  return Math.max(0, Math.min(100, Math.floor((done / total) * 100)))
}

/** Sonuçları sonuç kimliğine (i) göre birleştir — yinelenen yanıt aynı satırı iki kez eklemez. */
export function mergeResults(prev, incoming) {
  const map = new Map((prev || []).map((r) => [r.i, r]))
  for (const r of incoming || []) map.set(r.i, r)
  return [...map.values()]
}

/** Eski pod: 404 / 405 ve bizim kodumuz değil → "bu sürümde yok". */
export function isUnsupported(res) {
  const status = Number(res?.errorInfo?.status ?? res?.status)
  const code = res?.code ?? res?.errorInfo?.code
  if (status === 405) return true
  return status === 404 && code !== 'PQC_NOT_FOUND'
}

/** Satırın "neden ölçülemedi" metin anahtarı (yoksa null). */
export function unmeasuredKey(r) {
  if (!r) return null
  if (r.status === 'timeout') return 'pqb.res.timeout'
  if (r.status === 'not_scanned') return 'pqb.res.notScanned'
  if (r.status === 'error') return 'pqb.res.unmeasured'
  return null
}

/** Dışa aktarım satırları (başlık + veri); hücre bilinmiyorsa boş. */
export function exportRows(results, t) {
  const head = [t('pqb.x.host'), t('pqb.x.port'), t('pqb.x.level'), t('pqb.x.reasons'), t('pqb.x.tls13'),
    t('pqb.x.pqKex'), t('pqb.x.group'), t('pqb.x.chain'), t('pqb.x.issuer'), t('pqb.x.notAfter'), t('pqb.x.days'),
    t('pqb.x.key'), t('pqb.x.status'), t('pqb.x.problem'), t('pqb.x.deep')]
  const yn = (v) => (v === true ? t('pqb.yes') : v === false ? t('pqb.no') : '')
  const rows = filterSort((results || []).filter((r) => !isProtocolRow(r)), { sort: 'level' }).map((r) => [
    r.host, r.port, t(`pqc.level.${levelOf(r)}`),
    reasonTexts(t, r.reasons).join('; '),
    yn(r.tls13), r.pq_kex ? t(kexKey(r.pq_kex)) : '', r.pq_group || '',
    r.chrome_p256 ? t(chainKey(r.chrome_p256)) : '', r.issuer_cn || '', r.not_after || '',
    Number.isFinite(r.days_remaining) ? r.days_remaining : '',
    r.key_alg ? `${r.key_alg}${r.key_size ? ` ${r.key_size}` : ''}` : '',
    unmeasuredKey(r) ? t(unmeasuredKey(r)) : t('pqb.res.ok'), r.error || '',
    r.status === 'ok' ? deepText(r, t) : '',
  ])
  return [head, ...rows]
}

/**
 * CSV (BOM, CRLF) — ortak kural `utils/csv.js` `csvCell` (tırnaklama + formül nötrleme). Formül koruması YALNIZ metne:
 * kodun ürettiği sonlu sayı (süresi geçmiş sertifikanın -5 günü) `csvNumber` ile sayı kalır — `'-5` metin olurdu.
 */
export function toCsv(rows) {
  const cell = (v) => (typeof v === 'number' && Number.isFinite(v) ? csvCell(csvNumber(v)) : csvCell(v))
  return `\uFEFF${rows.map((r) => r.map(cell).join(',')).join('\r\n')}\r\n`
}

/**
 * Envantere eklenebilir mi: YALNIZ ölçülmüş (`status: ok`) satır (paket H, 2026-12-24 — ulaşılamayan / zaman aşımına
 * uğrayan / taranmayan sunucu önerilmez). Alan adı envanter anahtarına uymayan (IP) satır da eklenebilir.
 */
export function canAddToInventory(r) {
  return !!r && !isProtocolRow(r) && r.status === 'ok' && typeof r.host === 'string' && r.host.length > 0 && r.host.length <= 253
}

/**
 * Tedarikçi sunucularından toplu tarama isteği (paket H): satırın kendi vekil seçimi taşınır. Hepsi vekilli → vekil
 * işaretli; karışık → işaretsiz + `mixed` (toplu taramada tek seçim var — görünüm bunu söyler); en çok `max` sunucu.
 */
export function watchScanRequest(hosts, max) {
  const list = (Array.isArray(hosts) ? hosts : []).slice(0, max)
  const proxied = list.filter((h) => h?.use_proxy === true).length
  return {
    // paket K-B: satırın türü korunur (ssh://, mx:, port 22'de TLS https://) — sunucunun ayrıştırıcısıyla aynı sözdizimi
    text: list.map(scanLine).join('\n'),
    useProxy: list.length > 0 && proxied === list.length,
    mixed: proxied > 0 && proxied < list.length,
    proxied,
    total: list.length,
  }
}

/**
 * Envanter ekleme gövdesi (mevcut `POST /api/admin/inventory` sözleşmesi, snake_case). Port 443 dışıysa yazılır;
 * 7/24 kararı çağırandan.
 */
export function inventoryBody(r, { teamId, nocNotify = false, useProxy = false } = {}) {
  const body = { domain: r.host, port: Number(r.port) || 443, team_id: teamId, active: true, use_proxy: !!useProxy }
  if (nocNotify) body.noc_notify = true
  return body
}

/** Envanter ekleme yanıtı → satır sonucu: done | exists | denied | invalid | unknown | failed. */
export function addOutcome(res) {
  if (res?.success) return 'done'
  const status = Number(res?.errorInfo?.status ?? res?.status)
  const code = res?.code ?? res?.errorInfo?.code
  if (code === 'DOMAIN_EXISTS' || status === 409) return 'exists'
  if (status === 403) return 'denied'
  if (status === 400) return 'invalid'
  if (!status || status === 0 || status >= 502) return 'unknown'
  return 'failed'
}

/**
 * Tedarikçi geçmiş şeridi: bugün dâhil son `days` gün (eski → yeni); ölçümü olmayan gün `status: null` (gri, asla yeşil).
 * Günler İstanbul takvim günü (`yyyy-MM-dd`, sunucunun `today`'inden geriye UTC aritmetiğiyle).
 */
export function historyStrip(history, today, days = 30) {
  const byDay = new Map((history || []).map((d) => [d.day, d]))
  const [y, m, d] = String(today || '').split('-').map(Number)
  if (!y || !m || !d) return []
  const out = []
  for (let i = days - 1; i >= 0; i--) {
    const dt = new Date(Date.UTC(y, m - 1, d - i))
    const key = dt.toISOString().slice(0, 10)
    const row = byDay.get(key)
    // paket K-B: protokol günü (SSH / e-posta) seviye değil karar taşır — ayrı alan, asla seviye sayılmaz
    const proto = row?.kind === 'ssh' || row?.kind === 'mail'
    out.push({
      day: key,
      status: row?.status ?? null,
      level: row?.status === 'OK' && !proto ? levelOf(row) : null,
      verdict: row?.status === 'OK' && proto ? normalizeVerdict(row.verdict) : null,
      kind: proto ? row.kind : null,
    })
  }
  return out
}

/**
 * Geçmiş şeridi hücresinin türü (paket H): seviyeli ölçüm `level`, bugün sürmekte olan ölçüm `running` (nötr — henüz
 * sonuç yok, uyarı değil), başarısız / yarıda kalan ölçüm `failed` (uyarı), ölçüm yok `none` (gri).
 */
export function stripCellKind(c) {
  if (c?.status === 'SCANNING') return 'running'
  if (c?.level) return 'level'
  if (c?.verdict) return 'verdict'
  if (c?.status) return 'failed'
  return 'none'
}

/**
 * Tedarikçi listesi özet kutucukları: seviye sayıları (son ölçüme göre), ölçülmemiş ve kötüleşen sayısı. Paket K-B:
 * SSH / e-posta satırları seviye sayımına girmez; kararları `verdicts`'te (sıfırlar dâhil), `protocol` = satır sayısı.
 * Kararı bilinmeyen protokol satırı ölçülmemiş sayılır (asla "hibrit").
 */
export function watchSummary(hosts) {
  const levels = Object.fromEntries(PQC_LEVELS.map((l) => [l, 0]))
  const verdicts = { PQ_HYBRID: 0, PARTIAL: 0, CLASSIC_ONLY: 0, UNKNOWN: 0 }
  let unmeasured = 0
  let worse = 0
  let protocol = 0
  for (const h of hosts || []) {
    if (isProtocolRow(h)) {
      protocol += 1
      const v = h.last_status === 'OK' && h.last_verdict ? normalizeVerdict(h.last_verdict) : null
      if (v && v !== 'UNKNOWN') verdicts[v] += 1
      else unmeasured += 1
    } else if (h.last_status === 'OK' && h.last_level) levels[levelOf({ level: h.last_level })] += 1
    else unmeasured += 1
    if (h.change?.direction === 'worse') worse += 1
  }
  return { total: (hosts || []).length, levels, unmeasured, worse, protocol, verdicts }
}

/** PQ anahtar değişimi değerleri = Java `PqKeyExchangeProbe.Result`; zincir = `ChromeP256CaRule` sonuçları. */
export const KEX_VALUES = ['SUPPORTED', 'NOT_SUPPORTED', 'UNKNOWN']
export const CHAIN_VALUES = ['AFFECTED', 'OK', 'PRIVATE', 'UNKNOWN']
/** Ölçülemeyen satırın neden kodları (sunucu `unmeasured(…, reason)`; bitiş nedenleri küçük harfle). */
export const WHY_CODES = ['deadline', 'cancelled', 'shutdown', 'stale', 'error', 'rejected', 'probe_failed', 'host_cap', 'unknown']

export function kexKey(v) { return KEX_VALUES.includes(v) ? `pqb.kex.${v}` : 'pqb.kex.UNKNOWN' }
export function chainKey(v) { return CHAIN_VALUES.includes(v) ? `pqb.chain.${v}` : 'pqb.chain.UNKNOWN' }
export function whyKey(v) { return WHY_CODES.includes(v) ? `pqb.why.${v}` : 'pqb.why.unknown' }
export const SCAN_STATUSES = ['RUNNING', 'DONE', 'CANCELLED', 'INTERRUPTED', 'FAILED']
export function statusKey(v) { return SCAN_STATUSES.includes(v) ? `pqb.status.${v}` : 'pqb.status.FAILED' }
export function endKey(v) { return END_REASONS.includes(v) ? `pqb.end.${v}` : 'pqb.end.ERROR' }
