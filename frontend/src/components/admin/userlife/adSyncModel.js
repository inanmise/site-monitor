/**
 * AD hesap eşitlemesi (Y2 §7, 2026-12-03) — saf kurallar. Sunucu: `GET /api/admin/ad-sync`, `/ad-sync/drift`
 * (`UserLifecycleController`). Durum / sonuç / neden / alan kodları kalıcı ve sunucuyla aynı (`userLifecycleModel.test.js`
 * Java listelerini okur).
 */

export const AD_SYNC_STATUSES = Object.freeze(['RUNNING', 'DONE', 'DRY_RUN', 'ABORTED', 'SKIPPED', 'FAILED', 'INTERRUPTED'])
export const AD_SYNC_REASONS = Object.freeze(['DISABLED', 'NOT_FOUND', 'EXPIRED'])
export const AD_DRIFT_FIELDS = Object.freeze(['display_name', 'email', 'phone', 'title', 'department'])

/** Tur tonu: eşikte duran / hatalı / yarıda kalan tur uyarı; pasife alma yapan tur bilgi; deneme turu nötr. Asla "yeşil". */
export function adSyncRunTone(run) {
  if (!run) return 'neutral'
  if (run.status === 'FAILED' || run.status === 'INTERRUPTED') return 'danger'
  if (run.status === 'ABORTED') return 'warning'
  if (run.status === 'DONE' && (run.deactivated ?? 0) > 0) return 'info'
  return 'neutral'
}

/** Özet cümlesinin sayısı ({0}): deneme turu / eşik → aday sayısı, gerçek tur → pasife alınan. */
export function runSummaryCount(run) {
  if (!run) return 0
  if (run.status === 'DRY_RUN' || (run.status === 'ABORTED' && run.outcome === 'THRESHOLD')) return run.people_total ?? 0
  return run.deactivated ?? 0
}

/** Özet cümlesinin anahtarı (tek argüman: {@link runSummaryCount}). */
export function runSummaryKey(run) {
  if (!run) return 'adsync.sum.none'
  if (run.status === 'DRY_RUN') return 'adsync.sum.dry'
  if (run.status === 'ABORTED' && run.outcome === 'THRESHOLD') return 'adsync.sum.threshold'
  if (run.status === 'DONE') return (run.deactivated ?? 0) > 0 ? 'adsync.sum.done' : 'adsync.sum.clean'
  return 'adsync.sum.other'
}

/** Alan farkı kodu → etiket (bilinmeyen kod ham gösterilmez). */
export function driftFieldLabel(code, t) {
  return AD_DRIFT_FIELDS.includes(code) ? t(`adsync.field.${code}`) : t('adsync.field.other')
}

/** Sunucunun bölgesiz UTC anı → yerel "gg.aa.yyyy ss:dd"; okunamazsa '—'. */
export function formatRunTime(iso) {
  if (!iso || typeof iso !== 'string') return '—'
  const ms = Date.parse(/[zZ]|[+-]\d\d:?\d\d$/.test(iso) ? iso : `${iso}Z`)
  if (!Number.isFinite(ms)) return '—'
  const d = new Date(ms)
  const p = (n) => String(n).padStart(2, '0')
  return `${p(d.getDate())}.${p(d.getMonth() + 1)}.${d.getFullYear()} ${p(d.getHours())}:${p(d.getMinutes())}`
}
