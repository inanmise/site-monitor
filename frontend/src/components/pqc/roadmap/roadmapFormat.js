// Yol haritası bileşenleri için küçük biçimleyiciler (PqcPage'dekilerle aynı kural; React yok).

export function fmtNum(v, lang) {
  if (typeof v !== 'number' || !Number.isFinite(v)) return '—'
  return v.toLocaleString(lang === 'en' ? 'en-GB' : 'tr-TR')
}

/** `yyyy-MM-dd` → uzun tarih (UTC; saat dilimi kaymaz). Okunamazsa "—". */
export function fmtDay(iso, lang) {
  if (typeof iso !== 'string' || !iso) return '—'
  const [y, m, d] = iso.slice(0, 10).split('-').map(Number)
  if (!y || !m || !d) return '—'
  return new Date(Date.UTC(y, m - 1, d)).toLocaleDateString(lang === 'en' ? 'en-GB' : 'tr-TR',
    { day: 'numeric', month: 'long', year: 'numeric', timeZone: 'UTC' })
}

/** Yalnız yıl (yıl sonu kesinliğindeki taşlar). */
export function fmtYear(iso) {
  return typeof iso === 'string' && /^\d{4}/.test(iso) ? iso.slice(0, 4) : '—'
}

export const TONE_CLASS = {
  success: 'border-success/40 bg-success/10 text-success',
  warning: 'border-warning/40 bg-warning/10 text-warning',
  danger: 'border-destructive/40 bg-destructive/10 text-destructive',
  info: 'border-primary/30 bg-primary/5 text-foreground',
  neutral: 'border-border text-muted-foreground',
}
