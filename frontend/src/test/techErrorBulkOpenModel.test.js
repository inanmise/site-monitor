import { describe, it, expect } from 'vitest'
import {
  BULK_OPEN_CARRY_STATES, BULK_OPEN_CONCURRENCY, BULK_OPEN_SKIP_REASONS, BULK_OPEN_STATUSES, carryIntoReport, classifyCreate,
  finishedCount, planBulkOpen, runBulkOpen, skipCounts, summarizeBulkOpen,
} from '../components/techerror/progress/bulkOpenModel.js'
import { TR } from '../i18n/tr.js'
import { EN } from '../i18n/en.js'

// "Bu ayın tüm raporlarını aç" (2026-12-25, A): plan (açılacaklar + atlananlar nedeniyle), tek tek açma (en çok 2 aynı
// anda), 409 REPORT_EXISTS = "zaten vardı", yanıtsız = "bilinmiyor" (yeniden denenmez), Durdur, geçen ayın metinleri.

const PERIOD = { year: 2026, month: 11 }
const ch = (id, extra = {}) => ({ id, name: `Kanal ${id}`, active: true, can_report: true, period_report: null, ...extra })

function deferred() {
  let resolve
  const promise = new Promise((r) => { resolve = r })
  return { promise, resolve }
}
const tick = () => new Promise((r) => setTimeout(r, 0))

describe('planBulkOpen', () => {
  it('etkin, raporu olmayan, açabildiği, paylaşımla görülmeyen kanallar açılır; ötekiler nedeniyle atlanır', () => {
    const list = [
      ch(1),
      ch(2, { active: false }),
      ch(3, { period_report: { id: 77, status: 'draft' } }),
      ch(4, { shared_access: true }),
      ch(5, { can_report: false }),
      ch(6, { can_report: undefined, can_edit: true }), // eski sunucu: can_edit
      ch(7, { can_report: undefined, can_edit: false }),
    ]
    const p = planBulkOpen(list, PERIOD)
    expect(p.create.map((c) => c.id)).toEqual([1, 6])
    expect(p.skipped.map((s) => [s.ch.id, s.reason])).toEqual([
      [2, 'inactive'], [3, 'exists'], [4, 'shared'], [5, 'no_permission'], [7, 'no_permission'],
    ])
  })

  it('pasif kanal raporu olsa da "pasif" nedeniyle atlanır (sıra: pasif → var → paylaşım → yetki)', () => {
    const p = planBulkOpen([ch(1, { active: false, period_report: { id: 3 }, shared_access: true })], PERIOD)
    expect(p.skipped[0].reason).toBe('inactive')
  })

  it('dönem bilinmiyorsa ya da liste yoksa plan boş', () => {
    expect(planBulkOpen([ch(1)], null)).toEqual({ create: [], skipped: [] })
    expect(planBulkOpen([ch(1)], { year: 2026 })).toEqual({ create: [], skipped: [] })
    expect(planBulkOpen(null, PERIOD)).toEqual({ create: [], skipped: [] })
  })

  it('skipCounts tüm nedenleri sıfırlarıyla verir', () => {
    expect(skipCounts([{ reason: 'exists' }, { reason: 'exists' }, { reason: 'shared' }])).toEqual({
      inactive: 0, exists: 2, shared: 1, no_permission: 0,
    })
    expect(Object.keys(skipCounts([]))).toEqual([...BULK_OPEN_SKIP_REASONS])
  })
})

describe('classifyCreate', () => {
  const ROWS = [
    [{ success: true, data: { id: 9 } }, { status: 'done', reportId: 9 }],
    [{ success: true, data: {} }, { status: 'unknown' }],
    [{ success: false, code: 'REPORT_EXISTS', report_id: 44, status: 409 }, { status: 'exists', reportId: 44 }],
    [{ success: false, code: 'REPORT_EXISTS' }, { status: 'exists', reportId: null }],
    [null, { status: 'unknown' }],
    [{ success: false, status: 0, code: 'NETWORK_ERROR' }, { status: 'unknown' }],
    [{ success: false, status: 504 }, { status: 'unknown' }],
    [{ success: false, code: 'REQUEST_TIMEOUT' }, { status: 'unknown' }],
    [{ success: false, status: 403, error: 'Bu takımda rapor açamazsınız.' }, { status: 'denied', message: 'Bu takımda rapor açamazsınız.' }],
    [{ success: false, status: 400, code: 'VALIDATION_FAILED', error: 'Dönem geçersiz.' }, { status: 'failed', message: 'Dönem geçersiz.', code: 'VALIDATION_FAILED' }],
  ]
  it.each(ROWS)('%j', (res, want) => {
    expect(classifyCreate(res)).toEqual(want)
  })
})

function makeApi(createImpl) {
  const calls = []
  let inFlight = 0
  let maxInFlight = 0
  return {
    calls,
    get maxInFlight() { return maxInFlight },
    createReport: async (id, year, month) => {
      calls.push([id, year, month])
      inFlight++
      maxInFlight = Math.max(maxInFlight, inFlight)
      try { return await createImpl(id) } finally { inFlight-- }
    },
    report: async () => { throw new Error('beklenmedik okuma') },
    saveReport: async () => { throw new Error('beklenmedik kayıt') },
  }
}

describe('runBulkOpen', () => {
  it('aynı anda en çok 2 istek; her kanal bir kez, dönemle açılır', async () => {
    const api = makeApi(async (id) => { await tick(); await tick(); return { success: true, data: { id: id * 10 } } })
    const items = [ch(1), ch(2), ch(3), ch(4), ch(5)]
    const res = await runBulkOpen({ items, api, period: PERIOD, concurrency: 8 })
    expect(BULK_OPEN_CONCURRENCY).toBe(2)
    expect(api.maxInFlight).toBe(2)
    expect(api.calls.map((c) => c[0]).sort()).toEqual([1, 2, 3, 4, 5])
    expect(api.calls.every((c) => c[1] === 2026 && c[2] === 11)).toBe(true)
    expect(res.map((r) => r.status)).toEqual(['done', 'done', 'done', 'done', 'done'])
    expect(res.map((r) => r.reportId)).toEqual([10, 20, 30, 40, 50])
  })

  it('409 REPORT_EXISTS başarı sayılır, 403 yetki yok, yanıtsız / istisna bilinmiyor — hiçbiri yeniden denenmez', async () => {
    const err = Object.assign(new Error('ağ'), {})
    Object.defineProperty(err, 'errorInfo', { value: { status: 0, code: 'NETWORK_ERROR' }, enumerable: false })
    const api = makeApi(async (id) => {
      if (id === 1) return { success: false, code: 'REPORT_EXISTS', report_id: 5, status: 409 }
      if (id === 2) return { success: false, status: 403, error: 'Yetki yok.' }
      if (id === 3) throw err
      if (id === 4) throw new Error('bilinmeyen')
      return { success: false, status: 504 }
    })
    const res = await runBulkOpen({ items: [ch(1), ch(2), ch(3), ch(4), ch(5)], api, period: PERIOD })
    expect(res.map((r) => r.status)).toEqual(['exists', 'denied', 'unknown', 'unknown', 'unknown'])
    expect(api.calls).toHaveLength(5) // her biri tek istek
    const s = summarizeBulkOpen(res)
    expect(s).toMatchObject({ done: 0, exists: 1, denied: 1, unknown: 3, failed: 0, stopped: 0 })
  })

  it('Durdur: başlamamış satırlar başlatılmaz, "durduruldu" olur; süren istek biter', async () => {
    const gates = new Map()
    const api = makeApi((id) => {
      const d = deferred()
      gates.set(id, d)
      return d.promise
    })
    let stop = false
    const updates = []
    const run = runBulkOpen({
      items: [ch(1), ch(2), ch(3), ch(4)], api, period: PERIOD, shouldStop: () => stop,
      onUpdate: (i, r) => updates.push([i, r.status]),
    })
    await tick()
    expect([...gates.keys()]).toEqual([1, 2]) // iki işçi
    stop = true
    gates.get(1).resolve({ success: true, data: { id: 11 } })
    gates.get(2).resolve({ success: true, data: { id: 22 } })
    const res = await run
    expect(res.map((r) => r.status)).toEqual(['done', 'done', 'stopped', 'stopped'])
    expect(api.calls).toHaveLength(2)
    expect(updates).toContainEqual([2, 'stopped'])
    expect(finishedCount(res)).toBe(4)
  })

  it('onUpdate hatası çalışmayı durdurmaz', async () => {
    const api = makeApi(async (id) => ({ success: true, data: { id } }))
    const res = await runBulkOpen({ items: [ch(1), ch(2)], api, period: PERIOD, onUpdate: () => { throw new Error('ui') } })
    expect(res.map((r) => r.status)).toEqual(['done', 'done'])
  })

  it('boş liste ya da dönem yok → istek yok', async () => {
    const api = makeApi(async () => ({ success: true, data: { id: 1 } }))
    expect(await runBulkOpen({ items: [], api, period: PERIOD })).toEqual([])
    expect(await runBulkOpen({ items: [ch(1)], api, period: null })).toEqual([{ status: 'stopped' }])
    expect(api.calls).toHaveLength(0)
  })

  it('finishedCount süren / bekleyen / taşınanları saymaz', () => {
    expect(finishedCount([{ status: 'pending' }, { status: 'running' }, { status: 'done', carrying: true }, { status: 'done' }, { status: 'unknown' }])).toBe(2)
  })
})

// ---- geçen ayın metinleri ----

const TPL = {
  lang: 'tr',
  sections: [
    { id: 'm', kind: 'metrics', title: 'Veriler', fields: [
      { id: 'cnt', type: 'number', label: 'Toplam işlem' },
      { id: 'note', type: 'textarea', label: 'Map notu' },
      { id: 'short', type: 'text', label: 'Kısa not' },
    ] },
    { id: 'issues', kind: 'issues', title: 'Konular', item_title: '{konu}' },
    { id: 'trend-note', kind: 'text', title: 'Grafikler hakkında', text: '{kanal} {ay} {yil} grafikleri.' },
  ],
}
const PREV_VALUES = {
  fields: { cnt: 500, note: 'Geçen ayın map notu', short: '' },
  texts: { 'trend-note': 'Elle yazılmış not' },
  issues: { issues: [{ id: 'p1', topic: 'Kart limiti', title: '', title_auto: true, description: 'x', errors: 10 }] },
}

function carryApi({ cur, prev, save }) {
  const saved = []
  return {
    saved,
    report: async (id) => (id === 900 ? prev : cur),
    saveReport: async (id, values, version) => {
      saved.push({ id, values, version })
      return typeof save === 'function' ? save() : save
    },
  }
}
const curResp = (extra = {}) => ({
  success: true,
  data: {
    report: { id: 55, year: 2026, month: 11, version: 3 },
    template: TPL,
    values: { fields: {}, texts: {}, issues: {} },
    previous: { id: 900, year: 2026, month: 10 },
    neighbors: { prev: { id: 900, year: 2026, month: 10 }, next: null },
    channel: { name: 'Mobil' },
    ...extra,
  },
})
const prevResp = { success: true, data: { report: { id: 900, year: 2026, month: 10 }, template: TPL, values: PREV_VALUES } }

describe('carryIntoReport', () => {
  it('yalnız metin bölümü ve not alanları yazılır; sayılar ve konular taşınmaz; okunan sürümle kaydedilir', async () => {
    const api = carryApi({ cur: curResp(), prev: prevResp, save: { success: true, data: {} } })
    const r = await carryIntoReport({ api, reportId: 55 })
    expect(r).toEqual({ state: 'ok', count: 2, from: { year: 2026, month: 10, exact: true } })
    expect(api.saved).toHaveLength(1)
    const { id, values, version } = api.saved[0]
    expect(id).toBe(55)
    expect(version).toBe(3)
    expect(values.fields.note).toBe('Geçen ayın map notu')
    expect(values.fields.cnt).toBeUndefined()
    expect(values.texts['trend-note']).toBe('Elle yazılmış not')
    expect(values.issues?.issues ?? []).toEqual([])
  })

  it('önceki rapor yok → nosource (kayıt yok); taşınacak şey yok → nothing', async () => {
    const none = carryApi({ cur: curResp({ previous: null, neighbors: { prev: null, next: null } }), prev: prevResp, save: { success: true } })
    expect(await carryIntoReport({ api: none, reportId: 55 })).toEqual({ state: 'nosource' })
    expect(none.saved).toHaveLength(0)

    const emptyPrev = { ...prevResp, data: { ...prevResp.data, values: { fields: { cnt: 1 } } } }
    const nothing = carryApi({ cur: curResp(), prev: emptyPrev, save: { success: true } })
    expect((await carryIntoReport({ api: nothing, reportId: 55 })).state).toBe('nothing')
    expect(nothing.saved).toHaveLength(0)
  })

  it('kayıt yanıtsız → bilinmiyor; 409 → failed; okuma başarısız → failed; eski sunucu (alan yok) → failed', async () => {
    const unsure = carryApi({ cur: curResp(), prev: prevResp, save: { success: false, status: 504 } })
    expect((await carryIntoReport({ api: unsure, reportId: 55 })).state).toBe('unknown')

    const conflict = carryApi({ cur: curResp(), prev: prevResp, save: { success: false, status: 409, code: 'CONCURRENT_MODIFICATION', error: 'Değişti' } })
    expect(await carryIntoReport({ api: conflict, reportId: 55 })).toMatchObject({ state: 'failed', message: 'Değişti' })

    const readFail = carryApi({ cur: { success: false, status: 500 }, prev: prevResp, save: { success: true } })
    expect(await carryIntoReport({ api: readFail, reportId: 55 })).toEqual({ state: 'failed' })

    const old = curResp()
    delete old.data.previous
    delete old.data.neighbors
    const oldApi = carryApi({ cur: old, prev: prevResp, save: { success: true } })
    expect(await carryIntoReport({ api: oldApi, reportId: 55 })).toEqual({ state: 'failed' })
  })

  it('kayıt istisnası (ağ) bilinmiyor sayılır, asla fırlatmaz', async () => {
    const err = new Error('ağ')
    Object.defineProperty(err, 'errorInfo', { value: { status: 0, code: 'NETWORK_ERROR' }, enumerable: false })
    const api = carryApi({ cur: curResp(), prev: prevResp, save: () => { throw err } })
    expect((await carryIntoReport({ api, reportId: 55 })).state).toBe('unknown')
    const boom = { report: async () => { throw new Error('x') }, saveReport: async () => ({}) }
    expect(await carryIntoReport({ api: boom, reportId: 55 })).toEqual({ state: 'failed' })
  })

  it('runBulkOpen taşıma açıkken yalnız BU ÇALIŞMADA açılan rapora yazar', async () => {
    const saved = []
    const api = {
      createReport: async (id) => (id === 1 ? { success: true, data: { id: 55 } } : { success: false, code: 'REPORT_EXISTS', report_id: 66 }),
      report: async (id) => (id === 900 ? prevResp : curResp()),
      saveReport: async (id) => { saved.push(id); return { success: true } },
    }
    const res = await runBulkOpen({ items: [ch(1), ch(2)], api, period: PERIOD, carry: true })
    expect(res[0]).toMatchObject({ status: 'done', carry: { state: 'ok', count: 2 } })
    expect(res[1]).toEqual({ status: 'exists', reportId: 66 })
    expect(saved).toEqual([55])
    expect(summarizeBulkOpen(res)).toMatchObject({ done: 1, exists: 1, carried: 1, carryProblems: 0 })
  })
})

describe('arayüz metinleri', () => {
  it('her durum / neden / taşıma sonucu TR ve EN sözlükte var', () => {
    const keys = [
      ...BULK_OPEN_SKIP_REASONS.map((r) => `te.bulkopen.skip.${r}`),
      ...BULK_OPEN_STATUSES.map((s) => `te.bulkopen.st.${s}`),
      ...BULK_OPEN_CARRY_STATES.map((s) => `te.bulkopen.carry.${s}`),
      'te.bulkopen.carry.running', 'te.bulkopen.carry.ok.one', 'te.bulkopen.start.one', 'te.bulkopen.intro.one',
    ]
    for (const k of keys) {
      expect(TR[k], k).toBeTruthy()
      expect(EN[k], k).toBeTruthy()
    }
  })
})
