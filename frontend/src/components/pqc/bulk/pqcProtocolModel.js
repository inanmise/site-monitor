// Kuantum geçişi paket K-B (2026-12-24) — SSH ve e-posta (MX) kuantum denetimlerinin SAF kuralları. Kodlar kalıcıdır ve
// Java `service/crypto/PqcProtocols` + `SshKexProbe` listelerinin ikizidir (test Java kaynağını okur). Bu denetimler
// PQC SERTİFİKA seviyesini asla değiştirmez; kendi kararları vardır. Bilinmeyen hiçbir yerde yeşil değil.

import { csvCell } from '../../../utils/csv.js'
import { foldSearchText } from '../../../utils/monitorFilters.js'

/** Karar kodları = Java `PqcProtocols.VERDICTS` (gösterim sırası). */
export const PROTO_VERDICTS = ['PQ_HYBRID', 'PARTIAL', 'CLASSIC_ONLY', 'UNKNOWN']
/** Başarısızlık / ölçülmeme nedenleri = Java `PqcProtocols.FAILURES` (sıra kalıcı). */
export const PROTO_FAILURES = ['CONNECT', 'NO_ANSWER', 'NOT_SSH', 'OLD_PROTOCOL', 'BAD_PACKET', 'TOO_LARGE', 'NO_KEXINIT',
  'STARTTLS', 'ALERT', 'BAD_REPLY', 'NO_KEYS', 'PROXY', 'BLOCKED', 'DNS', 'TIMEOUT', 'ERROR', 'NO_MX', 'NULL_MX',
  'NO_DOMAIN', 'MX_LOOKUP_FAILED', 'MX_UNMEASURED', 'TIME', 'HOST_LIMIT']
/** Hibrit SSH anahtar değişimi adları = Java `SshKexProbe.PQ_KEX`. */
export const SSH_PQ_KEX = ['mlkem768x25519-sha256', 'sntrup761x25519-sha512', 'sntrup761x25519-sha512@openssh.com',
  'mlkem768nistp256-sha256', 'mlkem1024nistp384-sha384']
/** Denetim türleri = Java `PqcHostList.KINDS`; protokol türleri bunların TLS dışı olanları. */
export const HOST_KINDS = ['tls', 'ssh', 'mail']
export const PROTO_KINDS = ['ssh', 'mail']

/** Rozet tonları: hibrit başarı, kısmi bilgi, yalnız klasik uyarı, bilinmeyen gri (asla yeşil değil). */
export const VERDICT_TONE = {
  PQ_HYBRID: 'border-success/40 bg-success/15 text-success',
  PARTIAL: 'border-primary/40 bg-primary/10 text-primary',
  CLASSIC_ONLY: 'border-warning/40 bg-warning/10 text-warning',
  UNKNOWN: 'border-border bg-muted text-muted-foreground',
}
/** Geçmiş şeridi hücre tonları (karar günleri). */
export const VERDICT_STRIP = {
  PQ_HYBRID: 'bg-success',
  PARTIAL: 'bg-primary/60',
  CLASSIC_ONLY: 'bg-warning',
  UNKNOWN: 'bg-muted-foreground/40',
}
/** Karar sırası (küçük = kötü); bilinmeyen en sonda. */
export const VERDICT_RANK = { CLASSIC_ONLY: 0, PARTIAL: 1, PQ_HYBRID: 2, UNKNOWN: 3 }

/** Satır (sonuç ya da tedarikçi satırı) bir protokol denetimi mi — `kind` yoksa (eski sunucu) TLS sayılır. */
export function isProtocolRow(r) {
  return !!r && PROTO_KINDS.includes(r.kind)
}

/** Satırın türü — tanınmayan / yok = 'tls'. */
export function kindOf(r) {
  return r && HOST_KINDS.includes(r.kind) ? r.kind : 'tls'
}

export function normalizeVerdict(v) {
  return PROTO_VERDICTS.includes(v) ? v : 'UNKNOWN'
}

/** Sonucun karar kodu (e-posta `mail_verdict`, SSH `ssh_verdict`); tanınmayan = UNKNOWN. */
export function verdictOf(r) {
  if (!isProtocolRow(r)) return 'UNKNOWN'
  return normalizeVerdict(r.kind === 'mail' ? r.mail_verdict : r.ssh_verdict)
}

/** Sonucun başarısızlık kodu (yoksa null; tanınmayan = ERROR). */
export function failureOf(r) {
  if (!isProtocolRow(r)) return null
  const f = r.kind === 'mail' ? r.mail_failure : r.ssh_failure
  if (f == null || f === '') return null
  return PROTO_FAILURES.includes(f) ? f : 'ERROR'
}

export function verdictKey(v) { return `pqp.proto.v.${normalizeVerdict(v)}` }
export function failureKey(f) { return `pqp.proto.f.${PROTO_FAILURES.includes(f) ? f : 'ERROR'}` }
export function kindKey(k) { return `pqp.proto.kind.${HOST_KINDS.includes(k) ? k : 'tls'}` }

/** Türün varsayılan portu (gösterimde varsayılan port yazılmaz; e-postada port hiç yazılmaz). */
export const DEFAULT_PORT = { tls: 443, ssh: 22, mail: 25 }

/** Ekranda ana bilgisayar etiketi: varsayılan dışı port eklenir; e-posta yalnız alan adı. */
export function hostLabel(r) {
  const kind = kindOf(r)
  if (kind === 'mail') return String(r?.host ?? '')
  return Number(r?.port) === DEFAULT_PORT[kind] ? String(r?.host ?? '') : `${r?.host}:${r?.port}`
}

/** Toplu tarama girdisi satırı (sunucunun ayrıştırıcısıyla aynı sözdizimi): ssh://, mx:, TLS 22'de https://. */
export function scanLine(h) {
  const kind = kindOf(h)
  const port = Number(h?.port)
  if (kind === 'ssh') return port === 22 ? `ssh://${h.host}` : `ssh://${h.host}:${port}`
  if (kind === 'mail') return `mx:${h.host}`
  if (port === 443) return h.host
  // TLS port 22: düz "host:22" SSH sayılır — https:// öneki TLS olarak korur
  return port === 22 ? `https://${h.host}:22` : `${h.host}:${port}`
}

/** Karar sayıları (her karar anahtarı, sıfırlar dâhil) — yalnız verilen türün satırları. */
export function countVerdicts(rows, kind = null) {
  const out = Object.fromEntries(PROTO_VERDICTS.map((v) => [v, 0]))
  for (const r of rows || []) {
    if (!isProtocolRow(r)) continue
    if (kind && r.kind !== kind) continue
    out[verdictOf(r)] += 1
  }
  return out
}

// Türkçe büyük / küçük harf ve aksanlar eşit (İ I ı i) — `foldSearchText`, düz tr-TR küçültme "MAIL"i "maıl" yapar.
function fold(s) {
  return foldSearchText(s || '')
}

/** Protokol sonuçlarını süz + sırala (kötüden iyiye, sonra ad). `kind` 'all' | ssh | mail; `verdict` 'all' | kod. */
export function filterProtocols(rows, { kind = 'all', verdict = 'all', q = '' } = {}) {
  const needle = fold(q).trim()
  return (rows || []).filter((r) => {
    if (!isProtocolRow(r)) return false
    if (kind !== 'all' && r.kind !== kind) return false
    if (verdict !== 'all' && verdictOf(r) !== verdict) return false
    if (needle) {
      const mx = Array.isArray(r.mx_hosts) ? r.mx_hosts.map((m) => m?.host).join(' ') : ''
      if (!fold(`${r.host}:${r.port} ${r.software || ''} ${mx}`).includes(needle)) return false
    }
    return true
  }).sort((a, b) => (VERDICT_RANK[verdictOf(a)] - VERDICT_RANK[verdictOf(b)])
    || String(a.host).localeCompare(String(b.host)) || (Number(a.port) - Number(b.port)))
}

/** E-posta sonucunun MX satırları (sunucu sırası; en çok 10). */
export function mxRowsOf(r) {
  if (!r || r.kind !== 'mail' || !Array.isArray(r.mx_hosts)) return []
  return r.mx_hosts.filter((m) => m && typeof m.host === 'string').slice(0, 10).map((m) => ({
    host: m.host,
    verdict: normalizeVerdict(m.verdict),
    failure: m.failure ? (PROTO_FAILURES.includes(m.failure) ? m.failure : 'ERROR') : null,
    notScanned: m.not_scanned ? (PROTO_FAILURES.includes(m.not_scanned) ? m.not_scanned : 'ERROR') : null,
    tls13: m.tls13 === true ? true : m.tls13 === false ? false : null,
    group: typeof m.group === 'string' && m.group ? m.group : null,
  }))
}

/** Satır ölçüldü mü (bir karar üretilebildi mi) — bilinmeyen karar ölçülmemiş sayılır. */
export function isMeasured(r) {
  return isProtocolRow(r) && r.status === 'ok' && verdictOf(r) !== 'UNKNOWN'
}

/**
 * Dışa aktarım satırları (başlık + veri) — protokol sonuçları ayrı sayfa / dosya. Bilinmeyen hücre boş; yazılım metni
 * sunucuda maskelenmiş (≤ 100) gelir, olduğu gibi yazılır.
 */
export function protocolExportRows(rows, t) {
  const head = [t('pqp.proto.x.kind'), t('pqp.proto.x.host'), t('pqp.proto.x.port'), t('pqp.proto.x.verdict'),
    t('pqp.proto.x.problem'), t('pqp.proto.x.software'), t('pqp.proto.x.pqKex'), t('pqp.proto.x.weak'),
    t('pqp.proto.x.mx'), t('pqp.proto.x.status')]
  const list = (l) => (Array.isArray(l) ? l.filter((x) => typeof x === 'string').join('; ') : '')
  const data = filterProtocols(rows).map((r) => {
    const f = failureOf(r)
    const mx = mxRowsOf(r).map((m) => `${m.host}: ${t(verdictKey(m.verdict))}${m.group ? ` (${m.group})` : ''}`).join('; ')
    return [
      t(kindKey(r.kind)), r.host, r.kind === 'mail' ? '' : r.port, t(verdictKey(verdictOf(r))),
      f ? t(failureKey(f)) : '', r.kind === 'ssh' ? (r.software || '') : '',
      r.kind === 'ssh' ? list(r.pq_kex) : '', r.kind === 'ssh' ? list(r.weak) : '', mx,
      isMeasured(r) ? t('pqb.res.ok') : t('pqb.res.unmeasured'),
    ]
  })
  return [head, ...data]
}

/** CSV (BOM, CRLF) — ortak `csvCell` (formül koruması); sayı hücresi yok, port metin olarak yazılır. */
export function protocolCsv(rows) {
  return `\uFEFF${rows.map((r) => r.map((v) => csvCell(v)).join(',')).join('\r\n')}\r\n`
}

/** Elle SSH denetimi düğmesi: port 22'de TCP / BANNER (protokol yok = TCP) — sunucu `MonitoringController.sshPqEligible`. */
export function sshPqEligible(m) {
  if (!m || Number(m.port) !== 22) return false
  const p = m.protocol == null ? 'TCP' : String(m.protocol).trim().toUpperCase()
  return p === 'TCP' || p === 'BANNER'
}

/**
 * Elle SSH denetimi yanıtı → ekran durumu: ok | limited | busy | unavailable | gone | unsupported | notSsh | denied |
 * unsure | failed. Eski pod (404 + NOT_FOUND kodu ya da 405) "bu sürümde yok"; kodsuz 404 izleme silinmiş.
 */
export function sshPqOutcome(res) {
  if (res?.success) return 'ok'
  const status = Number(res?.errorInfo?.status ?? res?.status)
  const code = res?.code ?? res?.errorInfo?.code
  if (status === 405 || (status === 404 && code === 'NOT_FOUND')) return 'unsupported'
  if (status === 404) return 'gone'
  if (status === 429 && code === 'PQC_SSH_BUSY') return 'busy'
  if (status === 429) return 'limited'
  if (status === 503 && code === 'PQC_SSH_UNAVAILABLE') return 'unavailable'
  if (status === 400 && code === 'PQC_SSH_NOT_SSH_PORT') return 'notSsh'
  if (status === 403) return 'denied'
  if (!status || status === 0 || status === 502 || status === 504 || code === 'REQUEST_TIMEOUT' || code === 'NETWORK_ERROR'
    || code === 'OFFLINE') return 'unsure'
  return 'failed'
}
