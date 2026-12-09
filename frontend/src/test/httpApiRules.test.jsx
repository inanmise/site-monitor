import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, fireEvent, waitFor, within, fillGroupAndTags } from './test-utils.jsx'
import { readJavaMain } from './helpers/javaTable.js'
import HttpMonitorPage from '../components/HttpMonitorPage.jsx'
import HttpApiRulesEditor from '../components/http/HttpApiRulesEditor.jsx'
import {
  HEADER_OPS, JSON_OPS, MAX_RULES, RULE_KINDS, RULE_LIMITS, emptyRule, isMirrorable, rulesFormFrom, rulesPayload,
  validateRules, finalUrlOk,
} from '../components/http/httpRulesModel.js'
import { ADV_EMPTY, advFormFrom, httpAdvancedPayload, httpAdvancedTestPayload } from '../components/http/httpAdvancedModel.js'

const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))

vi.mock('../api/client', () => ({
  formatDate:    (s) => s ?? '',
  formatDateSec: (s) => s ?? '',
  formatDateOnly: (s) => s ?? '',
  api: withApiFallback({
    monitoring: {
      listGroups:        vi.fn(() => Promise.resolve({ success: true, data: [] })),
      monitorDefaults:   vi.fn(() => Promise.resolve({ success: true, data: { http: {} } })),
      getHttpMonitors:   vi.fn(),
      getCheckHistory:   vi.fn(),
      getCheckHistoryCsvUrl: vi.fn(() => '#'),
      createHttpMonitor: vi.fn(),
      updateHttpMonitor: vi.fn(),
      deleteHttpMonitor: vi.fn(),
      triggerHttpCheck:  vi.fn(),
      testHttp:          vi.fn(),
    },
    admin: { getTeams: vi.fn(), getAlerts: vi.fn() },
  }),
}))
import { api } from '../api/client'

/** İ3 §15 (2026-12-03): HTTP API doğrulama kuralları — model sunucuyla aynı, kural kipi yükü, alan hataları. */

const javaList = (src, name) => {
  const m = src.match(new RegExp(`${name} = List\\.of\\(([^)]*)\\)`))
  return m[1].split(',').map((x) => x.trim().replace(/"/g, ''))
}

describe('httpRulesModel — sunucuyla aynı sözlük', () => {
  it('tür / işleç listeleri ve sınırlar HttpApiRules.java ile aynı', () => {
    const src = readJavaMain('service/http/HttpApiRules.java')
    expect(RULE_KINDS).toEqual(javaList(src, 'KINDS'))
    expect(JSON_OPS).toEqual(javaList(src, 'JSON_OPS'))
    expect(HEADER_OPS).toEqual(javaList(src, 'HEADER_OPS'))
    expect(MAX_RULES).toBe(Number(src.match(/MAX_RULES = (\d+)/)[1]))
    expect(RULE_LIMITS.maxValue).toBe(Number(src.match(/MAX_VALUE = (\d+)/)[1]))
    expect(RULE_LIMITS.maxHeaderName).toBe(Number(src.match(/MAX_HEADER_NAME = (\d+)/)[1]))
    const reqRules = readJavaMain('service/http/HttpRequestRules.java')
    expect(RULE_LIMITS.maxSizeBytes).toBe(Number(reqRules.match(/MAX_RESPONSE_BYTES = ([\d_]+)/)[1].replace(/_/g, '')))
  })

  it('basit kipe sığma: tek JSON = (değerli) / var; VEYA, başka tür ve fazla kural sığmaz', () => {
    expect(isMirrorable([], 'AND')).toBe(true)
    expect(isMirrorable([{ kind: 'JSON', op: 'EQ', value: 'UP' }], 'AND')).toBe(true)
    expect(isMirrorable([{ kind: 'JSON', op: 'EXISTS' }], 'AND')).toBe(true)
    expect(isMirrorable([{ kind: 'JSON', op: 'EQ', value: '' }], 'AND')).toBe(false)
    expect(isMirrorable([{ kind: 'JSON', op: 'EQ', value: 'UP' }], 'OR')).toBe(false)
    expect(isMirrorable([{ kind: 'HEADER', op: 'EXISTS' }], 'AND')).toBe(false)
    expect(isMirrorable([{ kind: 'JSON', op: 'LT', value: '1' }], 'AND')).toBe(false)
  })

  it('satırdan form: eski sunucu (rules yok) JSON alanından türetir; sığmayan liste kural kipini açar', () => {
    expect(rulesFormFrom({ json_path: '$.s', json_expected: 'UP' })).toMatchObject({ rulesMode: false, ruleLogic: 'AND' })
    expect(rulesFormFrom({ json_path: '$.s', json_expected: 'UP' }).rules[0]).toMatchObject({ kind: 'JSON', path: '$.s', op: 'EQ', value: 'UP' })
    const f = rulesFormFrom({ rules: [{ kind: 'HEADER', name: 'X-Cache', op: 'EXISTS' }], rule_logic: 'OR' })
    expect(f).toMatchObject({ rulesMode: true, ruleLogic: 'OR' })
  })

  it('yük: basit kip değişmez; kural kipi yalnız değişince rules + ruleLogic, eski iki alan gitmez; basite dönüş listeyi siler', () => {
    // basit kip — eskisinin aynısı
    expect(httpAdvancedPayload({ ...ADV_EMPTY, jsonPath: ' $.a ' }, ADV_EMPTY)).toEqual({ jsonPath: '$.a' })
    // yeni kayıt kural kipinde
    const form = { ...ADV_EMPTY, rulesMode: true, ruleLogic: 'OR', jsonPath: '$.ignored',
      rules: [{ ...emptyRule('HEADER'), name: ' X-Cache ', op: 'EQ', value: 'HIT' }, { ...emptyRule('SIZE'), max: '2048' }] }
    expect(httpAdvancedPayload(form, ADV_EMPTY)).toEqual({ ruleLogic: 'OR',
      rules: [{ kind: 'HEADER', name: 'X-Cache', op: 'EQ', value: 'HIT' }, { kind: 'SIZE', max: 2048 }] })
    // kayıtlı liste değişmediyse anahtar yok
    const row = { rules: [{ kind: 'HEADER', name: 'X-Cache', op: 'EQ', value: 'HIT' }], rule_logic: 'AND' }
    const base = advFormFrom(row)
    expect(httpAdvancedPayload(base, base)).toEqual({})
    // basite dönüldü (kayıtta liste vardı) → basit alanın kural karşılığı
    expect(rulesPayload({ ...base, rulesMode: false, jsonPath: '$.s', jsonExpected: '' }, base))
      .toEqual({ rules: [{ kind: 'JSON', path: '$.s', op: 'EXISTS' }], ruleLogic: 'AND', dropLegacy: true })
    // test yükü kural kipinde listeyi taşır, eski JSON alanını taşımaz
    expect(httpAdvancedTestPayload(form, { method: 'GET' })).toMatchObject({ ruleLogic: 'OR' })
    expect(httpAdvancedTestPayload(form, { method: 'GET' })).not.toHaveProperty('jsonPath')
  })

  it('inceleme M1: satırda okunamayan saklı kural varsa değişmeyen form da listeyi yeniden yazar (kural ve basit kip)', () => {
    // kural kipi: görünen liste değişmedi ama saklı listede okunamayan kural var → rules gönderilir
    const row = { rules: [{ kind: 'HEADER', name: 'X-Cache', op: 'EQ', value: 'HIT' }, { kind: 'SIZE', max: 50 }], rule_logic: 'AND', rules_invalid: 1 }
    const base = advFormFrom(row)
    expect(base.rulesInvalid).toBe(1)
    expect(httpAdvancedPayload(base, base)).toEqual({ ruleLogic: 'AND',
      rules: [{ kind: 'HEADER', name: 'X-Cache', op: 'EQ', value: 'HIT' }, { kind: 'SIZE', max: 50 }] })
    // tüm metin bozuk → ekran eski JSON alanına / boşa düşer (basit kip) — yine liste yeniden yazılır
    const broken = advFormFrom({ rules: [], json_path: null, rule_logic: 'AND', rules_invalid: 1 })
    expect(broken.rulesMode).toBe(false)
    expect(rulesPayload(broken, broken)).toEqual({ rules: [], ruleLogic: 'AND', dropLegacy: true })
    // alan yoksa (eski sunucu) bugünkü davranış
    const legacy = advFormFrom({ rules: [{ kind: 'HEADER', name: 'X-Cache', op: 'EQ', value: 'HIT' }], rule_logic: 'AND' })
    expect(legacy.rulesInvalid).toBe(0)
    expect(httpAdvancedPayload(legacy, legacy)).toEqual({})
  })

  it('inceleme M1: okunamayan saklı kural bandı her iki kipte görünür', () => {
    const set = vi.fn()
    const fe = { fieldProps: () => ({}), clear: () => {} }
    const { rerender } = render(<HttpApiRulesEditor form={{ ...ADV_EMPTY, rulesInvalid: 2 }} set={set} fe={fe} />)
    expect(document.querySelector('[data-slot="http-rules-invalid"]')).toHaveAttribute('data-count', '2')
    rerender(<HttpApiRulesEditor form={{ ...ADV_EMPTY, rulesMode: true, rules: [emptyRule('SIZE')], rulesInvalid: 1 }} set={set} fe={fe} />)
    expect(document.querySelector('[data-slot="http-rules-invalid"]')).not.toBeNull()
    rerender(<HttpApiRulesEditor form={{ ...ADV_EMPTY }} set={set} fe={fe} />)
    expect(document.querySelector('[data-slot="http-rules-invalid"]')).toBeNull()
  })

  it('doğrulama anahtarları sunucununkiyle aynı (rules[N].alan); HEAD + gövde kuralı → rules', () => {
    const errs = validateRules([
      { ...emptyRule('JSON'), path: '', op: 'EQ', value: '' },
      { ...emptyRule('JSON'), path: '$.a', op: 'LT', value: 'hızlı' },
      { ...emptyRule('HEADER'), name: 'X Bad' },
      { ...emptyRule('FINAL_URL'), value: 'ftp://x' },
      { ...emptyRule('SIZE'), min: '500', max: '10' },
      { ...emptyRule('SIZE') },
    ], { method: 'GET' })
    expect(Object.keys(errs).sort()).toEqual(['rules[0].path', 'rules[0].value', 'rules[1].value', 'rules[2].name',
      'rules[3].value', 'rules[4].max', 'rules[5].min'].sort())
    expect(validateRules([{ ...emptyRule('SIZE'), max: '10' }], { method: 'HEAD' })).toHaveProperty('rules')
    expect(validateRules([{ ...emptyRule('HEADER'), name: 'X-Cache' }], { method: 'HEAD' })).toEqual({})
    expect(finalUrlOk('/panel')).toBe(true)
    expect(finalUrlOk('//evil.example.com')).toBe(false)
    expect(finalUrlOk('https://a.example.com/x')).toBe(true)
  })
})

const advTrigger = () => screen.getByRole('button', { name: /gelişmiş istek|advanced request/i })
const saveBtn = () => screen.getByRole('button', { name: /^save$|^kaydet$/i })

async function openNew() {
  render(<HttpMonitorPage systemRole="USER" teamId={5} teamName="SY-A" />)
  await waitFor(() => expect(api.monitoring.getHttpMonitors).toHaveBeenCalled())
  fireEvent.click(screen.getByRole('button', { name: /new monitor|yeni monitör|yeni izleme/i }))
  fireEvent.change(screen.getByPlaceholderText('https://example.com'), { target: { value: 'https://api.example.com/health' } })
  await fillGroupAndTags()
  fireEvent.click(advTrigger())
}

describe('HTTP API kuralları — form', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    api.monitoring.getHttpMonitors.mockResolvedValue({ success: true, data: [] })
    api.monitoring.getCheckHistory.mockResolvedValue({ success: true, data: {
      items: [], counts: { total: 0, fail: 0 }, buckets: [], alerts: [],
      range: { from: '2026-01-01T00:00:00', to: '2026-01-02T00:00:00' }, total: 0, page: 0, size: 50 } })
    api.admin.getTeams.mockResolvedValue({ success: true, data: [{ id: 5, name: 'SY-A' }] })
    api.monitoring.createHttpMonitor.mockResolvedValue({ success: true, data: {} })
  })

  it('kural listesine geçiş basit JSON alanını ilk kural yapar; başlık kuralı eklenir; yük kural listesini taşır', async () => {
    await openNew()
    fireEvent.change(screen.getByRole('textbox', { name: /json yolu|json path/i }), { target: { value: '$.status' } })
    fireEvent.change(screen.getByRole('textbox', { name: /beklenen değer|expected value/i }), { target: { value: 'UP' } })
    fireEvent.click(document.querySelector('[data-slot="http-rules-switch"]'))
    expect(document.querySelector('[data-slot="http-rules"]')).toHaveAttribute('data-mode', 'rules')
    expect(document.querySelectorAll('[data-slot="http-rule"]')).toHaveLength(1)
    fireEvent.click(document.querySelector('[data-slot="http-rules-add"]'))
    const rules = document.querySelectorAll('[data-slot="http-rule"]')
    expect(rules).toHaveLength(2)
    expect(rules[1]).toHaveAttribute('data-kind', 'HEADER')
    fireEvent.change(within(rules[1]).getByRole('textbox', { name: /başlık adı|header name/i }), { target: { value: 'X-Cache' } })
    fireEvent.click(saveBtn())
    await waitFor(() => expect(api.monitoring.createHttpMonitor).toHaveBeenCalled())
    const p = api.monitoring.createHttpMonitor.mock.calls[0][0]
    expect(p.rules).toEqual([{ kind: 'JSON', path: '$.status', op: 'EQ', value: 'UP' }, { kind: 'HEADER', name: 'X-Cache', op: 'EXISTS' }])
    expect(p.ruleLogic).toBe('AND')
    expect(p).not.toHaveProperty('jsonPath')
  })

  it('istemci hatası kuralın altında; sunucunun rules[N].value hatası da aynı alana düşer', async () => {
    await openNew()
    fireEvent.click(document.querySelector('[data-slot="http-rules-switch"]'))
    fireEvent.click(saveBtn())
    await waitFor(() => expect(document.querySelector('[data-field="rules[0].path"]')).toHaveAttribute('data-invalid'))
    expect(api.monitoring.createHttpMonitor).not.toHaveBeenCalled()
    const rule = document.querySelector('[data-slot="http-rule"]')
    fireEvent.change(within(rule).getByRole('textbox', { name: /json yolu|json path/i }), { target: { value: '$.v' } })
    fireEvent.change(within(rule).getByRole('combobox', { name: /koşul|condition/i }), { target: { value: 'REGEX' } })
    fireEvent.change(within(rule).getByRole('textbox', { name: /^değer$|^value$/i }), { target: { value: 'a*' } })
    api.monitoring.createHttpMonitor.mockResolvedValueOnce({ success: false, code: 'VALIDATION_FAILED',
      field: 'rules[0].value', error: 'Düzenli ifade boş metinle eşleşemez.' })
    fireEvent.click(saveBtn())
    await waitFor(() => expect(within(document.querySelector('[data-field="rules[0].value"]'))
      .getByText(/boş metinle eşleşemez/)).toBeInTheDocument())
  })

  it('tek JSON "var" kuralına inen liste basit görünüme döner; sığmayan liste dönemez', async () => {
    await openNew()
    fireEvent.click(document.querySelector('[data-slot="http-rules-switch"]'))
    const rule = document.querySelector('[data-slot="http-rule"]')
    fireEvent.change(within(rule).getByRole('textbox', { name: /json yolu|json path/i }), { target: { value: '$.ok' } })
    fireEvent.change(within(rule).getByRole('combobox', { name: /koşul|condition/i }), { target: { value: 'NE' } })
    expect(document.querySelector('[data-slot="http-rules-simple"]')).toBeDisabled()
    fireEvent.change(within(rule).getByRole('combobox', { name: /koşul|condition/i }), { target: { value: 'EXISTS' } })
    fireEvent.click(document.querySelector('[data-slot="http-rules-simple"]'))
    expect(document.querySelector('[data-slot="http-rules"]')).toHaveAttribute('data-mode', 'simple')
    expect(screen.getByRole('textbox', { name: /json yolu|json path/i })).toHaveValue('$.ok')
  })
})
