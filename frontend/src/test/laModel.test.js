import { describe, it, expect } from 'vitest'
import {
  FIELDS, NUM_KEYS, MAX_RECIPIENTS,
  toForm, toPayload, validateField, validateForm, fieldWarnings, changedKeys, retentionShrinks,
  effectiveRecipients, defaultTestRecipient, parseSignature, incidentStats, fmtMinutes, incidentMinutes, auditParams,
} from '../components/admin/loginanomaly/laModel.js'

/**
 * Başarısız Login Anomali ayar modeli (`laModel.js`) — 2026-12-25 test boşluğu incelemesine kadar birim testi yoktu
 * (yalnız sayfa testi dolaylı geçiyordu). Saat bağımlı her iddia SABİT bir "şimdi" ile çalışır (saat bombası yok).
 */
const NOW = Date.parse('2026-06-15T12:00:00Z')
const tKey = (k, ...a) => `${k.split('.').pop()}:${a.join(',')}`

const loadedData = {
  enabled: true, resolved_email_enabled: false, system_admin_email: ' admin@example.com ',
  threshold_per_account: 5, threshold_per_ip: 15, threshold_total: 20, threshold_distinct_users_per_ip: 5,
  threshold_distinct_ips_per_account: 5, relative_multiplier: 3, baseline_hours: 24, relative_floor: 8,
  window_minutes: 10, cooldown_minutes: 60, catchup_cap_minutes: 60, retention_days: 90,
  alert_recipients: 'ops@example.com,sec@example.com',
}

describe('laModel — sunucu sınırları', () => {
  it('her sayısal alanın sınırı LoginAnomalyController.req(...) ile aynı', () => {
    // sunucu: window 1–120, eşikler 1–100000, baseline 1–168, floor 0–100000, catch-up 1–1440, cooldown 1–10080, saklama 7–3650
    expect(FIELDS.window_minutes).toMatchObject({ min: 1, max: 120, int: true })
    expect(FIELDS.threshold_total).toMatchObject({ min: 1, max: 100000 })
    expect(FIELDS.baseline_hours).toMatchObject({ min: 1, max: 168 })
    expect(FIELDS.relative_floor).toMatchObject({ min: 0, max: 100000 })
    expect(FIELDS.catchup_cap_minutes).toMatchObject({ min: 1, max: 1440 })
    expect(FIELDS.cooldown_minutes).toMatchObject({ min: 1, max: 10080 })
    expect(FIELDS.retention_days).toMatchObject({ min: 7, max: 3650 })
    expect(FIELDS.relative_multiplier).toMatchObject({ min: 1, max: 100, int: false })
  })
})

describe('laModel — form ↔ tel biçimi', () => {
  it('toForm sayıları dize yapar, alıcı CSV\'sini çipe böler, eksik alan boş kalır', () => {
    const f = toForm({ ...loadedData, threshold_total: null, alert_recipients: 'ops@example.com, bozuk' })
    expect(f.enabled).toBe(true)
    expect(f.resolved_email_enabled).toBe(false)
    expect(f.system_admin_email).toBe('admin@example.com')
    expect(f.window_minutes).toBe('10')
    expect(f.threshold_total).toBe('')
    expect(f.recipients.emails).toEqual(['ops@example.com'])
    expect(f.recipients.invalid).toEqual(['bozuk'])
  })

  it('toForm boş yanıtta güvenli varsayılan (anahtarlar açık)', () => {
    const f = toForm(null)
    expect(f.enabled).toBe(true)
    expect(NUM_KEYS.every((k) => f[k] === '')).toBe(true)
    expect(f.recipients).toEqual({ emails: [], invalid: [] })
  })

  it('toPayload sayıya çevirir, alıcıları virgülle birleştirir; kapsamlı müdürde saklama yüklenen değerle gider', () => {
    const form = { ...toForm(loadedData), retention_days: '30', window_minutes: ' 12 ' }
    const out = toPayload(form, { retention_days: 90 }, { retentionReadOnly: true })
    expect(out.window_minutes).toBe(12)
    expect(out.retention_days).toBe(90)
    expect(out.alert_recipients).toBe('ops@example.com,sec@example.com')
    expect(toPayload(form, { retention_days: 90 }).retention_days).toBe(30)
  })
})

describe('laModel — doğrulama', () => {
  it('validateField: boş, sayı değil, tam sayı değil, alt / üst sınır', () => {
    expect(validateField('window_minutes', '')).toEqual({ code: 'required' })
    expect(validateField('window_minutes', 'abc')).toEqual({ code: 'number' })
    expect(validateField('window_minutes', '2.5')).toEqual({ code: 'integer' })
    expect(validateField('window_minutes', '0')).toEqual({ code: 'min', arg: 1 })
    expect(validateField('window_minutes', '121')).toEqual({ code: 'max', arg: 120 })
    expect(validateField('window_minutes', '120')).toBeNull()
    expect(validateField('relative_multiplier', '2.5')).toBeNull()
    expect(validateField('relative_multiplier', 'NaN')).toEqual({ code: 'number' })
    expect(validateField('relative_floor', '0')).toBeNull()
    expect(validateField('bilinmeyen', 'x')).toBeNull()
  })

  it('validateForm: geçersiz alıcı ve tavan; kapsamlı müdürde saklama denetlenmez', () => {
    const form = toForm(loadedData)
    expect(validateForm(form)).toEqual({})
    expect(validateForm({ ...form, recipients: { emails: [], invalid: ['x'] } }).recipients).toEqual({ code: 'recipientsInvalid' })
    const many = Array.from({ length: MAX_RECIPIENTS + 1 }, (_, i) => `u${i}@example.com`)
    expect(validateForm({ ...form, recipients: { emails: many, invalid: [] } }).recipients)
      .toEqual({ code: 'recipientsTooMany', arg: MAX_RECIPIENTS })
    expect(validateForm({ ...form, retention_days: '1' }).retention_days).toEqual({ code: 'min', arg: 7 })
    expect(validateForm({ ...form, retention_days: '1' }, { retentionReadOnly: true }).retention_days).toBeUndefined()
  })

  it('fieldWarnings: catch-up < pencere, taban < pencere, hesap eşiği > toplam, zemin 0; geçersiz değer uyarıya taşınmaz', () => {
    const base = toForm(loadedData)
    const w = fieldWarnings({ ...base, window_minutes: '90', catchup_cap_minutes: '30', baseline_hours: '1', threshold_per_account: '50', relative_floor: '0' })
    expect(w.catchup_cap_minutes).toEqual({ code: 'catchupBelowWindow', args: [90, 30] })
    expect(w.baseline_hours).toEqual({ code: 'baselineBelowWindow', args: [] })
    expect(w.threshold_per_account).toEqual({ code: 'aboveTotal', args: [20] })
    expect(w.relative_floor).toEqual({ code: 'floorZero', args: [] })
    // pencere 500 geçersiz (üst sınır 120) → hiçbir uyarı ona dayanmaz
    expect(fieldWarnings({ ...base, window_minutes: '500', catchup_cap_minutes: '30' }).catchup_cap_minutes).toBeUndefined()
    expect(fieldWarnings(base)).toEqual({})
  })
})

describe('laModel — kirli alanlar ve saklama', () => {
  it('changedKeys: "10" ile "10.0" aynı; boş ↔ 0 farklı; alıcı değişikliği', () => {
    const loaded = toForm(loadedData)
    expect(changedKeys({ ...loaded, window_minutes: '10.0' }, loaded)).toEqual([])
    expect(changedKeys({ ...loaded, relative_floor: '' }, loaded)).toEqual(['relative_floor'])
    expect(changedKeys({ ...loaded, enabled: false }, loaded)).toEqual(['enabled'])
    expect(changedKeys({ ...loaded, recipients: { emails: ['ops@example.com'], invalid: [] } }, loaded)).toEqual(['recipients'])
    expect(changedKeys(null, loaded)).toEqual([])
  })

  it('retentionShrinks yalnız GEÇERLİ ve daha kısa değerde true', () => {
    expect(retentionShrinks({ retention_days: '30' }, { retention_days: '90' })).toBe(true)
    expect(retentionShrinks({ retention_days: '120' }, { retention_days: '90' })).toBe(false)
    expect(retentionShrinks({ retention_days: '3' }, { retention_days: '90' })).toBe(false)
    expect(retentionShrinks({ retention_days: '' }, { retention_days: '90' })).toBe(false)
  })
})

describe('laModel — alıcılar ve imza', () => {
  it('liste boşsa sistem yöneticisi adresine düşer; hiçbiri yoksa boş', () => {
    expect(effectiveRecipients({ recipients: { emails: ['a@example.com'] } })).toEqual({ list: ['a@example.com'], fallback: false })
    expect(effectiveRecipients({ recipients: { emails: [] }, system_admin_email: 'root@example.com' }))
      .toEqual({ list: ['root@example.com'], fallback: true })
    expect(effectiveRecipients({ recipients: { emails: [] }, system_admin_email: ' ' })).toEqual({ list: [], fallback: false })
    expect(defaultTestRecipient({ recipients: { emails: [] }, system_admin_email: 'bozuk' })).toBe('')
    expect(defaultTestRecipient({ recipients: { emails: ['a@example.com'] } })).toBe('a@example.com')
  })

  it('parseSignature bilinen sırayla, tekrarsız; bilinmeyenler sonda', () => {
    expect(parseSignature('IP_BRUTE_FORCE, GLOBAL_VOLUME,YENI_KURAL,GLOBAL_VOLUME'))
      .toEqual(['GLOBAL_VOLUME', 'IP_BRUTE_FORCE', 'YENI_KURAL'])
    expect(parseSignature(null)).toEqual([])
  })
})

describe('laModel — olay istatistikleri (sabit saat)', () => {
  const at = (daysAgo) => new Date(NOW - daysAgo * 86_400_000).toISOString().slice(0, 19)

  it('son 30 gün sayımı; sayfa doluysa ve sunucuda fazlası varsa doymuş', () => {
    const items = [{ opened_at: at(1), resolved: false }, { opened_at: at(10), resolved: true }]
    expect(incidentStats(items, 2, NOW)).toMatchObject({ last30: 2, saturated: false, open: true })
    expect(incidentStats(items, 50, NOW).saturated).toBe(true)
    const old = [{ opened_at: at(1), resolved: true }, { opened_at: at(40), resolved: true }]
    expect(incidentStats(old, 50, NOW)).toMatchObject({ last30: 1, saturated: false, open: false })
    expect(incidentStats(null, 0, NOW)).toEqual({ last30: 0, saturated: false, last: null, open: false })
  })

  it('incidentMinutes: açık olay şimdiye kadar, çözülen çözülme anına kadar, bozuk damga null', () => {
    expect(incidentMinutes({ opened_at: at(1), resolved: false }, NOW)).toBe(1440)
    expect(incidentMinutes({ opened_at: '2026-06-15T10:00:00', resolved: true, resolved_at: '2026-06-15T11:30:00' }, NOW)).toBe(90)
    expect(incidentMinutes({ opened_at: 'bozuk' }, NOW)).toBeNull()
  })
})

describe('laModel — süre biçimi', () => {
  it('dakika / saat / gün ve kalanları', () => {
    expect(fmtMinutes(45, tKey)).toBe('min:45')
    expect(fmtMinutes(120, tKey)).toBe('hour:2')
    expect(fmtMinutes(90, tKey)).toBe('hour:1 min:30')
    expect(fmtMinutes(10080, tKey)).toBe('day:7')
    expect(fmtMinutes(1500, tKey)).toBe('day:1 hour:1')
    expect(fmtMinutes(-5, tKey)).toBe('min:0')
  })

  it('bir günü aşan sürede dakika artığı DÜŞMEZ (süre eksik söylenmez)', () => {
    // 1 gün 2 sa 45 dk — düzeltmeden önce "day:1 hour:2" dönüyordu
    expect(fmtMinutes(1440 + 120 + 45, tKey)).toBe('day:1 hour:2 min:45')
    expect(fmtMinutes(1440 + 30, tKey)).toBe('day:1 min:30')
    expect(fmtMinutes(2 * 1440 + 1, tKey)).toBe('day:2 min:1')
  })
})

describe('laModel — Denetim Logu bağlantısı', () => {
  it('pencere kadar öncesinden başlar; çözülmüşse çözülme anında biter (UTC ISO)', () => {
    const p = auditParams({ opened_at: '2026-06-15T10:00:00', resolved: true, resolved_at: '2026-06-15T11:00:00' }, 15)
    expect(p).toEqual({ a_eventType: 'LOGIN_FAILED', a_since: '2026-06-15T09:45:00', a_until: '2026-06-15T11:00:00' })
    expect(auditParams({ opened_at: '2026-06-15T10:00:00', resolved: false }, 0))
      .toEqual({ a_eventType: 'LOGIN_FAILED', a_since: '2026-06-15T09:50:00' })
    expect(auditParams({ opened_at: null }, 10)).toEqual({ a_eventType: 'LOGIN_FAILED' })
  })
})
