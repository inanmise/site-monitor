import { describe, it, expect } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import {
  QUICK_PRESETS, QUICK_DESCRIPTION_MAX, DEFAULT_MAX_MINUTES, canOfferQuickMaintenance, durationLabelParts, parseCustomMinutes,
  noteError, quickWindowName, quickBody, previewState, endNowPlan,
} from '../components/maintenance/quickMaintenanceModel.js'

// Tek tıkla bakım kuralları (İ1 madde 1, 2026-12-03). Sunucu sabitleri kaynak koddan okunur — biri değişirse ikisi birlikte.

const javaSrc = readFileSync(resolve(__dirname, '../../../backend/src/main/java/com/sitemonitor/controller/MaintenanceController.java'), 'utf8')
const javaInt = (name) => {
  const m = javaSrc.match(new RegExp(`${name}\\s*=\\s*([0-9 *]+);`))
  if (!m) throw new Error(name + ' bulunamadı')
  return m[1].split('*').map((x) => Number(x.trim())).reduce((a, b) => a * b, 1)
}

describe('quickMaintenanceModel — sunucu sabitleri', () => {
  it('not tavanı ve kapsamlı süre tavanı MaintenanceController ile aynı', () => {
    expect(QUICK_DESCRIPTION_MAX).toBe(javaInt('QUICK_DESCRIPTION_MAX'))
    expect(DEFAULT_MAX_MINUTES).toBe(javaInt('MAX_MINUTES_SCOPED'))
    expect(QUICK_PRESETS).toEqual([30, 60, 120, 240])
  })
})

describe('canOfferQuickMaintenance — düğme yalnız sunucu kabul edecekse', () => {
  const g = { global_admin: true }
  it('izin yoksa hiç; kapsam okunamadıysa hiç', () => {
    expect(canOfferQuickMaintenance({ canManage: false, scope: g, teamId: 1 })).toBe(false)
    expect(canOfferQuickMaintenance({ canManage: true, scope: null, teamId: 1 })).toBe(false)
    expect(canOfferQuickMaintenance({ canManage: true, scope: 'x', teamId: 1 })).toBe(false)
  })
  it('global yönetici her takımda (takımsız da)', () => {
    expect(canOfferQuickMaintenance({ canManage: true, scope: g, teamId: null })).toBe(true)
    expect(canOfferQuickMaintenance({ canManage: true, scope: g, teamId: 99 })).toBe(true)
  })
  it('kapsamlı: yalnız yönettiği takım; takım bilinmiyorsa / liste yoksa hayır; sayı-metin eşlemesi', () => {
    const s = { global_admin: false, manage_team_ids: [3, '5'] }
    expect(canOfferQuickMaintenance({ canManage: true, scope: s, teamId: 3 })).toBe(true)
    expect(canOfferQuickMaintenance({ canManage: true, scope: s, teamId: '5' })).toBe(true)
    expect(canOfferQuickMaintenance({ canManage: true, scope: s, teamId: 4 })).toBe(false)
    expect(canOfferQuickMaintenance({ canManage: true, scope: s, teamId: null })).toBe(false)
    expect(canOfferQuickMaintenance({ canManage: true, scope: s, teamId: '' })).toBe(false)
    expect(canOfferQuickMaintenance({ canManage: true, scope: { global_admin: false }, teamId: 3 })).toBe(false)
  })
})

describe('süre ve not', () => {
  it('etiket parçaları', () => {
    expect(durationLabelParts(30)).toEqual({ unit: 'minutes', value: 30 })
    expect(durationLabelParts(120)).toEqual({ unit: 'hours', value: 2 })
    expect(durationLabelParts(2880)).toEqual({ unit: 'days', value: 2 })
    expect(durationLabelParts(0)).toBeNull()
    expect(durationLabelParts('x')).toBeNull()
  })
  it('özel süre: tam sayı, ≥ 1 dk, ≤ tavan', () => {
    expect(parseCustomMinutes('', 'minutes')).toEqual({ error: 'empty' })
    expect(parseCustomMinutes('1.5', 'hours')).toEqual({ error: 'notWhole' })
    expect(parseCustomMinutes('-3', 'minutes')).toEqual({ error: 'notWhole' })
    expect(parseCustomMinutes('0', 'minutes')).toEqual({ error: 'tooSmall' })
    expect(parseCustomMinutes('3', 'hours')).toEqual({ minutes: 180 })
    expect(parseCustomMinutes('8', 'days')).toEqual({ error: 'tooLarge', max: DEFAULT_MAX_MINUTES })
    expect(parseCustomMinutes('8', 'days', 30 * 1440)).toEqual({ minutes: 8 * 1440 })
    expect(parseCustomMinutes('9999999', 'minutes')).toEqual({ error: 'notWhole' })   // ≤ 6 hane: sınırsız sayı yok
  })
  it('not: boş serbest, tavanı aşan tooLong (kırpılmış uzunluk)', () => {
    expect(noteError('')).toBeNull()
    expect(noteError('  ' + 'x'.repeat(QUICK_DESCRIPTION_MAX) + '  ')).toBeNull()
    expect(noteError('x'.repeat(QUICK_DESCRIPTION_MAX + 1))).toBe('tooLong')
  })
})

describe('istek gövdesi', () => {
  const target = { type: 'http', target: 'https://a.example.com', name: 'Ana site' }
  it('not boşsa description anahtarı HİÇ gönderilmez (eski sunucu aynı gövdeyi görür)', () => {
    expect(quickBody({ target, minutes: 30, note: '   ', name: 'Hızlı bakım: Ana site' })).toEqual({
      name: 'Hızlı bakım: Ana site', targets: [{ type: 'http', target: 'https://a.example.com', name: 'Ana site' }], minutes: 30,
    })
    expect(quickBody({ target, minutes: 30, note: ' sürüm ', name: 'n' }).description).toBe('sürüm')
  })
  it('pencere adı 120 karakteri aşmaz ve harf (vekil çift) bölünmez', () => {
    expect(quickWindowName('Hızlı bakım', 'Ana site')).toBe('Hızlı bakım: Ana site')
    expect(quickWindowName('Hızlı bakım', '')).toBe('Hızlı bakım')
    const long = quickWindowName('Hızlı bakım', 'a'.repeat(300))
    expect(Array.from(long).length).toBeLessThanOrEqual(120)
    expect(long.endsWith('…')).toBe(true)
    const emoji = quickWindowName('P', '😀'.repeat(200))
    expect(Array.from(emoji).length).toBeLessThanOrEqual(120)
    expect(/[\uD800-\uDBFF](?![\uDC00-\uDFFF])/.test(emoji)).toBe(false)   // yarım vekil yok
  })
})

describe('previewState — bilinmeyen asla "başlatabilirsin" değil', () => {
  it('yanıt yok / başarısız → failed; 404 / 405 → unsupported', () => {
    expect(previewState(null)).toEqual({ kind: 'failed' })
    expect(previewState({ success: false, status: 500 })).toEqual({ kind: 'failed' })
    expect(previewState({ success: false, status: 404 })).toEqual({ kind: 'unsupported' })
    expect(previewState({ success: false, status: 405 })).toEqual({ kind: 'unsupported' })
    expect(previewState({ success: true })).toEqual({ kind: 'failed' })
  })
  it('başlatılabilir; tavan ve listeler', () => {
    const s = previewState({ success: true, data: {
      can_start: true, max_minutes: 43200, affected: [{ type: 'http', id: 1, name: 'A' }], affected_total: 3, hidden_count: 2,
      affected_capped: false, active: [{ id: 4 }],
    } })
    expect(s).toMatchObject({ kind: 'ok', canStart: true, reason: null, maxMinutes: 43200, affectedTotal: 3, hiddenCount: 2,
      affectedCapped: false, affectedError: false })
    expect(s.active).toHaveLength(1)
  })
  it('engelli: neden (varsayılan scope) + sunucu metni; etkilenenler okunamadı → affectedError', () => {
    const s = previewState({ success: true, data: { can_start: false, reason: 'permission', message: 'yok', affected: null, affected_error: true } })
    expect(s).toMatchObject({ canStart: false, reason: 'permission', message: 'yok', affectedError: true, maxMinutes: DEFAULT_MAX_MINUTES })
    expect(previewState({ success: true, data: { affected: [] } }).reason).toBe('scope')
    // affected alanı hiç yok → "yok" denmez, okunamadı sayılır
    expect(previewState({ success: true, data: { can_start: true } }).affectedError).toBe(true)
  })
})

describe('endNowPlan — Bakım Pencereleri sayfasıyla aynı kural', () => {
  it('tekrarlayan → duraklat; tek seferlik → geçen dakika (en az 1)', () => {
    expect(endNowPlan({ recurrence: 'DAILY' })).toEqual({ kind: 'pause' })
    const now = Date.parse('2026-12-03T10:00:00Z')
    expect(endNowPlan({ recurrence: 'NONE', start_at: '2026-12-03T09:15:30' }, now)).toEqual({ kind: 'shorten', durationMinutes: 44 })
    expect(endNowPlan({ recurrence: 'NONE', start_at: '2026-12-03T10:00:00' }, now)).toEqual({ kind: 'shorten', durationMinutes: 1 })
    expect(endNowPlan({}, now)).toEqual({ kind: 'shorten', durationMinutes: 1 })
  })
})
