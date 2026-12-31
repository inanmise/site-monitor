import { describe, it, expect, vi, beforeEach } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { render, fireEvent, waitFor } from './test-utils.jsx'
import { LANG_STORAGE_KEY } from '../i18n/dateLocale.js'

// V-C (2026-12-31): zaman yer tutucuları — düzenleyicide adlar + "nasıl çalışır" balonu, deneme sonucunda
// "Sorgu penceresi" satırları (okunuş sırası, bilinmeyen ad sona, boş değer yok), sunucu ad listesiyle eşitlik.
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({ api: withApiFallback({ monitoring: { dbQuerySqlCheck: vi.fn() } }) }))
import { api } from '../api/client'
import SqlEditor, { SQL_PLACEHOLDERS } from '../components/dbquery/SqlEditor.jsx'
import DbQueryTestPanel, { queryWindowRows } from '../components/dbquery/DbQueryTestPanel.jsx'
import { GUARD_CODES } from '../components/dbquery/sqlEditorModel.js'

const JAVA = resolve(__dirname, '../../../backend/src/main/java/com/sitemonitor/service/dbquery/DbQueryPlaceholders.java')

beforeEach(() => {
  vi.clearAllMocks()
  try { localStorage.clear(); localStorage.setItem(LANG_STORAGE_KEY, 'tr') } catch { /* yok */ }
  api.monitoring.dbQuerySqlCheck.mockResolvedValue({ success: true, data: { ok: true, violations: [], tables: [] } })
})

describe('zaman yer tutucuları — sözleşme', () => {
  it('düzenleyicideki ad kümesi sunucudaki DbQueryPlaceholders.NAMES ile aynı', () => {
    const src = readFileSync(JAVA, 'utf8')
    const m = src.match(/NAMES\s*=\s*List\.of\(([^)]*)\)/)
    expect(m).not.toBeNull()
    const consts = Object.fromEntries([...src.matchAll(/static final String ([A-Z_]+) = "([a-z_]+)";/g)].map((x) => [x[1], x[2]]))
    const names = m[1].split(',').map((x) => consts[x.trim()])
    expect([...names].sort()).toEqual([...SQL_PLACEHOLDERS].sort())
  })

  it('bilinmeyen yer tutucu güvenlik kodu istemci listesinde', () => {
    expect(GUARD_CODES).toContain('SQL_UNKNOWN_PLACEHOLDER')
  })
})

describe('SqlEditor — yer tutucu ipucu', () => {
  it('beş adı gösterir; balon her adın açıklamasını ve kuralı verir', async () => {
    render(<SqlEditor value="" onChange={() => {}} dbType="POSTGRESQL" />)
    const box = document.querySelector('[data-slot="dbq-sql-placeholders"]')
    expect(box).not.toBeNull()
    const chips = [...box.querySelectorAll('code[data-ph]')].map((c) => c.getAttribute('data-ph'))
    expect(chips).toEqual(SQL_PLACEHOLDERS)
    for (const c of box.querySelectorAll('code[data-ph]')) expect(c.textContent).toBe(`:${c.getAttribute('data-ph')}`)
    const trigger = [...box.querySelectorAll('button')].find((b) => /nasıl/i.test(b.textContent))
    expect(trigger).toBeTruthy()
    fireEvent.click(trigger)
    await waitFor(() => expect(document.querySelector('[data-slot="dbq-sql-placeholders-help"]')).not.toBeNull())
    const help = document.querySelector('[data-slot="dbq-sql-placeholders-help"]')
    expect(help.children.length).toBe(SQL_PLACEHOLDERS.length + 1)
    expect(help.textContent).not.toMatch(/dbq\.sql\.ph/)
  })
})

describe('queryWindowRows', () => {
  it('okunuş sırası, bilinmeyen ad sona, boş / metin olmayan değer atlanır', () => {
    expect(queryWindowRows({ now: 'b', zzz: 'x', last_run: 'a', today_start: '', window_start: 5 }))
      .toEqual([['last_run', 'a'], ['now', 'b'], ['zzz', 'x']])
  })
  it('alan yok / dizi / null → satır yok', () => {
    expect(queryWindowRows(undefined)).toEqual([])
    expect(queryWindowRows(null)).toEqual([])
    expect(queryWindowRows(['a'])).toEqual([])
    expect(queryWindowRows({})).toEqual([])
  })
})

describe('DbQueryTestPanel — sorgu penceresi', () => {
  it('sunucu query_window gönderdiyse satırlar sırayla çizilir', () => {
    render(<DbQueryTestPanel result={{ status: 'OK', duration_ms: 12, row_count: 1, columns: [],
      query_window: { now: '2026-12-31 09:00:00', last_run: '2026-12-31 08:50:00' } }} />)
    const box = document.querySelector('[data-slot="dbq-test-window"]')
    expect(box).not.toBeNull()
    expect(box.textContent).toContain('Sorgu penceresi')
    const keys = [...box.querySelectorAll('[data-key]')].map((r) => r.getAttribute('data-key'))
    expect(keys).toEqual(['last_run', 'now'])
    expect(box.textContent).toContain(':last_run = 2026-12-31 08:50:00')
  })
  it('yer tutucusuz sorguda (alan yok) pencere çizilmez', () => {
    render(<DbQueryTestPanel result={{ status: 'OK', duration_ms: 12, row_count: 1, columns: [] }} />)
    expect(document.querySelector('[data-slot="dbq-test-window"]')).toBeNull()
  })
})
