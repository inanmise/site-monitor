/**
 * Kuantum Geçişi analiz sayfası — saf model (paket D, 2026-12-11). Sayılar sunucudan gelir (`GET /api/pqc/overview`,
 * Tüm Sertifikalar tablosuyla aynı liste ve kapsam); burada yalnız sunum: bağlantılar, oranlar, tonlar.
 * Bilinmeyen ASLA yeşil değildir; okunamayan alan "—" gösterilir, 0 değil.
 */
import { PQC_LEVELS, PQC_REASONS } from './pqcModel.js'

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
