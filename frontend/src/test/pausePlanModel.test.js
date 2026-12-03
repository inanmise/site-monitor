import { describe, it, expect, beforeEach, vi } from 'vitest'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

// Süreli duraklatma (İ2 §7, 2026-12-03) — saf kurallar + sunucu sabitleriyle eşitlik + paylaşılan plan deposu.

const { apiMock } = vi.hoisted(() => ({ apiMock: { monitoring: { pausePlans: { list: vi.fn() } } } }))
vi.mock('../api/client', () => ({ api: apiMock }))

import {
  MAX_AHEAD_DAYS, MIN_AHEAD_SECONDS, PAUSE_MODES, PAUSE_PLAN_TYPES, REASON_MAX, canOfferPause, choiceProblem, parseInstant,
  pausePlanTypeOf, resumeAtOf, scheduleBody, scheduleOutcome, PAUSE_FAIL_CODES, failReasonKey,
} from '../components/monitoring/pause/pausePlanModel.js'
import {
  PAUSE_CHANGED_EVENT, ensurePausePlans, notifyPauseChanged, pausePlansOf, resetPausePlans,
} from '../components/monitoring/pause/pausePlanStore.js'

const HERE = path.dirname(fileURLToPath(import.meta.url))
const JAVA = fs.readFileSync(path.resolve(HERE,
  '../../../backend/src/main/java/com/sitemonitor/service/noise/MonitorPausePlanService.java'), 'utf8')
const constOf = (name) => {
  const m = new RegExp(`static final (?:long|int) ${name} = (\\d+)`).exec(JAVA)
  return m ? Number(m[1]) : null
}

describe('pausePlanModel — sunucuyla aynı sabitler', () => {
  it('türler, en erken / en geç devam ve neden sınırı Java kaynağıyla aynı', () => {
    const m = /List<String> TYPES = List\.of\(([\s\S]*?)\);/.exec(JAVA)
    expect(m, 'MonitorPausePlanService.TYPES okunamadı').not.toBeNull()
    const javaTypes = [...m[1].matchAll(/"([a-z]+)"/g)].map((x) => x[1])
    expect([...PAUSE_PLAN_TYPES].sort()).toEqual(javaTypes.sort())
    expect(MIN_AHEAD_SECONDS).toBe(constOf('MIN_AHEAD_SECONDS'))
    expect(MAX_AHEAD_DAYS).toBe(constOf('MAX_AHEAD_DAYS'))
    expect(REASON_MAX).toBe(constOf('REASON_MAX'))
  })
})

describe('pausePlanModel — kurallar', () => {
  const NOW = new Date('2026-12-03T10:00:00Z')

  it('tür adı büyük / küçük harften bağımsız; sertifika ve erişilebilirlik desteklenmez', () => {
    expect(pausePlanTypeOf('HTTP')).toBe('http')
    expect(pausePlanTypeOf(' dbquery ')).toBe('dbquery')
    expect(pausePlanTypeOf('SSL')).toBeNull()
    expect(pausePlanTypeOf('uptime')).toBeNull()
    expect(pausePlanTypeOf(null)).toBeNull()
  })

  it('zaman damgası bölge ekli ya da eksiz UTC okunur; bozuk değer null', () => {
    expect(parseInstant('2026-12-03T12:00:00').toISOString()).toBe('2026-12-03T12:00:00.000Z')
    expect(parseInstant('2026-12-03T12:00:00Z').toISOString()).toBe('2026-12-03T12:00:00.000Z')
    expect(parseInstant('2026-12-03T15:00:00+03:00').toISOString()).toBe('2026-12-03T12:00:00.000Z')
    expect(parseInstant('yarın')).toBeNull()
    expect(parseInstant('')).toBeNull()
  })

  it('hazır süreler şimdiden sayılır; tarih seçimi kendi anı; süresiz null', () => {
    expect(resumeAtOf({ mode: '1h' }, NOW).toISOString()).toBe('2026-12-03T11:00:00.000Z')
    expect(resumeAtOf({ mode: '1d' }, NOW).toISOString()).toBe('2026-12-04T10:00:00.000Z')
    expect(resumeAtOf({ mode: '1w' }, NOW).toISOString()).toBe('2026-12-10T10:00:00.000Z')
    expect(resumeAtOf({ mode: 'date', date: '2026-12-05T08:30:00' }, NOW).toISOString()).toBe('2026-12-05T08:30:00.000Z')
    expect(resumeAtOf({ mode: 'indefinite' }, NOW)).toBeNull()
  })

  it('istemci doğrulaması sunucunun kuralıyla aynı (60 sn – 90 gün, neden ≤ 500)', () => {
    expect(choiceProblem({ mode: 'x' }, NOW)).toBe('mode')
    expect(choiceProblem({ mode: '1h', reason: 'a'.repeat(501) }, NOW)).toBe('reason_long')
    expect(choiceProblem({ mode: '1h', reason: '  ' + 'a'.repeat(500) + '  ' }, NOW)).toBeNull()
    expect(choiceProblem({ mode: 'date', date: '' }, NOW)).toBe('date_required')
    expect(choiceProblem({ mode: 'date', date: 'bozuk' }, NOW)).toBe('date_required')
    expect(choiceProblem({ mode: 'date', date: '2026-12-03T10:00:30' }, NOW)).toBe('date_past')
    expect(choiceProblem({ mode: 'date', date: '2026-12-03T10:01:00' }, NOW)).toBeNull()
    expect(choiceProblem({ mode: 'date', date: '2027-03-03T10:00:00' }, NOW)).toBeNull()
    expect(choiceProblem({ mode: 'date', date: '2027-03-03T10:01:00' }, NOW)).toBe('date_too_far')
    expect(choiceProblem({ mode: 'indefinite' }, NOW)).toBeNull()
  })

  it('istek gövdesi: hazır süre dakika, tarih resume_at, süresiz indefinite; boş neden gönderilmez, süresizde hiç', () => {
    expect(scheduleBody({ mode: '1h', reason: '' })).toEqual({ minutes: 60 })
    expect(scheduleBody({ mode: '1w', reason: ' taşıma ' })).toEqual({ minutes: 10080, reason: 'taşıma' })
    expect(scheduleBody({ mode: 'date', date: '2026-12-05T08:30:00', reason: 'x' }))
      .toEqual({ resume_at: '2026-12-05T08:30:00', reason: 'x' })
    expect(scheduleBody({ mode: 'indefinite', reason: 'x' })).toEqual({ indefinite: true })
  })

  it('düğme yalnız yazabilene: izin + satırın can_edit\'i; sentetik izleme kendi iznini ister', () => {
    const canEdit = (k) => k === 'monitoring.crud'
    expect(canOfferPause({ type: 'http', monitor: { id: 1 }, canEdit })).toBe(true)
    expect(canOfferPause({ type: 'http', monitor: { id: 1, can_edit: false }, canEdit })).toBe(false)
    expect(canOfferPause({ type: 'http', monitor: { id: null }, canEdit })).toBe(false)
    expect(canOfferPause({ type: 'ssl', monitor: { id: 1 }, canEdit })).toBe(false)
    expect(canOfferPause({ type: 'scripted', monitor: { id: 1 }, canEdit })).toBe(false)
    expect(canOfferPause({ type: 'scripted', monitor: { id: 1 }, canEdit: (k) => k === 'monitoring.scripted' })).toBe(true)
    expect(canOfferPause({ type: 'http', monitor: { id: 1 }, canEdit: undefined })).toBe(false)
  })

  it('yanıt sınıflandırma: eski sunucu (405, kodsuz ya da NOT_FOUND 404) desteklenmiyor; izleme yok ayrı; alan hatası', () => {
    expect(scheduleOutcome({ success: true })).toEqual({ kind: 'ok' })
    expect(scheduleOutcome({ success: false, status: 405 }).kind).toBe('unsupported')
    expect(scheduleOutcome({ success: false, status: 404, code: 'NOT_FOUND' }).kind).toBe('unsupported')
    expect(scheduleOutcome({ success: false, status: 404 }).kind).toBe('unsupported')
    expect(scheduleOutcome({ success: false, status: 404, code: 'MONITOR_NOT_FOUND', error: 'yok' }))
      .toEqual({ kind: 'error', message: 'yok' })
    expect(scheduleOutcome({ success: false, status: 400, field: 'reason', error: 'uzun' }))
      .toEqual({ kind: 'field', field: 'reason', message: 'uzun' })
    expect(scheduleOutcome(null)).toEqual({ kind: 'error', message: '' })
    // duraklatıldı ama plan kurulamadı: ayrı sınıf (kart duraklatılmış gösterilir), sunucunun cümlesi taşınır
    expect(scheduleOutcome({ success: false, status: 409, code: 'PAUSE_PLAN_NOT_SET', error: 'plan kurulamadı' }))
      .toEqual({ kind: 'pausedNoPlan', message: 'plan kurulamadı' })
    expect(scheduleOutcome({ success: false, status: 409, code: 'PAUSE_PLAN_BUSY', error: 'meşgul' }))
      .toEqual({ kind: 'error', message: 'meşgul' })
  })

  it('başarısız devam neden kodları Java ERROR_CODES ile aynı; anahtar kuralı (tanınmayan → other, boş → null)', () => {
    const m = /List<String> ERROR_CODES = List\.of\(([\s\S]*?)\);/.exec(JAVA)
    expect(m, 'MonitorPausePlanService.ERROR_CODES okunamadı').not.toBeNull()
    const javaCodes = m[1].split(',').map((x) => x.trim()).map((name) => {
      const c = new RegExp(`static final String ${name} = "([A-Z_]+)"`).exec(JAVA)
      return c ? c[1] : name
    })
    expect([...PAUSE_FAIL_CODES]).toEqual(javaCodes)
    expect(failReasonKey('PERMISSION')).toBe('pause.reasonCode.PERMISSION')
    expect(failReasonKey('HTTP 500 — NullPointerException')).toBe('pause.reasonCode.other')
    expect(failReasonKey(null)).toBeNull()
    expect(failReasonKey('')).toBeNull()
  })

  it('seçenekler: 1 saat, 1 gün, 1 hafta, tarih, süresiz (sıra ekrandaki sıra)', () => {
    expect(PAUSE_MODES).toEqual(['1h', '1d', '1w', 'date', 'indefinite'])
  })
})

describe('pausePlanStore — tür başına paylaşılan okuma', () => {
  beforeEach(() => {
    resetPausePlans()
    apiMock.monitoring.pausePlans.list.mockReset()
  })

  it('aynı türün eşzamanlı istekleri TEK okuma; sonuç izleme kimliğine göre', async () => {
    let resolve
    apiMock.monitoring.pausePlans.list.mockReturnValue(new Promise((r) => { resolve = r }))
    const a = ensurePausePlans('http')
    const b = ensurePausePlans('http')
    expect(pausePlansOf('http').status).toBe('loading')
    resolve({ success: true, data: { items: [{ monitor_id: 7, resume_at: '2026-12-04T10:00:00' }] } })
    await Promise.all([a, b])
    expect(apiMock.monitoring.pausePlans.list).toHaveBeenCalledTimes(1)
    expect(pausePlansOf('http').status).toBe('ok')
    expect(pausePlansOf('http').plans.get('7').resume_at).toBe('2026-12-04T10:00:00')
    await ensurePausePlans('http')   // taze — yeni istek yok
    expect(apiMock.monitoring.pausePlans.list).toHaveBeenCalledTimes(1)
  })

  it('okunamayan plan "plan yok" sayılmaz (failed) ve 15 sn içinde yeniden istenmez; eski sunucu unsupported', async () => {
    apiMock.monitoring.pausePlans.list.mockResolvedValueOnce({ success: false, status: 500 })
    await ensurePausePlans('ping')
    expect(pausePlansOf('ping').status).toBe('failed')
    await ensurePausePlans('ping')
    expect(apiMock.monitoring.pausePlans.list).toHaveBeenCalledTimes(1)
    apiMock.monitoring.pausePlans.list.mockResolvedValueOnce({ success: false, status: 404, code: 'NOT_FOUND' })
    await ensurePausePlans('ping', { force: true })
    expect(pausePlansOf('ping').status).toBe('unsupported')
    apiMock.monitoring.pausePlans.list.mockRejectedValueOnce(new Error('ağ'))
    await ensurePausePlans('dns')
    expect(pausePlansOf('dns').status).toBe('failed')
  })

  it('değişiklik duyurusu sayfaya olay gönderir ve depoyu zorla yeniler; oturum sıfırlanınca eski yanıt yazılmaz', async () => {
    apiMock.monitoring.pausePlans.list.mockResolvedValue({ success: true, data: { items: [] } })
    await ensurePausePlans('port')
    const seen = []
    const h = (e) => seen.push(e.detail)
    window.addEventListener(PAUSE_CHANGED_EVENT, h)
    notifyPauseChanged('port', 3, false)
    window.removeEventListener(PAUSE_CHANGED_EVENT, h)
    expect(seen).toEqual([{ type: 'port', id: 3, active: false }])
    await vi.waitFor(() => expect(apiMock.monitoring.pausePlans.list).toHaveBeenCalledTimes(2))

    let resolve
    apiMock.monitoring.pausePlans.list.mockReturnValueOnce(new Promise((r) => { resolve = r }))
    const p = ensurePausePlans('keyword')
    resetPausePlans()
    resolve({ success: true, data: { items: [{ monitor_id: 1 }] } })
    await p
    expect(pausePlansOf('keyword').status).toBe('idle')
  })
})
