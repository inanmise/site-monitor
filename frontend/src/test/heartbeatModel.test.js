import { describe, it, expect } from 'vitest'
import {
  statusKey, normalizeRow, normalizeRows, hasOpenAlarm, alarmLevelOf, isOldServer, isGone, graceProblem, runtimeProblem,
  parseSources, sourcesToCsv, sourcesProblem, extractKeyResponse, absolutePingUrl, buildExamples, overlapActive, isPast,
  signalStrip, formFieldOf, outcomeTone, isGracePreset, hasDuration, KEY_ENV, MAX_SOURCES, GRACE_MIN, GRACE_MAX,
  RUNTIME_MIN, RUNTIME_MAX,
} from '../components/heartbeat/heartbeatModel.js'

/**
 * Nabız izleme (12. tür, 2026-11-26) — saf model kuralları. Önemli olanlar:
 *  - bilinmeyen / eksik durum ASLA yeşil değil (statusKey);
 *  - işin anahtarı satıra / listeye ASLA girmez (normalizeRow, extractKeyResponse);
 *  - örnekler anahtar verilmedikçe yalnız ortam değişkeni yer tutucusu taşır (buildExamples);
 *  - eski pod (405 / 404 + NOT_FOUND) ile silinmiş izleme (kodsuz 404) ayrı tutulur.
 */
const ON_TIME = { active: true, state: 'UP', has_key: true, last_success_at: '2026-11-26T08:00:00', last_success_late: false }

describe('statusKey — kart / detay durum sözlüğü', () => {
  it('yeşil YALNIZ anahtar var + son başarı zamanında + UP / RUNNING', () => {
    expect(statusKey(ON_TIME)).toBe('up')
    expect(statusKey({ ...ON_TIME, state: 'RUNNING' })).toBe('up')
    expect(statusKey({ ...ON_TIME, last_success_late: true })).toBe('unknown')
    expect(statusKey({ ...ON_TIME, has_key: false })).toBe('unknown')
    expect(statusKey({ ...ON_TIME, last_success_at: null })).toBe('unknown')
    expect(statusKey({ ...ON_TIME, state: 'WAITING' })).toBe('unknown')
  })
  it('bilinmeyen / eksik durum nötr (asla yeşil); duraklatılmış nötr', () => {
    expect(statusKey({ ...ON_TIME, state: 'BOGUS' })).toBe('unknown')
    expect(statusKey({ ...ON_TIME, state: null })).toBe('unknown')
    expect(statusKey({ ...ON_TIME, state: undefined })).toBe('unknown')
    expect(statusKey({ ...ON_TIME, active: false })).toBe('unknown')
    expect(statusKey(null)).toBe('unknown')
  })
  it('kritik açık alarm kırmızı; sorun durumları ve kritik olmayan alarm sarı', () => {
    expect(statusKey({ ...ON_TIME, state: 'LATE', open_alerts: 1, open_alert_level: 'CRITICAL' })).toBe('down')
    expect(statusKey({ ...ON_TIME, active_alarm: true, alarm_level: 'CRITICAL' })).toBe('down')
    for (const s of ['FAILED', 'OVERRUN', 'LATE', 'NO_KEY']) expect(statusKey({ ...ON_TIME, state: s }), s).toBe('warn')
    expect(statusKey({ ...ON_TIME, open_alerts: 2, open_alert_level: 'HIGH' })).toBe('warn')
    // duraklatılmış izlemede açık alarm da nötr (kart soluk; sorun katmanına girmez)
    expect(statusKey({ ...ON_TIME, active: false, open_alerts: 1, open_alert_level: 'CRITICAL' })).toBe('unknown')
  })
})

describe('normalizeRow — ortak kart alanları + anahtar satıra girmez', () => {
  it('open_alerts / open_alert_level → active_alarm / alarm_level', () => {
    const row = normalizeRow({ id: 1, open_alerts: 1, open_alert_level: 'CRITICAL' })
    expect(row.active_alarm).toBe(true)
    expect(row.alarm_level).toBe('CRITICAL')
    expect(hasOpenAlarm({ open_alerts: 0 })).toBe(false)
    expect(alarmLevelOf({ alarm_level: 'WARNING' })).toBe('WARNING')
    expect(alarmLevelOf({})).toBeNull()
  })
  it('alanlar zaten doğruysa AYNI nesne döner (kart belleği bozulmaz)', () => {
    const row = { id: 1, active_alarm: false, alarm_level: null }
    expect(normalizeRow(row)).toBe(row)
    const list = [row]
    expect(normalizeRows(list)[0]).toBe(row)
    expect(normalizeRows(null)).toEqual([])
  })
  it('yanlışlıkla gelen `key` alanı DÜŞER (kopya), kaynak satır değişmez', () => {
    const src = { id: 1, active_alarm: false, alarm_level: null, key: 'hbk_SECRET' }
    const out = normalizeRow(src)
    expect(out).not.toBe(src)
    expect(out).not.toHaveProperty('key')
    expect(src.key).toBe('hbk_SECRET')
  })
})

describe('eski sunucu / silinmiş izleme ayrımı', () => {
  it('405 ya da 404 + NOT_FOUND = bu sürümde yok; kodsuz 404 = silinmiş', () => {
    expect(isOldServer({ success: false, status: 405 })).toBe(true)
    expect(isOldServer({ success: false, status: 404, code: 'NOT_FOUND' })).toBe(true)
    expect(isOldServer({ success: false, errorInfo: { status: 404, code: 'NOT_FOUND' } })).toBe(true)
    expect(isOldServer({ success: false, status: 404 })).toBe(false)
    expect(isOldServer({ success: true, status: 405 })).toBe(false)
    expect(isGone({ success: false, status: 404 })).toBe(true)
    expect(isGone({ success: false, status: 404, code: 'NOT_FOUND' })).toBe(false)
    expect(isGone({ success: false, status: 500 })).toBe(false)
    expect(isGone(null)).toBe(false)
  })
})

describe('tolerans / çalışma süresi / izinli kaynaklar', () => {
  it('tolerans: zorunlu, tam sayı, sunucu aralığında', () => {
    expect(graceProblem('')).toBe('required')
    expect(graceProblem(null)).toBe('required')
    expect(graceProblem(GRACE_MIN - 1)).toBe('range')
    expect(graceProblem(GRACE_MAX + 1)).toBe('range')
    expect(graceProblem(90.5)).toBe('range')
    expect(graceProblem(GRACE_MIN)).toBeNull()
    expect(graceProblem(String(GRACE_MAX))).toBeNull()
    expect(isGracePreset(300)).toBe(true)
    expect(isGracePreset(301)).toBe(false)
  })
  it('çalışma süresi yalnız açıkken denetlenir', () => {
    expect(runtimeProblem(false, '')).toBeNull()
    expect(runtimeProblem(true, '')).toBe('required')
    expect(runtimeProblem(true, RUNTIME_MIN - 1)).toBe('range')
    expect(runtimeProblem(true, RUNTIME_MAX + 1)).toBe('range')
    expect(runtimeProblem(true, RUNTIME_MIN)).toBeNull()
    expect(hasDuration(0)).toBe(true)
    expect(hasDuration(-1)).toBe(false)
    expect(hasDuration(null)).toBe(false)
  })
  it('kaynaklar: kırpılır, tekrar düşer, sıra korunur; CSV gidiş-dönüş', () => {
    const list = parseSources(' 10.0.0.0/24 , 192.0.2.15,10.0.0.0/24,, ')
    expect(list).toEqual(['10.0.0.0/24', '192.0.2.15'])
    expect(sourcesToCsv(list)).toBe('10.0.0.0/24, 192.0.2.15')
    expect(parseSources(sourcesToCsv(list))).toEqual(list)
    expect(sourcesToCsv(null)).toBe('')
  })
  it('kaynak sorunu: en çok 20; geçersiz giriş sırasıyla söylenir', () => {
    expect(sourcesProblem([])).toBeNull()
    expect(sourcesProblem(['10.0.0.1', '2001:db8::/32', '192.168.1.0/24'])).toBeNull()
    expect(sourcesProblem(Array.from({ length: MAX_SOURCES + 1 }, (_, i) => `10.0.0.${i + 1}`))).toEqual({ code: 'too_many' })
    expect(sourcesProblem(['10.0.0.1', 'host.example.com'])).toEqual({ code: 'invalid', entry: 'host.example.com', index: 1 })
    // baştaki sıfırlı IPv4 sunucuda reddedilir (sekizlik okunabilir)
    expect(sourcesProblem(['010.0.0.1'])?.code).toBe('invalid')
  })
})

describe('extractKeyResponse — anahtar yanıttan çıkar, satır anahtarsız', () => {
  it('anahtar zarfın kökünde (`{ success, key, data: row }`)', () => {
    const out = extractKeyResponse({ success: true, key: 'hbk_ROOT', key_hint: 'ROOT', data: { id: 7, name: 'İş', key: 'hbk_ROOT' } })
    expect(out.key).toBe('hbk_ROOT')
    expect(out.keyHint).toBe('ROOT')
    expect(out.row).toEqual({ id: 7, name: 'İş' })
    expect(out.row).not.toHaveProperty('key')
  })
  it('anahtar data içinde (`{ data: { key, key_hint, prev_key_expires_at, data: row } }`)', () => {
    const out = extractKeyResponse({ success: true, data: { key: 'hbk_N', key_hint: 'xN', prev_key_expires_at: '2026-11-26T10:00:00', key_created_at: '2026-11-26T09:00:00', data: { id: 3 } } })
    expect(out).toEqual({ key: 'hbk_N', row: { id: 3 }, keyHint: 'xN', prevExpiresAt: '2026-11-26T10:00:00', keyCreatedAt: '2026-11-26T09:00:00' })
  })
  it('sunucunun OLUŞTURMA yanıtı (faz 2, MonitoringController.createHeartbeat): anahtar satırla aynı düzeyde `data` içinde', () => {
    // createHeartbeat → hbNoStore({...satır, warnings, key}) = `{ success, data: { id, key_hint, …, warnings, key } }`
    const out = extractKeyResponse({ success: true, timestamp: '2026-12-02T10:00:00',
      data: { id: 42, name: 'Gece yedeği', has_key: true, key_hint: 'Q9vT', warnings: [], key: 'hbk_CREATE' } })
    expect(out.key).toBe('hbk_CREATE')
    expect(out.keyHint).toBe('Q9vT')
    expect(out.row).toMatchObject({ id: 42, name: 'Gece yedeği', has_key: true })
    expect(out.row).not.toHaveProperty('key')
  })
  it('anahtarsız yanıt (CSV / anahtarsız oluşturma) ve hata: anahtar null', () => {
    expect(extractKeyResponse({ success: true, data: { id: 9, has_key: false } })).toMatchObject({ key: null, row: { id: 9, has_key: false } })
    expect(extractKeyResponse({ success: false, key: 'hbk_X' }).key).toBeNull()
    expect(extractKeyResponse(null).key).toBeNull()
  })
})

describe('sinyal adresi ve örnekler', () => {
  it('göreli adres tarayıcının köküyle tamamlanır (not düşülür); tam adres olduğu gibi', () => {
    expect(absolutePingUrl('/api/public/heartbeat/abc', 'https://sm.example.com/')).toEqual({ url: 'https://sm.example.com/api/public/heartbeat/abc', relative: true })
    expect(absolutePingUrl('https://sm.example.com/api/public/heartbeat/abc', 'https://x')).toEqual({ url: 'https://sm.example.com/api/public/heartbeat/abc', relative: false })
    expect(absolutePingUrl('', 'https://x')).toEqual({ url: '', relative: false })
  })
  it('anahtar verilmedikçe örnekler yalnız ortam değişkeni yer tutucusu taşır', () => {
    const ex = buildExamples('https://sm.example.com/api/public/heartbeat/abc')
    for (const [name, text] of Object.entries(ex)) {
      expect(text, name).not.toMatch(/hbk_/)
      expect(text, name).toContain(KEY_ENV)
    }
    expect(ex.bash).toContain('X-Heartbeat-Key: ${SM_HEARTBEAT_KEY}')
    expect(ex.powershell).toContain('$env:SM_HEARTBEAT_KEY')
    expect(ex.wrapper).toContain('"$URL/start"')
    expect(ex.wrapper).toContain('"$URL/fail"')
    expect(ex.powershellFail).toContain("/fail'")
    expect(ex.cron).toMatch(/chmod 600/)
  })
  it('açılış penceresi için anahtar gömülür (yalnız o an); adres yoksa yer tutucu', () => {
    const ex = buildExamples(null, 'hbk_ONCE')
    expect(ex.bash).toContain('X-Heartbeat-Key: hbk_ONCE')
    expect(ex.powershell).toContain("'hbk_ONCE'")
    expect(ex.bash).toContain('<ping_url>')
  })
})

describe('zaman, şerit, sonuç tonu, alan eşlemesi', () => {
  const NOW = Date.parse('2026-11-26T09:00:00Z')
  it('örtüşme yalnız gelecekteki bitişte sürer; geçmiş anı', () => {
    expect(overlapActive({ prev_key_expires_at: '2026-11-26T10:00:00Z' }, NOW)).toBe(true)
    expect(overlapActive({ prev_key_expires_at: '2026-11-26T08:00:00Z' }, NOW)).toBe(false)
    expect(overlapActive({}, NOW)).toBe(false)
    expect(isPast('2026-11-26T08:59:00Z', NOW)).toBe(true)
    expect(isPast('2026-11-26T09:01:00Z', NOW)).toBe(false)
    expect(isPast('bozuk', NOW)).toBeNull()
  })
  it('sinyal şeridi: sinyalsiz saat gri, sorunlu kırmızı, hepsi zamanında yeşil; en çok 24 kova', () => {
    const buckets = Array.from({ length: 30 }, (_, h) => ({ t: `2026-11-25T${String(h % 24).padStart(2, '0')}`, n: h % 3 === 0 ? 0 : 1, fail: h === 29 ? 1 : 0 }))
    const strip = signalStrip({ buckets })
    expect(strip).toHaveLength(24)
    expect(strip.at(-1).tone).toBe('bad')
    expect(strip.filter((b) => b.tone === 'none').length).toBeGreaterThan(0)
    expect(strip.filter((b) => b.tone === 'good').length).toBeGreaterThan(0)
    expect(signalStrip(null)).toEqual([])
  })
  it('sonuç tonu: zamanında iyi, geç sarı, kaçırılan / başarısız kırmızı, süren / bekleyen nötr', () => {
    expect(outcomeTone('on_time')).toBe('up')
    expect(outcomeTone('late')).toBe('warn')
    expect(outcomeTone('missed')).toBe('down')
    expect(outcomeTone('failed')).toBe('down')
    expect(outcomeTone('running')).toBe('unknown')
    expect(outcomeTone('pending')).toBe('unknown')
    expect(outcomeTone('x')).toBe('unknown')
  })
  it('sunucu alan anahtarı → formun alanı', () => {
    expect(formFieldOf('allowed_sources[3]')).toBe('allowed_sources')
    expect(formFieldOf('graceSeconds')).toBe('grace_seconds')
    expect(formFieldOf('teamId')).toBe('team_id')
    expect(formFieldOf('name')).toBe('name')
    expect(formFieldOf(null)).toBe('')
  })
})
