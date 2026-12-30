import { describe, it, expect } from 'vitest'
import { javaStringTable, readJavaMain, readJavaTest } from './helpers/javaTable.js'
import {
  ERROR_CODES, KINDS, MAX_HOSTS, MAX_INPUT_CHARS, MAX_LINES, MAX_LINE_CHARS, parseHostList, parseLine,
} from '../components/pqc/bulk/pqcHostListModel.js'
import {
  CHAIN_VALUES, END_REASONS, KEX_VALUES, SCAN_STATUSES, WATCH_STATUSES, addOutcome, canAddToInventory, chainKey,
  countLevels, exportRows, filterSort, historyStrip, inventoryBody, isUnsupported, kexKey, mergeResults, normalizeView,
  progressPct, splitResults, toCsv, watchSummary, whyKey,
} from '../components/pqc/bulk/pqcBulkModel.js'

/**
 * Kuantum geçişi paket B — saf modeller. Satır ayrıştırıcısı Java `PqcHostListTest.TABLE` ile AYNI tabloyu koşar;
 * sınırlar ve kod listeleri Java kaynaklarından okunur (iki taraf ayrışamaz).
 */
const JAVA_TEST = readJavaTest('service/crypto/PqcHostListTest.java')
const HOST_LIST = readJavaMain('service/crypto/PqcHostList.java')
const BULK = readJavaMain('service/crypto/PqcBulkScanService.java')
const WATCH = readJavaMain('service/crypto/PqcWatchService.java')

function javaInt(src, name) {
  const m = src.match(new RegExp(`static final int ${name}\\s*=\\s*([0-9_]+)`))
  if (!m) throw new Error(`${name} yok`)
  return Number(m[1].replace(/_/g, ''))
}
function javaList(src, name) {
  const m = src.match(new RegExp(`${name}\\s*=\\s*List\\.of\\(([^)]*)\\)`))
  if (!m) throw new Error(`${name} yok`)
  return [...m[1].matchAll(/"([^"]+)"|([A-Z_]+)/g)].map((x) => x[1] || x[2])
}

describe('pqcHostListModel — Java ikiziyle aynı', () => {
  it('sınırlar Java sabitleriyle aynı', () => {
    expect(MAX_HOSTS).toBe(javaInt(HOST_LIST, 'MAX_HOSTS'))
    expect(MAX_INPUT_CHARS).toBe(javaInt(HOST_LIST, 'MAX_INPUT_CHARS'))
    expect(MAX_LINES).toBe(javaInt(HOST_LIST, 'MAX_LINES'))
    expect(MAX_LINE_CHARS).toBe(javaInt(HOST_LIST, 'MAX_LINE_CHARS'))
  })

  it('hata kodu listesi Java ile aynı', () => {
    for (const c of ERROR_CODES) expect(HOST_LIST).toContain(`"${c}"`)
    expect(ERROR_CODES).toHaveLength(6)
  })

  it('TABLE satırları aynı sonucu verir', () => {
    const rows = javaStringTable(JAVA_TEST, 'TABLE')
    expect(rows.length).toBeGreaterThan(30)
    for (const [input, host, port, error] of rows) {
      const one = parseLine(input)
      expect({ input, host: one.host, port: one.host == null ? null : String(one.port), error: one.error })
        .toEqual({ input, host, port, error })
    }
  })

  it('KIND_TABLE satırları (paket K-B) aynı sonucu verir', () => {
    const rows = javaStringTable(JAVA_TEST, 'KIND_TABLE')
    expect(rows.length).toBeGreaterThan(15)
    for (const [input, host, port, kind, error] of rows) {
      const one = parseLine(input)
      expect({ input, host: one.host, port: one.host == null ? null : String(one.port), kind: one.kind, error: one.error })
        .toEqual({ input, host, port, kind, error })
    }
    expect(KINDS).toEqual(javaList(HOST_LIST, 'KINDS').map((c) => ({ KIND_TLS: 'tls', KIND_SSH: 'ssh', KIND_MAIL: 'mail' })[c] || c))
  })

  it('tür anahtarları çakışmaz (paket K-B)', () => {
    const p = parseHostList('example.com:22\nssh://example.com\nhttps://example.com:22\nmx:example.com\nexample.com:25\nMX:EXAMPLE.com\n')
    expect(p.entries.map((e) => e.kind)).toEqual(['ssh', 'tls', 'mail', 'tls'])
    expect(p.duplicates).toBe(2)
  })

  it('liste: yinelenen sayılır, sınır üstü LIMIT, boş metin boş', () => {
    expect(parseHostList('')).toEqual({ entries: [], errors: [], duplicates: 0, linesTruncated: false })
    const p = parseHostList('a.example.com\nA.example.com:443\nhost,port\nb.example.com:8443\n')
    expect(p.entries.map((e) => `${e.host}:${e.port}`)).toEqual(['a.example.com:443', 'b.example.com:8443'])
    expect(p.duplicates).toBe(1)
    expect(p.errors).toEqual([{ line: 3, text: 'host,port', code: 'INVALID_HOST' }])
    const many = Array.from({ length: MAX_HOSTS + 3 }, (_, i) => `h${i}.example.com`).join('\n')
    const q = parseHostList(many)
    expect(q.entries).toHaveLength(MAX_HOSTS)
    expect(q.errors.filter((e) => e.code === 'LIMIT')).toHaveLength(3)
  })

  it('2000 satırdan sonrası okunmaz ve söylenir', () => {
    const text = Array.from({ length: MAX_LINES + 5 }, () => '# yorum').join('\n')
    expect(parseHostList(text).linesTruncated).toBe(true)
  })
})

describe('pqcBulkModel', () => {
  it('kod listeleri Java ile aynı', () => {
    expect(END_REASONS).toEqual(javaList(BULK, 'END_REASONS'))
    expect(WATCH_STATUSES).toEqual(javaList(WATCH, 'STATUSES'))
    for (const s of SCAN_STATUSES) expect(BULK).toContain(`"${s}"`)
    for (const k of KEX_VALUES) expect(readJavaMain('service/crypto/PqKeyExchangeProbe.java')).toContain(k)
    for (const c of CHAIN_VALUES) expect(readJavaMain('service/crypto/ChromeP256CaRule.java')).toContain(`"${c}"`)
  })

  it('bilinmeyen değer çiğ anahtar üretmez', () => {
    expect(kexKey('WHAT')).toBe('pqb.kex.UNKNOWN')
    expect(chainKey(null)).toBe('pqb.chain.UNKNOWN')
    expect(whyKey('x')).toBe('pqb.why.unknown')
    expect(normalizeView('evil')).toBe('overview')
    expect(normalizeView('watch')).toBe('watch')
  })

  const rows = [
    { i: 0, host: 'b.example.com', port: 443, status: 'ok', level: 'READY', days_remaining: 90 },
    { i: 1, host: 'a.example.com', port: 8443, status: 'ok', level: 'CRITICAL', days_remaining: 10 },
    { i: 2, host: 'c.example.com', port: 443, status: 'timeout', level: 'UNKNOWN' },
    { i: 3, host: 'd.example.com', port: 443, status: 'ok', level: 'BOGUS' },
  ]

  it('seviye sayıları: bilinmeyen seviye UNKNOWN, sıfırlar dâhil', () => {
    const c = countLevels(rows)
    expect(c).toEqual({ CRITICAL: 1, RISK: 0, PARTIAL: 0, READY: 1, UNKNOWN: 2, NOT_APPLICABLE: 0 })
  })

  it('paket K-B: SSH / e-posta satırı seviyeye sayılmaz, TLS dışa aktarımına girmez; ayırma sırayı korur', () => {
    const proto = [{ i: 4, kind: 'ssh', host: 'git.example.com', port: 22, status: 'ok', ssh_verdict: 'CLASSIC_ONLY' },
      { i: 5, kind: 'mail', host: 'example.com', port: 25, status: 'timeout', mail_verdict: 'UNKNOWN' }]
    expect(countLevels([...rows, ...proto])).toEqual(countLevels(rows))
    const split = splitResults([rows[0], proto[0], rows[1], proto[1]])
    expect(split.tls.map((r) => r.i)).toEqual([0, 1])
    expect(split.proto.map((r) => r.i)).toEqual([4, 5])
    const t = (k) => k
    expect(exportRows([...rows, ...proto], t)).toHaveLength(rows.length + 1)
    // Türkçe büyük harf araması ("I") düz küçük harfli adı bulur
    expect(filterSort([{ i: 9, host: 'mail.example.com', port: 443, status: 'ok', level: 'READY' }], { q: 'MAIL' })
      .map((r) => r.i)).toEqual([9])
  })

  it('süz + sırala: en kötü önce, hazır bilinmeyenden sonra; ad / gün sıralaması', () => {
    expect(filterSort(rows).map((r) => r.i)).toEqual([1, 2, 3, 0])
    expect(filterSort(rows, { sort: 'host' }).map((r) => r.i)).toEqual([1, 0, 2, 3])
    expect(filterSort(rows, { sort: 'days' }).map((r) => r.i)).toEqual([1, 0, 2, 3])
    expect(filterSort(rows, { level: 'UNKNOWN' }).map((r) => r.i)).toEqual([2, 3])
    expect(filterSort(rows, { q: 'A.EXAMPLE' }).map((r) => r.i)).toEqual([1])
    expect(filterSort(rows, { q: ':8443' }).map((r) => r.i)).toEqual([1])
  })

  it('ilerleme: toplam bilinmiyorsa null, taşmaz', () => {
    expect(progressPct({ total: 0, done: 0 })).toBeNull()
    expect(progressPct({ total: 4, done: 1 })).toBe(25)
    expect(progressPct({ total: 4, done: 9 })).toBe(100)
  })

  it('sonuç birleştirme kimliğe göre tekil', () => {
    expect(mergeResults([{ i: 1, a: 1 }], [{ i: 1, a: 2 }, { i: 2 }])).toEqual([{ i: 1, a: 2 }, { i: 2 }])
  })

  it('eski pod: 405 ya da kodsuz 404 desteklenmiyor; PQC_NOT_FOUND değil', () => {
    expect(isUnsupported({ status: 405 })).toBe(true)
    expect(isUnsupported({ status: 404, code: 'NOT_FOUND' })).toBe(true)
    expect(isUnsupported({ status: 404, code: 'PQC_NOT_FOUND' })).toBe(false)
    expect(isUnsupported({ status: 500 })).toBe(false)
  })

  it('dışa aktarım: başlık + çevrilmiş hücreler, CSV formül koruması', () => {
    const t = (k) => k
    const out = exportRows(rows, t)
    expect(out[0]).toHaveLength(15)
    expect(out[0][14]).toBe('pqb.x.deep')
    expect(out).toHaveLength(5)
    expect(out[1][0]).toBe('a.example.com')
    expect(out[1][2]).toBe('pqc.level.CRITICAL')
    const csv = toCsv([['=cmd', 'a,b', 'x']])
    expect(csv.startsWith('﻿')).toBe(true)
    expect(csv).toContain("'=cmd")
    expect(csv).toContain('"a,b"')
    // Sayı hücresi koruma almaz (eksi gün kalanı sayı kalır); aynı değer METİN olarak gelirse korunur
    const num = toCsv([[-5, '-5', 0]])
    expect(num).toContain('-5,')
    expect(num).toContain(",'-5,")
    expect(num.trim().endsWith(',0')).toBe(true)
  })

  it('envanter gövdesi ve sonuç sınıfları', () => {
    expect(inventoryBody({ host: 'a.example.com', port: 8443 }, { teamId: 3, nocNotify: true }))
      .toEqual({ domain: 'a.example.com', port: 8443, team_id: 3, active: true, use_proxy: false, noc_notify: true })
    expect(addOutcome({ success: true })).toBe('done')
    expect(addOutcome({ success: false, code: 'DOMAIN_EXISTS', status: 409 })).toBe('exists')
    expect(addOutcome({ success: false, status: 403 })).toBe('denied')
    expect(addOutcome({ success: false, status: 400 })).toBe('invalid')
    expect(addOutcome(null)).toBe('unknown')
    expect(addOutcome({ success: false, status: 504 })).toBe('unknown')
    expect(addOutcome({ success: false, status: 500 })).toBe('failed')
    expect(canAddToInventory({ host: 'x.example.com', status: 'ok' })).toBe(true)
    expect(canAddToInventory({ host: 'x.example.com' })).toBe(false)
    expect(canAddToInventory({ host: 'x.example.com', status: 'error' })).toBe(false)
    expect(canAddToInventory({ host: 'x.example.com', status: 'timeout' })).toBe(false)
    expect(canAddToInventory({ host: '' })).toBe(false)
  })

  it('geçmiş şeridi: bugün dâhil N gün, ölçümsüz gün gri (level null), OK olmayan gün seviyesiz', () => {
    const strip = historyStrip([
      { day: '2026-12-10', status: 'OK', level: 'RISK' },
      { day: '2026-12-11', status: 'ERROR', level: 'UNKNOWN' },
    ], '2026-12-11', 3)
    expect(strip).toEqual([
      { day: '2026-12-09', status: null, level: null, verdict: null, kind: null },
      { day: '2026-12-10', status: 'OK', level: 'RISK', verdict: null, kind: null },
      { day: '2026-12-11', status: 'ERROR', level: null, verdict: null, kind: null },
    ])
    // paket K-B: SSH / e-posta günü karar taşır, asla seviye sayılmaz; tanınmayan karar bilinmiyor
    expect(historyStrip([
      { day: '2026-12-10', status: 'OK', level: null, verdict: 'CLASSIC_ONLY', kind: 'ssh' },
      { day: '2026-12-11', status: 'OK', level: 'READY', verdict: 'WEIRD', kind: 'mail' },
    ], '2026-12-11', 2)).toEqual([
      { day: '2026-12-10', status: 'OK', level: null, verdict: 'CLASSIC_ONLY', kind: 'ssh' },
      { day: '2026-12-11', status: 'OK', level: null, verdict: 'UNKNOWN', kind: 'mail' },
    ])
    expect(historyStrip([], 'kötü', 3)).toEqual([])
    // ay sınırı
    expect(historyStrip([], '2026-03-01', 2).map((c) => c.day)).toEqual(['2026-02-28', '2026-03-01'])
  })

  it('özet: yalnız OK ölçüm seviyeye sayılır, kötüleşen ayrı', () => {
    const s = watchSummary([
      { last_status: 'OK', last_level: 'READY' },
      { last_status: 'ERROR', last_level: null },
      { last_status: null },
      { last_status: 'OK', last_level: 'CRITICAL', change: { direction: 'worse' } },
    ])
    expect(s.total).toBe(4)
    expect(s.levels.READY).toBe(1)
    expect(s.levels.CRITICAL).toBe(1)
    expect(s.unmeasured).toBe(2)
    expect(s.worse).toBe(1)
    expect(s.protocol).toBe(0)
  })

  it('özet (paket K-B): SSH / e-posta satırı seviyeye değil karara sayılır; bilinmeyen karar ölçülmemiş', () => {
    const s = watchSummary([
      { kind: 'ssh', last_status: 'OK', last_verdict: 'PQ_HYBRID' },
      { kind: 'mail', last_status: 'OK', last_verdict: 'PARTIAL', last_level: 'READY' },
      { kind: 'ssh', last_status: 'OK', last_verdict: 'UNKNOWN' },
      { kind: 'ssh', last_status: 'ERROR', last_verdict: null },
      { last_status: 'OK', last_level: 'READY' },
    ])
    expect(s.protocol).toBe(4)
    expect(s.verdicts).toEqual({ PQ_HYBRID: 1, PARTIAL: 1, CLASSIC_ONLY: 0, UNKNOWN: 0 })
    expect(s.unmeasured).toBe(2)
    expect(s.levels.READY).toBe(1)
  })
})
