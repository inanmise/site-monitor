/**
 * Nöbet rutini rehberinin bölümleri ve her bölümün madde sayısı (anahtar `or.guide.s.<id>.<n>`, başlık
 * `or.guide.s.<id>.title`). Tek kaynak: `RoutineGuide.jsx` çizer, `RoutineGuide.test.jsx` ve e2e
 * `oncall-routines-delete.spec.js` bölüm sayısını buradan alır (yeni bölüm eklenince sayı elle güncellenmez).
 */
export const GUIDE_SECTIONS = Object.freeze([
  { id: 'who', items: 4 },
  { id: 'template', items: 6 },
  { id: 'weekly', items: 5, example: true },
  { id: 'monthly', items: 4 },
  { id: 'flexible', items: 6 },
  { id: 'shifts', items: 6 },
  { id: 'daily', items: 7 },
  { id: 'quality', items: 6 },
  { id: 'monitor', items: 6 },
  { id: 'handover', items: 4 },
  { id: 'notify', items: 5 },
  { id: 'share', items: 6 },
  { id: 'problems', items: 5 },
  { id: 'delete', items: 6 },
])
