/**
 * Kuantum geçişi — "Nasıl düzeltilir" saf modeli (2026-12-12, kuantum geçişi paket F1). Seviye ve nedenler SUNUCUDAN
 * gelir (`PqcReadiness`); burada yalnız sunum: girdiyi tek biçime çevirme (önizleme yanıtı / Kuantum sayfası satırı),
 * hangi nedenin hangi rehbere yönlendirdiği, son tarihe kalan gün, P-256 halkası ve CA adları.
 *
 * <p>Bu dosya KATALOG İÇERMEZ (yapılandırma örnekleri `configExamples.js`, CA rehberi `caGuide.js`): sertifika penceresi
 * bunu doğrudan içe aktarır, kataloglar yalnız tembel `PqcFixGuide` parçasında yüklenir.
 */
import { isUploadResult, parseDn } from '../certmodal/sslModel.js'
import { PQC_REASONS, pqcOfRow } from './pqcModel.js'

/** Chrome'un P-256 CA kuralının yürürlük günü (sunucu `ChromeP256CaRule.ENFORCEMENT`, 00:00 UTC). */
export const PQC_DEADLINE_DAY = '2027-03-15'

/** Nedenin rehberi: sunucu yapılandırması (`config`) ya da CA / anahtar (`ca`). Sırası `PQC_REASONS` ile aynı. */
export const REASON_TARGET = {
  CHROME_P256_CA: 'ca',
  NO_TLS13: 'config',
  NO_PQ_KEX: 'config',
  LEAF_P256: 'ca',
  KEX_UNMEASURED: 'config',
  CHAIN_UNKNOWN: 'config',
  PRIVATE_PKI: 'ca',
  LARGE_HELLO_DROPPED: 'config',
  PQ_DRAFT_GROUP: 'config',
  PQ_NODE_NOT_READY: 'config',
  PQ_NODE_UNMEASURED: 'config',
}

/** P-256 halkası (sunucu `ChromeP256CaRule.LINK_*`). */
export const RINGS = ['INTERMEDIATE', 'ROOT', 'BOTH']

const HOST_RE = /^(?=.{1,253}$)(?:\*\.)?(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)*[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$/i

/** Europe/Istanbul takvim günü (sabit UTC+3, yaz saati yok). */
export function istanbulDay(ms) {
  const d = new Date((Number.isFinite(ms) ? ms : Date.now()) + 3 * 3600 * 1000)
  return d.toISOString().slice(0, 10)
}

/** Son tarihe kalan TAM gün (İstanbul günüyle; geçtiyse negatif, bugünse 0). */
export function daysToDeadline(now = Date.now(), day = PQC_DEADLINE_DAY) {
  const a = Date.parse(`${istanbulDay(now)}T00:00:00Z`)
  const b = Date.parse(`${day}T00:00:00Z`)
  if (!Number.isFinite(a) || !Number.isFinite(b)) return null
  return Math.round((b - a) / 86400000)
}

function ringOf(v) {
  const s = String(v ?? '').trim().toUpperCase()
  return RINGS.includes(s) ? s : null
}

function strOrNull(v) {
  return typeof v === 'string' && v.trim() ? v.trim() : null
}

function boolOrNull(v) {
  return v === true || v === false ? v : null
}

/** Etkilenen CA ad listesinden (RFC 2253) ekranda gösterilecek kısa adlar (CN, yoksa O, yoksa ham). */
export function caLabels(subjects) {
  if (!Array.isArray(subjects)) return []
  const out = []
  for (const s of subjects) {
    if (typeof s !== 'string' || !s.trim()) continue
    const dn = parseDn(s)
    const label = dn.CN || dn.O || s.trim()
    if (!out.includes(label)) out.push(label)
    if (out.length >= 10) break
  }
  return out
}

/**
 * CA eşleştirmesi için ad parçaları: etkilenen CA'ların O ve CN'i + düzenleyen (issuer) adı. Tekrarsız, ≤ 12.
 */
export function caNameParts(input) {
  const out = []
  const add = (v) => {
    const s = strOrNull(v)
    if (s && !out.includes(s) && out.length < 12) out.push(s)
  }
  for (const s of input?.subjects || []) {
    const dn = parseDn(s)
    add(dn.O); add(dn.CN)
  }
  add(input?.issuer)
  add(input?.issuerOrg)
  return out
}

/**
 * Tek girdi biçimi. `null` = seviye yok (eski sunucu) → hiçbir şey çizilmez.
 * @returns {{domain, port, level, reasons, ring, subjects, issuer, issuerOrg, tls13, kexGroup, upload}|null}
 */
function normalize({ domain, port, level, reasons, link, subjects, issuer, issuerOrg, tls13, kexGroup, upload }) {
  const p = pqcOfRow({ pqc_level: level, pqc_reasons: reasons })
  if (!p) return null
  return {
    domain: strOrNull(domain),
    port: Number.isInteger(port) && port > 0 && port <= 65535 ? port : null,
    level: p.level,
    reasons: p.reasons,
    ring: ringOf(link),
    subjects: Array.isArray(subjects) ? subjects.filter((s) => typeof s === 'string' && s.trim()).slice(0, 10) : [],
    issuer: strOrNull(issuer),
    issuerOrg: strOrNull(issuerOrg),
    tls13: boolOrNull(tls13),
    kexGroup: strOrNull(kexGroup),
    upload: upload === true || p.level === 'NOT_APPLICABLE',
  }
}

/** Sertifika penceresinin SSL önizleme yanıtı (`/check-preview`). */
export function fixInputFromPreview(data) {
  if (!data || typeof data !== 'object') return null
  const issuerDn = parseDn(data.issuer_dn)
  return normalize({
    domain: data.domain,
    port: typeof data.port === 'number' ? data.port : null,
    level: data.pqc_level,
    reasons: data.pqc_reasons,
    link: data.chrome_p256_ca_link,
    subjects: data.chrome_p256_ca_subjects,
    issuer: data.issuer_cn || issuerDn.CN || data.issuer || null,
    issuerOrg: data.issuer_o || issuerDn.O || null,
    tls13: data.tls13_supported,
    kexGroup: data.pq_kex_group,
    upload: isUploadResult(data),
  })
}

/** Kuantum sayfasının eylem listesi satırı (`/api/pqc/overview` → `top[]`). */
export function fixInputFromRow(row) {
  if (!row || typeof row !== 'object') return null
  return normalize({
    domain: row.domain,
    port: typeof row.port === 'number' ? row.port : null,
    level: row.level,
    reasons: row.reasons,
    link: row.chrome_p256_ca_link,
    subjects: null,
    issuer: row.issuer_cn,
    issuerOrg: null,
    tls13: row.tls13_supported,
    kexGroup: row.pq_kex_group,
    // paket H (2026-12-24): sunucu satırı yüklenen sertifikayı `uploaded` ile söyler — yapılandırma sekmesi gösterilmez
    // (bağlantı ölçülmez). Alan yoksa (eski sunucu) ağ satırı sayılır, bugünkü gibi.
    upload: row.uploaded === true,
  })
}

/** Neden kodları + rehber hedefi (bilinmeyen kod atlanır; sıra `PQC_REASONS`). */
export function stepsOf(input) {
  const set = new Set(input?.reasons || [])
  return PQC_REASONS.filter((c) => set.has(c)).map((code) => ({ code, target: REASON_TARGET[code] }))
}

/** Pencerede açılacak bölümler: yüklenen sertifikada sunucu yapılandırması yok (bağlantı ölçülmez). */
export function fixTabs(input) {
  return input?.upload ? ['steps', 'ca'] : ['steps', 'config', 'ca']
}

/** Sertifika penceresinde hangi kısayol düğmeleri (yapılandırma / CA rehberi) gösterilir. */
export function sectionLinks(input) {
  if (!input) return { config: false, ca: false }
  const steps = stepsOf(input)
  return {
    config: !input.upload && steps.some((s) => s.target === 'config'),
    ca: steps.some((s) => s.target === 'ca'),
  }
}

/** Yalnız geçerli bir host adı komuta girer; aksi hâlde yer tutucu (`example.com`). */
export function hostForCommand(domain) {
  const d = strOrNull(domain)
  return d && HOST_RE.test(d) && !d.startsWith('*.') ? d : 'example.com'
}

/** Son tarih satırının tonu: yalnız etkilenen (Kritik) seviyede kırmızı / turuncu; aksi nötr. */
export function deadlineTone(level, days) {
  if (level !== 'CRITICAL' || days == null) return 'neutral'
  if (days <= 30) return 'danger'
  return 'warning'
}
