/**
 * Kuantum Geçişi analiz sayfası — saf model (paket D, 2026-12-11). Sayılar sunucudan gelir (`GET /api/pqc/overview`,
 * Tüm Sertifikalar tablosuyla aynı liste ve kapsam); burada yalnız sunum: bağlantılar, oranlar, tonlar.
 * Bilinmeyen ASLA yeşil değildir; okunamayan alan "—" gösterilir, 0 değil.
 */
import { PQC_LEVELS, PQC_REASONS, reasonTexts } from './pqcModel.js'

/** Seviye çubuğu dolgu renkleri (durum renkleri yalnız ilgili seviyede; bilinmeyen gri). */
export const PQC_BAR = {
  CRITICAL: 'bg-destructive',
  RISK: 'bg-orange-500',
  PARTIAL: 'bg-warning',
  READY: 'bg-success',
  UNKNOWN: 'bg-muted-foreground/45',
  NOT_APPLICABLE: 'bg-muted-foreground/20',
}

/** Sayı mı (sunucu alanı yok / bozuksa null — "—"). */
export function num(v) {
  return typeof v === 'number' && Number.isFinite(v) ? v : null
}

/** Seviye sayıları, sunucunun sırasıyla; bilinmeyen anahtar atlanır, eksik seviye null. */
export function levelCounts(data) {
  const lv = data?.levels || {}
  return PQC_LEVELS.map((level) => ({ level, count: num(lv[level]) }))
}

/** Neden sayıları, `PqcReadiness.REASONS` sırasıyla; sıfırlar da döner (ekranda sıfırlar sönük). */
export function reasonCounts(data) {
  const r = data?.reasons || {}
  return PQC_REASONS.map((code) => ({ code, count: num(r[code]) }))
}

/**
 * Yığılmış çubuk dilimleri: toplamın yüzdesi, en az 0,8 % görünür (sıfır olmayan dilim hiç kaybolmaz), toplam 0 → [].
 * Yüzdeler ekran içindir; sayılar her zaman ayrıca yazılır.
 */
export function barSegments(data) {
  const rows = levelCounts(data).filter((r) => (r.count || 0) > 0)
  const total = rows.reduce((s, r) => s + r.count, 0)
  if (!total) return []
  return rows.map((r) => ({ ...r, pct: Math.max(0.8, (r.count / total) * 100) }))
}

/**
 * Sunum PDF'inin seviye çubuğu dikdörtgenleri (paket H, 2026-12-24): her sıfır olmayan dilim en az {@code minW} genişlikte,
 * toplam hiçbir zaman {@code width}'i aşmaz (aşarsa hepsi aynı oranda küçültülür) — eski kod küçük dilimlerin taban
 * genişliğiyle çubuğun sonunu geçip negatif genişlikte dikdörtgen çiziyordu. Saf; [{level, x, w}] döner.
 */
export function pdfBarRects(levels, x0, width, minW = 2) {
  const rows = (Array.isArray(levels) ? levels : []).filter((r) => (num(r?.count) || 0) > 0)
  const total = rows.reduce((s, r) => s + r.count, 0)
  if (!total || !(width > 0)) return []
  const raw = rows.map((r) => Math.max(minW, (r.count / total) * width))
  const sum = raw.reduce((s, w) => s + w, 0)
  const k = sum > width ? width / sum : 1
  let x = x0
  return rows.map((r, i) => {
    const w = raw[i] * k
    const rect = { level: r.level, x, w }
    x += w
    return rect
  })
}

/** Oran (0–100, tek ondalık, aşağı yuvarlanır — "%100" yalnız gerçekten hepsiyse). */
export function pctOf(part, total) {
  if (num(part) == null || num(total) == null || total <= 0) return null
  if (part >= total) return 100
  return Math.floor((part / total) * 1000) / 10
}

/** Geri sayım tonu: geçti → destructive, ≤ 30 gün → destructive, ≤ 120 → warning, aksi nötr. */
export function countdownTone(daysLeft) {
  const d = num(daysLeft)
  if (d == null) return 'neutral'
  if (d <= 30) return 'danger'
  if (d <= 120) return 'warning'
  return 'neutral'
}

/**
 * Tüm Sertifikalar tablosuna giden bağlantı parametreleri (sayılar aynı listeyi sayar):
 * `c_pq` seviye, `c_team` takım kimliği (`__none__` takımsız), `c_scope` her zaman (`mine` | `all`).
 */
export function allLink({ level, teamId, teamless, scope } = {}) {
  const p = {}
  if (level && PQC_LEVELS.includes(level)) p.c_pq = level
  if (teamless) p.c_team = '__none__'
  else if (teamId != null) p.c_team = String(teamId)
  // kapsam HER ZAMAN gönderilir: yoksa tablo kendi kayıtlı görünümündeki kapsamı açar ve sayı tutmaz
  p.c_scope = scope === 'all' ? 'all' : 'mine'
  p.c_sort = 'pqc|asc'   // tablonun sıralama biçimi (alan|yön): en kötü seviye önce
  return p
}

/** Takım satırının en kötü seviyesi (ton için); hiç kayıt yoksa null. */
export function worstLevel(levels) {
  for (const l of PQC_LEVELS) if ((num(levels?.[l]) || 0) > 0) return l
  return null
}

/** Sayfanın genel hükmü: unknown ağırlıklıysa "unknown", kritik varsa "critical", … — renk + cümle seçimi. */
export function verdict(data) {
  const lv = data?.levels
  if (!lv) return 'unknown'
  const total = num(data?.total)
  if (!total) return 'empty'
  if ((lv.CRITICAL || 0) > 0) return 'critical'
  if ((lv.RISK || 0) > 0) return 'risk'
  if ((lv.UNKNOWN || 0) > 0) return 'unknown'
  if ((lv.PARTIAL || 0) > 0) return 'partial'
  if ((lv.READY || 0) > 0) return 'ready'
  // yalnız yüklenen sertifikalar (ağ ucu yok): ölçülecek bir şey yok — "bir sonraki kontrol ölçer" demez
  if ((lv.NOT_APPLICABLE || 0) > 0 && !(lv.UNKNOWN || 0)) return 'uploaded'
  return 'unknown'
}

/**
 * Yenileme takvimi (paket D2): kritik sertifikaların bitiş ayları. `months` sunucudan (İstanbul ayı, artan), her ay için
 * kural tarihinden (`deadline`, YYYY-MM-DD) önce mi. Alan yoksa (eski sunucu) null — kart çizilmez.
 */
export function expiryCalendar(data) {
  const e = data?.critical_expiry
  if (!e || typeof e !== 'object') return null
  const deadlineMonth = typeof data?.deadline === 'string' ? data.deadline.slice(0, 7) : null
  const months = (Array.isArray(e.months) ? e.months : [])
    .filter((m) => m && typeof m.month === 'string' && /^\d{4}-\d{2}$/.test(m.month) && num(m.count) != null)
    .map((m) => {
      // Sunucu ay başına kural tarihinden ÖNCE biten sayıyı da gönderir (`before`); kural ayı (Mart 2027) iki renge bölünür.
      // Alan yoksa (eski sunucu) ay karşılaştırması: kural ayından önceki ay tümüyle "önce".
      const sent = num(m.before)
      const beforeCount = sent != null ? Math.max(0, Math.min(m.count, sent))
        : (deadlineMonth != null && m.month < deadlineMonth ? m.count : 0)
      return { month: m.month, count: m.count, beforeCount, afterCount: m.count - beforeCount,
        before: beforeCount === m.count && m.count > 0, deadlineMonth: m.month === deadlineMonth }
    })
  const max = months.reduce((a, m) => Math.max(a, m.count), 0)
  return { before: num(e.before_deadline), after: num(e.after_deadline), unknown: num(e.unknown), expired: num(e.expired), months, max,
    truncated: e.months_truncated === true }
}

/** Eğilim noktaları: seviye sayıları sayıya çevrilir; bozuk nokta atlanır; "uygulanmaz" grafiğe girmez. */
export const TREND_LEVELS = ['CRITICAL', 'RISK', 'PARTIAL', 'READY', 'UNKNOWN']
export function trendPoints(series) {
  const pts = Array.isArray(series?.points) ? series.points : []
  return pts.filter((p) => p && typeof p.day === 'string').map((p) => {
    const o = { day: p.day }
    for (const l of TREND_LEVELS) o[l] = num(p[l]) ?? 0
    o.ACTION = o.CRITICAL + o.RISK
    return o
  })
}

/**
 * Ekran okuyucu tablosu için seyreltilmiş satırlar (paket H): ilk ve son nokta her zaman, aradakiler eşit aralıkla,
 * en çok {@code max}. 365 günlük seriyi 365 satırlık tabloya çevirmez. Saf.
 */
export function sampleRows(points, max = 12) {
  const list = Array.isArray(points) ? points : []
  if (max < 2) return list.slice(0, Math.max(0, max))
  if (list.length <= max) return list.slice()
  const out = []
  const step = (list.length - 1) / (max - 1)
  for (let i = 0; i < max; i++) out.push(list[Math.round(i * step)])
  return out
}

/** İki uç arasındaki değişim (kritik + risk); iki noktadan azsa null. */
export function trendDelta(points) {
  if (!Array.isArray(points) || points.length < 2) return null
  return points[points.length - 1].ACTION - points[0].ACTION
}

/**
 * Bitiş tarihini İstanbul gününe çevirir (sunucunun kural tarihi karşılaştırmasıyla aynı takvim). Saat dilimsiz
 * zaman damgası UTC sayılır (sunucunun parseInstant kuralı); yalnız tarih olduğu gibi kalır; okunamayan boş.
 */
export function istanbulDay(raw) {
  if (typeof raw !== 'string' || !raw) return ''
  if (/^\d{4}-\d{2}-\d{2}$/.test(raw)) return raw
  // bölge YALNIZ sonda: `Z` / `±HH:MM` / `±HHMM` (2026-12-24, paket H — eski ifadede ters bölü yoktu, `Z` her yerde eşleşirdi)
  const iso = /(?:[zZ]|[+-]\d{2}:?\d{2})$/.test(raw) ? raw : `${raw}Z`
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return raw.slice(0, 10)
  return new Intl.DateTimeFormat('en-CA', { timeZone: 'Europe/Istanbul', year: 'numeric', month: '2-digit', day: '2-digit' }).format(d)
}

/** Dışa aktarım sayfaları (ilk satır başlık). Bilinmeyen değer boş hücre, asla 0. */
export function exportSheets(data, t) {
  const v = (x) => (num(x) == null ? '' : x)
  const summary = [[t('pqp.x.field'), t('pqp.x.value')],
    [t('pqp.x.deadline'), data?.deadline || ''], [t('pqp.x.daysLeft'), v(data?.days_left)],
    [t('pqp.x.total'), v(data?.total)], [t('pqp.x.networkTotal'), v(data?.network_total)]]
  for (const { level, count } of levelCounts(data)) summary.push([t(`pqc.level.${level}`), v(count)])
  const tls = data?.tls13 || {}
  summary.push([t('pqp.x.tls13Yes'), v(tls.yes)], [t('pqp.x.tls13No'), v(tls.no)], [t('pqp.x.tls13Unknown'), v(tls.unknown)])
  const ch = data?.chain || {}
  summary.push([t('pqp.x.chainAffected'), v(ch.affected)], [t('pqp.x.chainPrivate'), v(ch.private)],
    [t('pqp.x.chainOk'), v(ch.ok)], [t('pqp.x.chainUnknown'), v(ch.unknown)])
  const teams = [[t('pqp.colTeam'), ...PQC_LEVELS.map((l) => t(`pqc.short.${l}`)), t('pqp.colTotal')]]
  for (const r of Array.isArray(data?.by_team) ? data.by_team : []) {
    teams.push([r.team_id == null ? t('pqp.teamNone') : (r.team_name || t('pqp.teamUnnamed')),
      ...PQC_LEVELS.map((l) => v(r.levels?.[l])), v(r.total)])
  }
  const actions = [[t('pqp.x.domain'), t('pqp.x.port'), t('pqp.x.level'), t('pqp.x.reasons'), t('pqp.colTeam'),
    t('pqp.x.tier'), t('pqp.x.issuer'), t('pqp.x.notAfter'), t('pqp.x.kexGroup'), t('pqp.x.tls13')]]
  for (const r of Array.isArray(data?.top) ? data.top : []) {
    const reasons = reasonTexts(t, r.reasons).join('; ')
    actions.push([r.domain || '', v(r.port), PQC_LEVELS.includes(r.level) ? t(`pqc.level.${r.level}`) : '', reasons,
      r.team_id == null ? t('pqp.teamNone') : (r.team_name || ''), v(r.tier), r.issuer_cn || '',
      istanbulDay(r.not_after), r.pq_kex_group || '',
      r.tls13_supported === true ? t('pqp.x.yes') : r.tls13_supported === false ? t('pqp.x.no') : ''])
  }
  const cal = expiryCalendar(data)
  const calendar = [[t('pqp.x.month'), t('pqp.x.criticalCount')]]
  for (const m of cal?.months || []) calendar.push([m.month, m.count])
  return { summary, teams, actions, calendar, actionsTruncated: data?.top_truncated === true }
}


// ── Paket F3 (2026-12-12): rapor — CBOM, yönetici sunumu, kök katalog tazeliği ─────────────────────────────────────

/**
 * Gömülü Chrome Root Store kataloğunun künyesi (`data.catalog` — sayfa; `health.pqc_catalog` — Sistem Sağlığı).
 * Alan yoksa / bozuksa null (eski sunucu → satır çizilmez). `stale` yalnız sunucu açıkça true / false dediyse; aksi null
 * (bilinmeyen asla "taze" değil, "bayat" da iddia edilmez).
 */
export function catalogInfo(cat) {
  if (!cat || typeof cat !== 'object') return null
  const version = num(cat.version)
  const retrieved = typeof cat.retrieved === 'string' && /^\d{4}-\d{2}-\d{2}$/.test(cat.retrieved) ? cat.retrieved : null
  if (version == null && !retrieved) return null
  return {
    version, retrieved, ageDays: num(cat.age_days), staleAfter: num(cat.stale_after_days),
    stale: cat.stale === true ? true : cat.stale === false ? false : null,
  }
}

/** CBOM indirme sonucunun türü: ok | truncated | unsupported (eski pod 404 / 405) | limited (429) | download | failed. */
export function cbomOutcome(res) {
  if (res?.success) return res.truncated ? 'truncated' : 'ok'
  const status = Number(res?.errorInfo?.status ?? res?.status)
  if (res?.code === 'DOWNLOAD_FAILED') return 'download'
  if (status === 404 || status === 405) return 'unsupported'
  if (status === 429) return 'limited'
  return 'failed'
}

/** "CN=Örnek CA, O=…" → "Örnek CA"; CN yoksa ilk 80 karakter (sunumda tek satır kalsın). */
export function caShortName(dn) {
  if (typeof dn !== 'string' || !dn.trim()) return ''
  const s = dn.trim()
  const i = s.toUpperCase().indexOf('CN=')
  if (i >= 0) {
    const rest = s.slice(i + 3)
    const end = rest.indexOf(',')
    const cn = (end >= 0 ? rest.slice(0, end) : rest).trim()
    if (cn) return cn.length > 80 ? `${cn.slice(0, 79)}…` : cn
  }
  return s.length > 80 ? `${s.slice(0, 79)}…` : s
}

/** Önerilen eylem kodları (sırasıyla; uygulanabilir olan ilk üçü sunuma girer). */
export const PRESENTATION_ACTIONS = ['renewCritical', 'enableKex', 'measureUnknown', 'reviewPartial', 'trackSuppliers', 'keepWatching']

/**
 * Tek sayfalık yönetici sunumunun saf modeli. Bilinmeyen sayı null ("—" basılır), asla 0 uydurulmaz. En çok 5 CA
 * (`by_ca`, sunucunun sırasıyla) ve CRITICAL sayısına göre en çok 5 takım (yalnız CRITICAL > 0).
 */
export function presentationModel(data) {
  const lv = data?.levels || {}
  const days = num(data?.days_left)
  const cas = (Array.isArray(data?.by_ca) ? data.by_ca : [])
    .filter((r) => r && typeof r.name === 'string' && num(r.count) != null)
    .slice(0, 5).map((r) => ({ name: caShortName(r.name), count: r.count }))
  const teams = (Array.isArray(data?.by_team) ? data.by_team : [])
    .filter((r) => r && (num(r.levels?.CRITICAL) || 0) > 0)
    .map((r) => ({ teamId: r.team_id ?? null, name: r.team_name || null, critical: r.levels.CRITICAL, total: num(r.total) }))
    .sort((a, b) => b.critical - a.critical || String(a.name || '').localeCompare(String(b.name || ''), 'tr'))
    .slice(0, 5)
  const has = (l) => (num(lv[l]) || 0) > 0
  const applicable = {
    renewCritical: has('CRITICAL'), enableKex: has('RISK'), measureUnknown: has('UNKNOWN'), reviewPartial: has('PARTIAL'),
    trackSuppliers: true, keepWatching: true,
  }
  const actions = PRESENTATION_ACTIONS.filter((a) => applicable[a]).slice(0, 3)
  return {
    days, deadline: typeof data?.deadline === 'string' ? data.deadline : null,
    verdict: verdict(data), levels: levelCounts(data), total: num(data?.total),
    caTotal: num(data?.by_ca_total), cas, teams, actions,
    critical: num(lv.CRITICAL), risk: num(lv.RISK), unknown: num(lv.UNKNOWN), partial: num(lv.PARTIAL),
    catalog: catalogInfo(data?.catalog), scope: data?.scope === 'all' ? 'all' : 'mine',
  }
}

/**
 * Özel PKI envanteri (2026-12-12, paket F4): `/api/pqc/overview` `private_pki` bloğu → ekran modeli. Blok yoksa (eski
 * sunucu) null — bölüm çizilmez; sayılar bilgi amaçlıdır (Chrome kuralı özel köklere uygulanmaz).
 */
export function privatePkiView(data) {
  const p = data?.private_pki
  if (!p || typeof p !== 'object') return null
  const groups = (Array.isArray(p.groups) ? p.groups : []).map((g, i) => {
    const domains = Array.isArray(g?.domains) ? g.domains.filter((d) => typeof d === 'string' && d) : []
    const teams = Array.isArray(g?.teams) ? g.teams.filter((x) => typeof x === 'string' && x) : []
    return {
      key: `${i}:${g?.issuer ?? ''}`,
      issuer: typeof g?.issuer === 'string' && g.issuer ? g.issuer : null,
      issuerDn: typeof g?.issuer_dn === 'string' && g.issuer_dn ? g.issuer_dn : null,
      count: num(g?.count),
      domains,
      domainsMore: Math.max(0, num(g?.domains_more)),
      teams,
      teamsMore: Math.max(0, num(g?.teams_total) - teams.length),
      teamless: Math.max(0, num(g?.teamless)),
      // paket K-A: kuantum dirençli imzalı (ML-DSA / SLH-DSA) sertifika sayısı; alan yoksa (eski sunucu) null → çizilmez
      pqSigned: num(g?.pq_signed),
    }
  })
  return {
    total: num(p.total),
    groups,
    groupsMore: Math.max(0, num(p.groups_total) - groups.length),
    pqSigned: num(p.pq_signed),
  }
}
