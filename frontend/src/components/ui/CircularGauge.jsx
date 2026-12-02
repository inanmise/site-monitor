/**
 * Skoru dolduran ince dairesel gösterge (0-100) — inline SVG, kütüphane yok. Sadece halka çizer;
 * merkezdeki büyük rakamı ebeveyn HTML olarak üstüne bindirir (tema/font kontrolü kolay olsun diye).
 * Renk band'a göre CSS token'ından gelir (yeşil/amber/kırmızı).
 *
 * DİKKAT: SVG App.css `.wr-gauge` ile `position: absolute; inset: 0` — akışta yer KAPLAMAZ. Ebeveyn `position: relative`
 * ve tam `size × size` boyutlu olmalı (WeeklySummaryBrief `.wr-sum-gauge` 96 px, DayProgress `or-progress-gauge` 76 px);
 * boyutsuz ebeveyn 0 × 0 kalır ve üstüne bindirilen etiket / komşu metin halkanın üstüne kayar.
 */
export default function CircularGauge({ value = 0, size = 96, stroke = 8, color = 'var(--ok, #16a34a)', label }) {
  const v = Math.max(0, Math.min(100, Number(value) || 0))
  const r = (size - stroke) / 2
  const circ = 2 * Math.PI * r
  const dash = (v / 100) * circ
  const c = size / 2
  return (
    <svg width={size} height={size} viewBox={`0 0 ${size} ${size}`} className="wr-gauge"
      role="img" aria-label={label || `${v}/100`}>
      <circle cx={c} cy={c} r={r} fill="none" stroke="var(--border, #e4e4e7)" strokeWidth={stroke} />
      <circle cx={c} cy={c} r={r} fill="none" stroke={color} strokeWidth={stroke} strokeLinecap="round"
        strokeDasharray={`${dash} ${circ - dash}`} transform={`rotate(-90 ${c} ${c})`} />
    </svg>
  )
}
