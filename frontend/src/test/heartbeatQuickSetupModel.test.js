import { describe, it, expect } from 'vitest'
import {
  QS_STEPS, QS_PRESETS, PRESET_INTERVAL, POLL_MS, POLL_MAX_MS, GRACE_AUTO_MIN, GRACE_AUTO_MAX, MIN_CRON_GAP,
  isTime, graceForPeriod, normalizeCron, analyzeCron, presetSchedule, emptyQuickForm, withAutoGrace, graceMinutesProblem,
  nameProblem, stepProblems, errorsByStep, firstErrorStep, toLongForm, isQuickDirty, findByName, firstSignalOf, waitStep,
} from '../components/heartbeat/quick/quickSetupModel.js'
import { GRACE_DEFAULT, GRACE_MIN, GRACE_MAX, NAME_MAX } from '../components/heartbeat/heartbeatModel.js'

/** Nabız "Hızlı kur" sihirbazının saf kuralları (H1, 2026-12-25). */
describe('hızlı kurulum — tolerans kuralı (dönemin %20\'si, 1–60 dk)', () => {
  it.each([
    [300, 60], [900, 180], [3600, 720], [86400, 3600], [7 * 86400, 3600], [60, 60], [120, 60],
  ])('dönem %i sn → tolerans %i sn', (period, grace) => {
    expect(graceForPeriod(period)).toBe(grace)
  })
  it('bilinmeyen dönem → varsayılan tolerans (5 dk)', () => {
    for (const v of [null, undefined, 0, -5, NaN, 'abc']) expect(graceForPeriod(v)).toBe(GRACE_DEFAULT)
  })
  it('önerilen tolerans her zaman sunucu aralığında (30–86 400 sn)', () => {
    for (let p = 60; p < 40 * 86400; p += 7919) {
      const g = graceForPeriod(p)
      expect(g).toBeGreaterThanOrEqual(Math.max(GRACE_MIN, GRACE_AUTO_MIN))
      expect(g).toBeLessThanOrEqual(Math.min(GRACE_MAX, GRACE_AUTO_MAX))
    }
  })
})

describe('hızlı kurulum — cron', () => {
  it('sunucunun tanımadığı makrolar çevrilir, @reboot / bilinmeyen null', () => {
    expect(normalizeCron('  @MIDNIGHT ')).toBe('0 0 * * *')
    expect(normalizeCron('@yearly')).toBe('0 0 1 1 *')
    expect(normalizeCron('@annually')).toBe('0 0 1 1 *')
    expect(normalizeCron('@Daily')).toBe('@daily')
    expect(normalizeCron('@reboot')).toBeNull()
    expect(normalizeCron('@every5m')).toBeNull()
    expect(normalizeCron('0   2  * * *')).toBe('0 2 * * *')
    expect(normalizeCron('')).toBeNull()
    expect(normalizeCron('x'.repeat(121))).toBeNull()
  })
  it('çözüm: dönem, sıklık ve sorunlar', () => {
    expect(analyzeCron('')).toMatchObject({ problem: 'required' })
    expect(analyzeCron('bogus')).toMatchObject({ problem: 'invalid' })
    expect(analyzeCron('0 2 * * *')).toMatchObject({ problem: null, period: 86400, expr: '0 2 * * *' })
    expect(analyzeCron('*/15 * * * *')).toMatchObject({ problem: null, period: 900 })
    expect(analyzeCron('@hourly')).toMatchObject({ problem: null, period: 3600 })
    // 6 alanlı (saniyeli) ifade 60 sn'den sık tetikler → sunucu reddeder
    expect(analyzeCron('*/10 * * * * *')).toMatchObject({ problem: 'tooFrequent' })
    expect(analyzeCron('*/10 * * * * *').minGap).toBeLessThan(MIN_CRON_GAP)
    // 30 Şubat hiç gelmez
    expect(analyzeCron('0 0 30 2 *')).toMatchObject({ problem: 'neverRuns' })
    // Spring'e özgü belirteç: istemci çözemez, sunucu karar verir (engellenmez)
    expect(analyzeCron('0 0 L * *')).toMatchObject({ problem: 'unverified', expr: '0 0 L * *' })
  })
  it('ayın günü + haftanın günü birlikte kısıtlıysa İKİSİ BİRDEN tutmalı (Spring kuralı)', () => {
    // 13'ü VE Cuma — yalnız "13 Cuma"larda; dönem bir aydan uzun
    const a = analyzeCron('0 9 13 * 5')
    expect(a.problem).toBeNull()
    expect(a.period).toBeGreaterThan(28 * 86400)
  })
  it('düşmanca girdi sınırlı sürede biter', () => {
    const t0 = Date.now()
    for (const s of ['*/1 */1 */1 */1 */1', '1,'.repeat(60), '0 '.repeat(200), '@'.repeat(500)]) analyzeCron(s)
    expect(Date.now() - t0).toBeLessThan(2000)
  })
})

describe('hızlı kurulum — hazır zamanlamalar', () => {
  it('adım sırası ve hazır seçenekler sabit', () => {
    expect([...QS_STEPS]).toEqual(['basics', 'schedule', 'create', 'key', 'signal'])
    expect([...QS_PRESETS]).toEqual(['every5', 'every15', 'hourly', 'daily', 'weekdays', 'weekly', 'cron'])
  })
  it('aralık kipindeki hazır seçenekler', () => {
    for (const p of ['every5', 'every15', 'hourly']) {
      const r = presetSchedule({ preset: p })
      expect(r.schedule).toMatchObject({ schedule_mode: 'INTERVAL', interval_seconds: PRESET_INTERVAL[p] })
      expect(r.period).toBe(PRESET_INTERVAL[p])
    }
  })
  it('günlük / iş günü / haftalık cron üretir', () => {
    expect(presetSchedule({ preset: 'daily', time: '02:30' }).schedule).toMatchObject({ schedule_mode: 'CRON', cron_expression: '30 2 * * *' })
    expect(presetSchedule({ preset: 'weekdays', time: '07:05' }).schedule.cron_expression).toBe('5 7 * * 1-5')
    expect(presetSchedule({ preset: 'weekly', time: '23:59', day: 7 }).schedule.cron_expression).toBe('59 23 * * 0')
    expect(presetSchedule({ preset: 'weekly', time: '00:00', day: 1 }).period).toBe(7 * 86400)
  })
  it('geçersiz saat / gün / cron alan hatası verir', () => {
    expect(presetSchedule({ preset: 'daily', time: '24:00' })).toEqual({ problem: { time: 'time' } })
    expect(presetSchedule({ preset: 'weekly', time: '01:00', day: 8 })).toEqual({ problem: { day: 'day' } })
    expect(presetSchedule({ preset: 'cron', cron: '' })).toEqual({ problem: { cron_expression: 'required' } })
    expect(presetSchedule({ preset: 'cron', cron: '* * * * * *' })).toEqual({ problem: { cron_expression: 'tooFrequent' } })
    expect(presetSchedule({ preset: 'bogus' })).toEqual({ problem: { preset: 'required' } })
    expect(presetSchedule({ preset: 'cron', cron: '0 0 L * *' })).toMatchObject({ unverified: true })
  })
  it('isTime yalnız HH:mm', () => {
    expect(isTime('00:00')).toBe(true)
    expect(isTime('23:59')).toBe(true)
    for (const v of ['24:00', '7:00', '07:60', '', null, '07:00:00']) expect(isTime(v)).toBe(false)
  })
})

describe('hızlı kurulum — form ve adım kuralları', () => {
  it('boş form saatlik + 12 dk tolerans; otomatik tolerans dönemi izler, elle değiştirilince durur', () => {
    const f = emptyQuickForm({ teamId: 7 })
    expect(f).toMatchObject({ preset: 'hourly', graceMinutes: 12, teamId: '7', tags: 'nabiz', graceTouched: false })
    expect(withAutoGrace({ ...f, preset: 'every5' }).graceMinutes).toBe(1)
    expect(withAutoGrace({ ...f, preset: 'daily', time: '02:00' }).graceMinutes).toBe(60)
    const touched = { ...f, preset: 'every5', graceMinutes: 30, graceTouched: true }
    expect(withAutoGrace(touched)).toBe(touched)
    const same = { ...f }
    expect(withAutoGrace(same)).toBe(same)
  })
  it('tolerans dakika denetimi', () => {
    expect(graceMinutesProblem('')).toBe('required')
    expect(graceMinutesProblem(0)).toBe('range')
    expect(graceMinutesProblem(1.5)).toBe('range')
    expect(graceMinutesProblem(1441)).toBe('range')
    expect(graceMinutesProblem(1)).toBeNull()
    expect(graceMinutesProblem(1440)).toBeNull()
  })
  it('ad denetimi (zorunlu, uzunluk, denetim karakteri)', () => {
    expect(nameProblem('  ')).toBe('required')
    expect(nameProblem('a'.repeat(NAME_MAX + 1))).toBe('tooLong')
    expect(nameProblem('yedek\niş')).toBe('control')
    expect(nameProblem('Gece yedeği')).toBeNull()
  })
  it('adım hataları sunucu alan adlarıyla; takım zorunluluğu seçilebilir', () => {
    expect(stepProblems('basics', { name: '', teamId: '', groupName: '', tags: '' }))
      .toEqual({ name: 'required', team_id: 'required', group_name: 'required', tags: 'required' })
    expect(stepProblems('basics', { name: 'x', teamId: '', groupName: 'g', tags: 't' }, { teamRequired: false })).toEqual({})
    expect(stepProblems('schedule', { preset: 'daily', time: 'x', graceMinutes: '' }))
      .toEqual({ time: 'time', grace_seconds: 'required' })
    expect(stepProblems('create', {})).toEqual({})
  })
  it('sunucu alan hataları adımlarına döner; bilinmeyen alan oluşturma bandına', () => {
    const errs = { name: 'dup', cron_expression: 'bad', grace_seconds: 'x', weird: 'y' }
    expect(errorsByStep(errs)).toEqual({ basics: { name: 'dup' }, schedule: { cron_expression: 'bad', grace_seconds: 'x' }, create: { weird: 'y' } })
    expect(firstErrorStep(errs)).toBe('basics')
    expect(firstErrorStep({ interval_seconds: 'x' })).toBe('schedule')
    expect(firstErrorStep({})).toBeNull()
  })
  it('"Gelişmiş görünüm" uzun formu sihirbaz değerleriyle kurar (hiçbir şey kaybolmaz)', () => {
    const base = { name: '', teamId: '', groupName: '', tags: '', purpose: 'eski amaç', graceSeconds: 300, schedule: { schedule_mode: 'INTERVAL', interval_seconds: 300, windows: [['09:00', '18:00']] } }
    const f = { ...emptyQuickForm({ teamId: 3 }), name: ' Yedek ', groupName: 'g', tags: 'a,b', preset: 'daily', time: '02:00', graceMinutes: 45 }
    const long = toLongForm(base, f)
    expect(long).toMatchObject({ name: 'Yedek', teamId: '3', groupName: 'g', tags: 'a,b', purpose: 'eski amaç', graceSeconds: 2700, graceCustom: true })
    expect(long.schedule).toMatchObject({ schedule_mode: 'CRON', cron_expression: '0 2 * * *', windows: [['09:00', '18:00']] })
    // geçersiz tolerans uzun formun değerini bozmaz
    expect(toLongForm(base, { ...f, graceMinutes: '' }).graceSeconds).toBe(300)
    // geçersiz zamanlama uzun formun zamanlamasını korur
    expect(toLongForm(base, { ...f, preset: 'daily', time: 'x' }).schedule).toBe(base.schedule)
  })
  it('kirli form denetimi', () => {
    const init = emptyQuickForm()
    expect(isQuickDirty(init, init)).toBe(false)
    expect(isQuickDirty({ ...init, name: 'x' }, init)).toBe(true)
    expect(isQuickDirty(null, init)).toBe(false)
  })
})

describe('hızlı kurulum — belirsiz oluşturma ve ilk sinyal', () => {
  it('ada göre bulma büyük-küçük harf ve boşluk duyarsız', () => {
    const rows = [{ id: 1, name: 'Gece Yedeği' }, { id: 2, name: 'b' }]
    expect(findByName(rows, '  gece yedeği ')).toEqual(rows[0])
    expect(findByName(rows, 'yok')).toBeNull()
    expect(findByName(null, 'b')).toBeNull()
    expect(findByName(rows, '')).toBeNull()
  })
  it('ilk gerçek sinyal SUCCESS / FAIL / START (MISSED / OVERRUN sayılmaz)', () => {
    expect(firstSignalOf([{ signal: 'MISSED' }, { signal: 'start', id: 3 }])).toEqual({ signal: 'start', id: 3 })
    expect(firstSignalOf([{ signal: 'OVERRUN' }])).toBeNull()
    expect(firstSignalOf(null)).toBeNull()
  })
  it('bekleme adımı: bulundu / zaman aşımı / gizli sekme / yokla', () => {
    expect(waitStep({ found: true, startedAt: 0, now: POLL_MAX_MS * 2 })).toEqual({ action: 'done', delayMs: 0 })
    expect(waitStep({ startedAt: 0, now: POLL_MAX_MS })).toEqual({ action: 'timeout', delayMs: 0 })
    expect(waitStep({ startedAt: 0, now: 1000, hidden: true })).toEqual({ action: 'wait', delayMs: 0 })
    expect(waitStep({ startedAt: 0, now: 1000 })).toEqual({ action: 'poll', delayMs: POLL_MS })
    expect(POLL_MS).toBe(3000)
    expect(POLL_MAX_MS).toBe(15 * 60_000)
  })
})
