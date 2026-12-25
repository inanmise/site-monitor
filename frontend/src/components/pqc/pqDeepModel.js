// Paket K-A (2026-12-25): kuantum geçişi — geniş ölçüm (grup matrisi, eski Kyber taslağı, HRR, yük dengeleyici
// düğümleri, PQ imzalı sertifikalar). SAF yardımcılar: SSL sekmesi satırları, sertifika penceresi ölçüm düğmesi, toplu
// tarama / tedarikçi satırları ve Kuantum Geçişi sayfası dağılım kartı AYNI kuralı okur.
//
// Kural: bilinmeyen asla yeşil değil. Grup matrisi BİLGİdir (hangi grup kabul ediliyor) — hükmü sunucu verir
// (PqcReadiness: taslak grup → RISK, hazır olmayan düğüm → RISK, ölçülemeyen düğüm → UNKNOWN). HRR "PQ yok" değildir:
// sunucu PQ'yu kabul ediyor, yalnız klasik pay gönderen istemciye bir tur fazlasına mal oluyor.

/** Ölçülen grup adları — sunucu {@code PqGroupMatrix.GROUPS} ile AYNI sıra (kapı: pqDeepModel.test.js). */
export const PQ_GROUPS = ['X25519MLKEM768', 'SecP256r1MLKEM768', 'SecP384r1MLKEM1024', 'MLKEM1024']

/** Eski (geri çekilmiş) Kyber taslak grubu — {@code PqGroupMatrix.G_DRAFT}. */
export const PQ_DRAFT_GROUP = 'X25519Kyber768Draft00'

/** Grup matrisi durumları — {@code PqGroupMatrix.STATUSES}. */
export const PQ_GROUP_STATUSES = ['ok', 'partial', 'no_tls13', 'failed']

/** Düğüm ölçümü durumları — {@code PqDeepFacts.NODE_STATUSES}. */
export const PQ_NODE_STATUSES = ['ok', 'partial', 'proxy', 'single', 'unresolved', 'blocked']

/** PQ imza aileleri — {@code PqSignatureAlgs.FAMILIES}. */
export const PQ_SIGNATURE_FAMILIES = ['ML-DSA', 'SLH-DSA']

/** Derin ölçümün geçerlilik süresi (gün) — {@code PqDeepFacts.DEEP_MAX_AGE_DAYS}. */
export const PQ_DEEP_MAX_AGE_DAYS = 8

const VALUES = ['yes', 'no', 'unknown']

function str(v) { return typeof v === 'string' ? v.trim() : '' }

/**
 * Grup matrisi görünümü (`pq_groups` haritası: `{status, groups{ad: yes|no|unknown}, draft, hrr}`; `pq_hrr` ayrıca).
 * Alan yoksa / çözülemezse null (eski sunucu, ölçülmemiş). Bilinmeyen değerler `unknown` okunur.
 */
export function groupsView(data) {
  const g = data?.pq_groups
  if (!g || typeof g !== 'object') return null
  const status = PQ_GROUP_STATUSES.includes(str(g.status)) ? str(g.status) : 'failed'
  const src = g.groups && typeof g.groups === 'object' ? g.groups : {}
  const groups = PQ_GROUPS.map((name) => {
    const v = str(src[name]).toLowerCase()
    return { name, state: VALUES.includes(v) ? v : 'unknown' }
  })
  const draftRaw = str(g.draft).toLowerCase()
  const draft = VALUES.includes(draftRaw) ? draftRaw : 'unknown'
  const hrrRaw = data?.pq_hrr != null ? data.pq_hrr : g.hrr
  const hrr = hrrRaw === true ? true : hrrRaw === false ? false : null
  const accepted = groups.filter((x) => x.state === 'yes').map((x) => x.name)
  const hybridYes = groups.some((x) => x.state === 'yes')
  const x25519 = groups.find((x) => x.name === 'X25519MLKEM768')
  // Sunucu kuralı (PqGroupMatrix.Result.draftOnly): taslak kabul + X25519MLKEM768 reddedildi + başka son grup yok.
  const draftOnly = draft === 'yes' && x25519?.state === 'no' && !hybridYes
  return { status, groups, accepted, draft, draftOnly, hrr }
}

/**
 * Düğüm görünümü (`pq_nodes`: `{status, total, ready, risk, unknown, nodes[{ip, tls13, kex, group, compat, level}]}`).
 * `unmeasured` = UNKNOWN düğümler + listelenmeyen adresler (toplam > liste). `allReady` yalnız HER düğüm ölçülüp hazırsa.
 */
export function nodesView(data) {
  const n = data?.pq_nodes
  if (!n || typeof n !== 'object') return null
  const status = PQ_NODE_STATUSES.includes(str(n.status)) ? str(n.status) : 'unresolved'
  const list = (Array.isArray(n.nodes) ? n.nodes : []).filter((x) => x && typeof x === 'object').slice(0, 8)
  const total = Number.isFinite(n.total) && n.total >= 0 ? n.total : list.length
  const count = (lvl) => list.filter((x) => str(x.level).toUpperCase() === lvl).length
  const ready = count('READY')
  const risk = count('RISK')
  const unmeasured = count('UNKNOWN') + list.filter((x) => !['READY', 'RISK', 'UNKNOWN'].includes(str(x.level).toUpperCase())).length
    + Math.max(0, total - list.length)
  const measured = (status === 'ok' || status === 'partial') && total >= 2
  const nodes = list.map((x) => ({
    ip: str(x.ip) || '—',
    level: ['READY', 'RISK', 'UNKNOWN'].includes(str(x.level).toUpperCase()) ? str(x.level).toUpperCase() : 'UNKNOWN',
    tls13: x.tls13 === true ? true : x.tls13 === false ? false : null,
    kex: str(x.kex).toUpperCase() || null,
    group: str(x.group) || null,
    compat: str(x.compat) || null,
  }))
  return {
    status, total, ready, risk, unmeasured, nodes, measured,
    allReady: measured && risk === 0 && unmeasured === 0 && ready === total,
  }
}

/** Düğüm özeti tonu: ok (hepsi hazır) · warn (en az biri hazır değil) · unknown (ölçülemeyen var / ölçülmedi). */
export function nodesTone(v) {
  if (!v || !v.measured) return 'unknown'
  if (v.risk > 0) return 'warn'
  if (v.allReady) return 'ok'
  return 'unknown'
}

/** Satır / kart verisinden PQ imza bilgisi (`pq_signature`, `pq_signature_family`, `pq_signature_verifiable`). */
export function pqSignatureOf(obj) {
  if (!obj || typeof obj !== 'object') return null
  const label = str(obj.pq_signature)
  if (!label) return null
  const family = PQ_SIGNATURE_FAMILIES.includes(str(obj.pq_signature_family)) ? str(obj.pq_signature_family) : null
  const v = obj.pq_signature_verifiable
  return { label, family, verifiable: v === true ? true : v === false ? false : null }
}

/** Derin ölçüm eski mi (sunucu `pq_deep_stale` yazar; yoksa ölçüm anından hesaplanır — bilinmeyen = eski değil). */
export function deepStale(data, now = Date.now()) {
  if (data?.pq_deep_stale === true) return true
  if (data?.pq_deep_stale === false) return false
  const at = Date.parse(str(data?.pq_deep_at))
  if (!Number.isFinite(at)) return false
  return now - at > PQ_DEEP_MAX_AGE_DAYS * 86400000
}

/** Ölçüm düğmesi yanıtını (`data`) önizleme verisine katar — yalnız derin alanlar; diğer alanlar korunur. */
export function mergeDeep(preview, res) {
  if (!preview || !res || typeof res !== 'object') return preview
  const next = { ...preview }
  for (const k of ['pq_groups', 'pq_hrr', 'pq_nodes', 'pq_deep_at']) {
    if (k in res) next[k] = res[k]
  }
  next.pq_deep_stale = false
  return next
}

/**
 * Kuantum Geçişi sayfası dağılım özeti (`/api/pqc/overview` → `pq_groups`). Alan yoksa null (eski sunucu → kart yok).
 * Sayılar sunucudan; eksik sayı 0 değil null (bilinmiyor) okunur.
 */
export function groupsSummaryView(overview) {
  const s = overview?.pq_groups
  if (!s || typeof s !== 'object') return null
  const n = (v) => (Number.isFinite(v) && v >= 0 ? v : null)
  const g = s.groups && typeof s.groups === 'object' ? s.groups : {}
  const groups = PQ_GROUPS.map((name) => {
    const r = g[name] && typeof g[name] === 'object' ? g[name] : {}
    return { name, yes: n(r.yes), no: n(r.no), unknown: n(r.unknown) }
  })
  const nodes = s.nodes && typeof s.nodes === 'object' ? s.nodes : {}
  return {
    measured: n(s.measured), stale: n(s.stale), notMeasured: n(s.not_measured), noTls13: n(s.no_tls13),
    draft: n(s.draft), draftOnly: n(s.draft_only), hrr: n(s.hrr), groups,
    nodes: {
      measured: n(nodes.measured), allReady: n(nodes.all_ready), someRisk: n(nodes.some_risk),
      someUnknown: n(nodes.some_unknown), proxy: n(nodes.proxy),
    },
  }
}

/**
 * Toplu tarama / tedarikçi satırı için kısa derin ölçüm parçaları — `[{key, args, tone}]` (ekranda satır, dışa aktarımda
 * metin). Ton: `warn` (taslak grup, hazır olmayan düğüm), `ok` (yalnız her düğüm ölçülüp hazırsa), `unknown`
 * (ölçülemedi), `muted` (bilgi). Grup kabulü bilgidir — yeşil değil. Alan yoksa boş dizi.
 */
export function deepParts(row) {
  const out = []
  const gv = groupsView(row)
  if (gv) {
    if (gv.status === 'no_tls13') out.push({ key: 'pqd.noTls13', args: [], tone: 'muted' })
    else if (gv.status === 'failed') out.push({ key: 'pqd.groupsFailed', args: [], tone: 'unknown' })
    else if (gv.accepted.length > 0) {
      out.push({ key: gv.status === 'partial' ? 'pqd.groupsPartial' : 'pqd.groups', args: [gv.accepted.join(', ')], tone: 'muted' })
    } else {
      out.push({ key: gv.status === 'partial' ? 'pqd.groupsNonePartial' : 'pqd.groupsNone', args: [], tone: gv.status === 'partial' ? 'unknown' : 'muted' })
    }
    if (gv.draft === 'yes') out.push({ key: gv.draftOnly ? 'pqd.draftOnly' : 'pqd.draft', args: [], tone: 'warn' })
    if (gv.hrr === true) out.push({ key: 'pqd.hrr', args: [], tone: 'muted' })
  }
  const nv = nodesView(row)
  if (nv) {
    if (nv.measured) {
      out.push({ key: 'pqd.nodes', args: [nv.ready, nv.total], tone: nodesTone(nv) })
    } else if (nv.status === 'proxy') {
      out.push({ key: 'pqd.nodesProxy', args: [], tone: 'unknown' })
    } else if (nv.status === 'unresolved' || nv.status === 'blocked') {
      out.push({ key: 'pqd.nodesUnmeasured', args: [], tone: 'unknown' })
    }
  }
  return out
}

/** `deepParts` metni (dışa aktarım; ayırıcı " · "). */
export function deepText(row, t) {
  return deepParts(row).map((p) => t(p.key, ...p.args)).join(' · ')
}
