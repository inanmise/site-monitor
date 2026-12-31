/**
 * Kuantum geçişi hazırlığı — saf model (2026-12-11, kuantum geçişi paket C). SEVİYE SUNUCUDA HESAPLANIR
 * (`service/crypto/PqcReadiness`): burada yalnız sunum — seviye sırası, ton, süzgeç seçenekleri, kartta gösterilip
 * gösterilmeyeceği. Bilinmeyen ASLA yeşil boyanmaz.
 */

/** Kötüden iyiye; Java `PqcReadiness.LEVELS` ile AYNI sıra (test Java kaynağını okur). */
export const PQC_LEVELS = ['CRITICAL', 'RISK', 'PARTIAL', 'READY', 'UNKNOWN', 'NOT_APPLICABLE']

/** Java `PqcReadiness.REASONS` ile AYNI sıra. */
export const PQC_REASONS = ['CHROME_P256_CA', 'NO_TLS13', 'NO_PQ_KEX', 'LEAF_P256', 'KEX_UNMEASURED', 'CHAIN_UNKNOWN', 'PRIVATE_PKI', 'LARGE_HELLO_DROPPED', 'PQ_DRAFT_GROUP', 'PQ_NODE_NOT_READY', 'PQ_NODE_UNMEASURED']

/**
 * Kart rozeti yalnız karar verilmiş seviyelerde (bilinmeyen / uygulanmaz her kartta gürültü olur; tabloda ve süzgeçte
 * görünürler).
 */
export const CARD_LEVELS = ['CRITICAL', 'RISK', 'PARTIAL', 'READY']

/** Seviye tonu → sınıf. Renk tek sinyal değil (rozette seviye adı yazılı). Yalnız READY yeşil. */
export const PQC_TONE = {
  CRITICAL: 'border-destructive/60 bg-destructive/15 text-destructive dark:bg-destructive/25',
  RISK: 'border-orange-500/40 bg-orange-500/15 text-orange-700 dark:bg-orange-500/20 dark:text-orange-300',
  PARTIAL: 'border-warning/40 bg-warning/10 text-warning dark:bg-warning/20',
  READY: 'border-success/40 bg-success/15 text-success dark:bg-success/20',
  UNKNOWN: 'border-border bg-muted text-muted-foreground',
  NOT_APPLICABLE: 'border-border bg-muted text-muted-foreground',
}

export function isPqcLevel(l) { return PQC_LEVELS.includes(l) }

/** Satırın kuantum özeti — seviye yoksa (eski sunucu) null: rozet çizilmez. */
export function pqcOfRow(cert) {
  const level = cert?.pqc_level
  if (!isPqcLevel(level)) return null
  const reasons = Array.isArray(cert?.pqc_reasons) ? cert.pqc_reasons.filter((r) => PQC_REASONS.includes(r)) : []
  return { level, reasons }
}

/**
 * Neden kodlarını metne çevirir (paket H, 2026-12-24). Tanınmayan kod (daha yeni bir sunucu) ham i18n anahtarı
 * basmaz: hepsi TEK genel "tanınmayan neden" metnine düşer; bilinenler sunucunun verdiği sırada kalır.
 */
export function reasonTexts(t, codes) {
  const out = []
  let unknown = 0
  for (const c of Array.isArray(codes) ? codes : []) {
    if (PQC_REASONS.includes(c)) out.push(t(`pqc.reason.${c}`))
    else unknown++
  }
  if (unknown > 0) out.push(t('pqc.reasonUnknown'))
  return out
}

/** Kartta gösterilir mi (karar verilmiş seviye). */
export function showOnCard(cert) {
  const p = pqcOfRow(cert)
  return !!p && CARD_LEVELS.includes(p.level)
}

/** Sıralama anahtarı: kötüden iyiye, seviyesiz en sonda (sunucu `pqcOrder` ile aynı). */
export function pqcRank(level) {
  const i = PQC_LEVELS.indexOf(level)
  return i < 0 ? 99 : i
}

/** Süzgeç seçenekleri (facet sayılı). Sunucu `filter_pqc` ile aynı değerler. */
export function pqcFilterOptions(t, facets) {
  const n = (k) => (facets?.pqc?.[k] != null ? ` (${facets.pqc[k]})` : '')
  return PQC_LEVELS.map((k) => ({ value: k, label: `${t(`pqc.short.${k}`)}${n(k)}` }))
}
