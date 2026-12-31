import { describe, it, expect } from 'vitest'
import fs from 'node:fs'
import path from 'node:path'
import {
  DEFAULT_TIME, LAST_REASONS, MAIN_ID, MAX_VIEWS, SKIP_REASONS, changedBody, formFromData, isUnsupported, lastView,
  serverFieldErrors, toggleView, validTime, validateForm, viewKey, viewOptions,
} from '../components/mydash/mydashMailModel.js'
import { DEFAULT_TYPES } from '../components/mydash/myDashModel.js'
import { MONITOR_TYPES, URL_VIEW_TABS } from '../hooks/userPrefsModel.js'
import { EN } from '../i18n/en.js'
import { TR } from '../i18n/tr.js'

const JAVA_RULES = path.resolve(__dirname, '../../../backend/src/main/java/com/sitemonitor/service/mydash/MydashMailRules.java')
const JAVA_CTRL = path.resolve(__dirname, '../../../backend/src/main/java/com/sitemonitor/controller/MydashMailController.java')
const JAVA_PREFS = path.resolve(__dirname, '../../../backend/src/main/java/com/sitemonitor/service/UserPreferencesService.java')

const quoted = (s) => [...s.matchAll(/"([^"]+)"/g)].map((m) => m[1])

describe('sabah özeti — sunucuyla aynı kurallar (kaynak kapısı)', () => {
  const rules = fs.readFileSync(JAVA_RULES, 'utf8')
  it('varsayılan pano kutuları myDashModel.DEFAULT_TYPES ile aynı sırada', () => {
    const line = rules.match(/DEFAULT_TYPES\s*=\s*List\.of\(([^)]*)\)/)
    expect(line).not.toBeNull()
    expect(quoted(line[1])).toEqual([...DEFAULT_TYPES])
  })
  it('görünüm listeleri = userPrefsModel.URL_VIEW_TABS (izleme türleri + ek listeler)', () => {
    const extra = rules.match(/s\.addAll\(List\.of\(([^)]*)\)\)/)
    expect(extra).not.toBeNull()
    const prefs = fs.readFileSync(JAVA_PREFS, 'utf8')
    const mt = prefs.match(/MONITOR_TYPES\s*=\s*[\s\S]*?Set\.of\(([\s\S]*?)\);/)
    expect(mt).not.toBeNull()
    const javaSet = new Set([...quoted(mt[1]), ...quoted(extra[1])])
    expect(new Set(URL_VIEW_TABS)).toEqual(javaSet)
    expect(new Set(MONITOR_TYPES)).toEqual(new Set(quoted(mt[1])))
  })
  it('sınırlar ve saat kuralı Java ile aynı', () => {
    expect(rules).toMatch(new RegExp(`MAX_VIEWS\\s*=\\s*${MAX_VIEWS}\\b`))
    expect(rules).toMatch(new RegExp(`DEFAULT_TIME\\s*=\\s*"${DEFAULT_TIME}"`))
    for (const t of ['00:00', '08:00', '23:59', '09:05']) expect(validTime(t)).toBe(true)
    for (const t of ['24:00', '8:00', '08:60', '', null, '08:00:00', ' 08:00']) expect(validTime(t)).toBe(false)
  })
  it('son gönderim neden kodları denetleyicinin ürettikleriyle aynı küme', () => {
    const ctrl = fs.readFileSync(JAVA_CTRL, 'utf8')
    const body = ctrl.match(/static String reasonOf\(String mailStatus\) \{([\s\S]*?)\n {4}\}/)
    expect(body).not.toBeNull()
    const codes = new Set([...body[1].matchAll(/return "([a-z_]+)";/g)].map((m) => m[1]))
    expect(codes).toEqual(new Set(LAST_REASONS))
    for (const r of SKIP_REASONS) expect(LAST_REASONS).toContain(r)
  })
  it('her son gönderim / atlama metni TR ve EN sözlükte', () => {
    const keys = ['mydash.mail.last.sent', 'mydash.mail.last.queued', 'mydash.mail.last.sending', 'mydash.mail.last.undelivered',
      'mydash.mail.last.unknown', 'mydash.mail.last.skipped.other', ...SKIP_REASONS.map((r) => `mydash.mail.last.skipped.${r}`)]
    for (const k of keys) {
      expect(EN[k], k).toBeTruthy()
      expect(TR[k], k).toBeTruthy()
    }
  })
})

describe('formFromData', () => {
  it('boş / bozuk yanıt → güvenli varsayılanlar (kapalı, 08:00, hafta içi, ana pano)', () => {
    for (const d of [null, undefined, {}, { time: '25:00', dashboard_id: '', saved_views: 'x' }]) {
      expect(formFromData(d)).toEqual({ enabled: false, time: DEFAULT_TIME, weekdaysOnly: true, dashboardId: MAIN_ID, views: [] })
    }
  })
  it('yalnız adres-tabanlı listeler, en çok 5 görünüm; enabled yalnız true ise açık', () => {
    const f = formFromData({
      enabled: 'true', time: '07:30', weekdays_only: false, dashboard_id: 'sabah',
      saved_views: [
        { list: 'all', name: 'Sertifikalar' }, { list: 'http', name: 'A' }, { list: 'ping', name: 'B' }, null,
        { list: 'dns', name: 'C' }, { list: 'port', name: 'D' }, { list: 'keyword', name: 'E' }, { list: 'page', name: 'F' },
      ],
    })
    expect(f.enabled).toBe(false)
    expect(f.time).toBe('07:30')
    expect(f.weekdaysOnly).toBe(false)
    expect(f.dashboardId).toBe('sabah')
    expect(f.views.map((v) => v.name)).toEqual(['A', 'B', 'C', 'D', 'E'])
  })
})

describe('changedBody — yalnız değişen alanlar + sürüm', () => {
  const base = { enabled: false, time: '08:00', weekdaysOnly: true, dashboardId: 'main', views: [{ list: 'http', name: 'A' }] }
  it('hiçbir şey değişmediyse null (istek gönderilmez)', () => {
    expect(changedBody({ ...base, views: [{ list: 'http', name: 'A' }] }, base, 3)).toBeNull()
  })
  it('değişen alanlar sunucu adlarıyla; değişmeyenler gönderilmez', () => {
    expect(changedBody({ ...base, enabled: true, time: '07:15' }, base, 2)).toEqual({ enabled: true, time: '07:15', version: 2 })
    expect(changedBody({ ...base, weekdaysOnly: false, dashboardId: 'x' }, base, 0))
      .toEqual({ weekdays_only: false, dashboard_id: 'x', version: 0 })
  })
  it('görünüm sırası da değişiklik; liste tam gönderilir', () => {
    const b = { ...base, views: [{ list: 'http', name: 'A' }, { list: 'ping', name: 'B' }] }
    const body = changedBody({ ...b, views: [{ list: 'ping', name: 'B' }, { list: 'http', name: 'A' }] }, b, 1)
    expect(body.saved_views).toEqual([{ list: 'ping', name: 'B' }, { list: 'http', name: 'A' }])
  })
  it('bozuk sürüm → 0 (sunucu 409 ile son hâli ister)', () => {
    expect(changedBody({ ...base, enabled: true }, base, undefined).version).toBe(0)
    expect(changedBody({ ...base, enabled: true }, base, -1).version).toBe(0)
    expect(changedBody({ ...base, enabled: true }, base, 1.5).version).toBe(0)
  })
})

describe('validateForm / toggleView / viewOptions', () => {
  it('saat biçimi ve en çok 5 görünüm', () => {
    expect(validateForm({ time: '08:00', views: [] })).toEqual({})
    expect(validateForm({ time: '8', views: [] })).toEqual({ time: 'mydash.mail.err.time' })
    const six = Array.from({ length: 6 }, (_, i) => ({ list: 'http', name: `V${i}` }))
    expect(validateForm({ time: '08:00', views: six })).toEqual({ saved_views: 'mydash.mail.err.tooManyViews' })
  })
  it('aç / kapat; dolunca aynı dizi döner', () => {
    const a = { list: 'http', name: 'A' }
    expect(toggleView([], a)).toEqual([a])
    expect(toggleView([a], a)).toEqual([])
    const five = Array.from({ length: 5 }, (_, i) => ({ list: 'http', name: `V${i}` }))
    expect(toggleView(five, { list: 'ping', name: 'X' })).toBe(five)
    expect(toggleView(five, five[2])).toHaveLength(4)
  })
  it('seçenekler: geçersiz liste ve tekrar atılır; seçili ama artık olmayan görünüm "missing"', () => {
    const opts = viewOptions(
      [{ list: 'http', name: 'A' }, { list: 'http', name: 'A' }, { list: 'all', name: 'S' }, { list: 'ping' }],
      [{ list: 'http', name: 'A' }, { list: 'dns', name: 'Silinmiş' }],
    )
    expect(opts).toEqual([{ list: 'http', name: 'A', missing: false }, { list: 'dns', name: 'Silinmiş', missing: true }])
    expect(viewKey({ list: 'a', name: 'b' })).not.toBe(viewKey({ list: 'ab', name: '' }))
  })
})

describe('lastView — bilinmeyen asla yeşil değil', () => {
  it('ton ve metin anahtarı', () => {
    expect(lastView(null)).toBeNull()
    expect(lastView({ status: 'SENT' })).toEqual({ tone: 'success', key: 'mydash.mail.last.sent' })
    expect(lastView({ status: 'SENT', reason: 'queued' })).toEqual({ tone: 'info', key: 'mydash.mail.last.queued' })
    expect(lastView({ status: 'SENDING' }).tone).toBe('info')
    expect(lastView({ status: 'SKIPPED', reason: 'maintenance' })).toEqual({ tone: 'warning', key: 'mydash.mail.last.skipped.maintenance' })
    expect(lastView({ status: 'SKIPPED', reason: 'failed' }).key).toBe('mydash.mail.last.skipped.other')
    expect(lastView({ status: 'SKIPPED', reason: 'smtp.example.com' }).key).toBe('mydash.mail.last.skipped.other')
    expect(lastView({ status: 'FAILED' })).toEqual({ tone: 'danger', key: 'mydash.mail.last.undelivered' })
    for (const s of ['UNKNOWN', 'WHATEVER', undefined]) {
      const v = lastView({ status: s })
      expect(v.tone).toBe('neutral')
      expect(v.tone).not.toBe('success')
    }
  })
})

describe('yanıt sınıflandırma', () => {
  it('eski pod: 404 / 405', () => {
    expect(isUnsupported({ success: false, status: 404 })).toBe(true)
    expect(isUnsupported({ success: false, status: 405 })).toBe(true)
    expect(isUnsupported({ success: false, status: 500 })).toBe(false)
    expect(isUnsupported(null)).toBe(false)
  })
  it('400 alan hatası alanın altına', () => {
    expect(serverFieldErrors({ success: false, status: 400, field: 'time', error: 'Saat bozuk' })).toEqual({ time: 'Saat bozuk' })
    expect(serverFieldErrors({ success: false, status: 400, field: 'time', message: 'M' })).toEqual({ time: 'M' })
    expect(serverFieldErrors({ success: false, status: 409, field: 'time', error: 'x' })).toEqual({})
    expect(serverFieldErrors({ success: false, status: 400, error: 'x' })).toEqual({})
  })
})
