import { describe, expect, it } from 'vitest'
import { javaStringTable, readJavaMain, readJavaTest } from './helpers/javaTable.js'
import {
  TLS_FILTERS, TLS_VERSIONS, isUnknown, legacyOn, legacyQuickState, matchesTlsFilter, noTls13, normalizeVersion,
  onVersionsText, segmentTone, stripAria, summaryKey, tls13Only, tlsFilterOptions, tlsVersionsOfRow, tlsVersionsRank, versionNoteKey,
} from '../components/tlsversions/tlsVersionsModel.js'

// Ortak doğruluk tablosu: Java `TlsVersionsViewTest.TABLE` (sunucu süzgeci / facet / sıralama aynı kuralla)
const SRC = readJavaTest('service/tlsgrade/TlsVersionsViewTest.java')
const TABLE = javaStringTable(SRC, 'TABLE')

function rowOf(r) {
  const c = { domain: 'x.example.com' }
  if (r[0] === 'manual') c.cert_source = 'MANUAL'
  if (r[0] !== 'absent' && r[1]) {
    const m = {}
    TLS_VERSIONS.forEach((v, i) => { if (r[2 + i]) m[v] = r[2 + i] })
    m.status = r[1]
    c.tls_versions = m
  }
  return c
}

const t = (k, ...a) => (a.length ? `${k}(${a.join('|')})` : k)

describe('tlsVersionsModel — Java ile ortak doğruluk tablosu', () => {
  it('tablo okunur ve dolu', () => {
    expect(TABLE.length).toBeGreaterThanOrEqual(10)
    expect(TABLE.every((r) => r.length === 11)).toBe(true)
  })

  it.each(TABLE.map((r) => [r.join(','), r]))('%s', (_label, r) => {
    const c = rowOf(r)
    expect(legacyOn(c)).toBe(r[6] === '1')
    expect(noTls13(c)).toBe(r[7] === '1')
    expect(tls13Only(c)).toBe(r[8] === '1')
    expect(isUnknown(c)).toBe(r[9] === '1')
    expect(tlsVersionsRank(c)).toBe(Number(r[10]))
    expect(matchesTlsFilter(c, 'legacy_on')).toBe(r[6] === '1')
    expect(matchesTlsFilter(c, 'unknown')).toBe(r[9] === '1')
  })

  it('süzgeç değerleri Java FILTERS ile aynı sırada', () => {
    const java = readJavaMain('service/tlsgrade/TlsVersionsView.java')
    const m = java.match(/FILTERS = List\.of\(([^)]*)\)/)
    expect(m).toBeTruthy()
    const values = [...m[1].matchAll(/"([^"]+)"/g)].map((x) => x[1])
    expect(values).toEqual(TLS_FILTERS)
    const v = java.match(/VERSIONS = List\.of\(([^)]*)\)/)
    expect([...v[1].matchAll(/"([^"]+)"/g)].map((x) => x[1])).toEqual(TLS_VERSIONS)
  })

  it('boş / tanınmayan süzgeç değeri = süzgeç yok; büyük harf tolere edilir', () => {
    const manual = rowOf(TABLE[12])
    expect(matchesTlsFilter(manual, '')).toBe(true)
    expect(matchesTlsFilter(manual, null)).toBe(true)
    expect(matchesTlsFilter(manual, 'bogus')).toBe(true)
    expect(matchesTlsFilter(rowOf(TABLE[1]), '  LEGACY_ON ')).toBe(true)
  })
})

describe('tlsVersionsOfRow — şerit görünümü', () => {
  it('elle yüklenen, alanı olmayan ya da eski sunucu satırı → null (hiçbir şey çizilmez, "kapalı" değil)', () => {
    expect(tlsVersionsOfRow(null)).toBeNull()
    expect(tlsVersionsOfRow({ domain: 'a' })).toBeNull()
    expect(tlsVersionsOfRow({ domain: 'a', cert_source: 'MANUAL', tls_versions: { '1.3': 'on', status: 'OK' } })).toBeNull()
    expect(tlsVersionsOfRow({ domain: 'a', tls_versions: [] })).toBeNull()
  })

  it('ölçülmemiş profil → pending (tek nötr segment)', () => {
    const v = tlsVersionsOfRow({ domain: 'a', tls_versions: { status: 'PENDING' }, tls_negotiated: '1.2' })
    expect(v.mode).toBe('pending')
    expect(v.negotiated).toBe('1.2')
  })

  it('başarısız / engellenen ölçüm, hiçbir sürüm bilinmiyorsa tek nötr segment', () => {
    const all = { '1.0': 'unknown', '1.1': 'unknown', '1.2': 'unknown', '1.3': 'unknown' }
    expect(tlsVersionsOfRow({ tls_versions: { ...all, status: 'FAILED' } }).mode).toBe('failed')
    expect(tlsVersionsOfRow({ tls_versions: { ...all, status: 'BLOCKED' } }).mode).toBe('blocked')
    // Kısmi ölçüm dört segment çizer
    expect(tlsVersionsOfRow({ tls_versions: { ...all, '1.2': 'on', status: 'PARTIAL' } }).mode).toBe('measured')
  })

  it('ölçülmüş satır: tonlar, anlaşılan sürüm işareti, ek bilgiler', () => {
    const v = tlsVersionsOfRow({
      domain: 'a',
      tls_versions: { '1.0': 'on', '1.1': 'off', '1.2': 'on', '1.3': 'unknown', status: 'OK', ocsp: 'on', weak_cipher: 'on',
        weak_cipher_suite: 'TLS_RSA_WITH_3DES_EDE_CBC_SHA', preferred_cipher: 'TLS_AES_128_GCM_SHA256', probed_at: '2026-12-20T08:00:00', via: 'proxy' },
      tls_negotiated: '1.2', tls_negotiated_cipher: 'TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256',
    })
    expect(v.mode).toBe('measured')
    expect(v.versions.map((x) => x.tone)).toEqual(['legacyOn', 'off', 'modernOn', 'unknown'])
    expect(v.versions.find((x) => x.negotiated).version).toBe('1.2')
    expect(v.cipher).toBe('TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256')
    expect(v.ocsp).toBe('on')
    expect(v.weak).toBe('on')
    expect(v.weakSuite).toBe('TLS_RSA_WITH_3DES_EDE_CBC_SHA')
    expect(v.via).toBe('proxy')
    expect(v.legacyOn).toBe(true)
  })

  it('anlaşılan sürüm yoksa takım adı da gösterilmez; zayıf takım kapalıysa takım adı yok', () => {
    const v = tlsVersionsOfRow({ tls_versions: { '1.3': 'on', status: 'OK', weak_cipher: 'off', weak_cipher_suite: 'X' },
      tls_negotiated_cipher: 'Y' })
    expect(v.negotiated).toBeNull()
    expect(v.cipher).toBeNull()
    expect(v.weakSuite).toBeNull()
    expect(v.ocsp).toBe('unknown')
  })
})

describe('yardımcılar', () => {
  it('özet cümlesi: eski açık > 1.3 kapalı > bazı sürümler bilinmiyor > iyi; ölçülmemişte yok', () => {
    const v = (m) => tlsVersionsOfRow({ domain: 'x', tls_versions: { status: 'OK', ...m } })
    expect(summaryKey(v({ '1.0': 'on', '1.1': 'off', '1.2': 'on', '1.3': 'off' }))).toBe('tlsv.summary.legacy')
    expect(summaryKey(v({ '1.0': 'off', '1.1': 'off', '1.2': 'on', '1.3': 'off' }))).toBe('tlsv.summary.no13')
    expect(summaryKey(v({ '1.0': 'off', '1.1': 'unknown', '1.2': 'on', '1.3': 'on' }))).toBe('tlsv.summary.partial')
    expect(summaryKey(v({ '1.0': 'off', '1.1': 'off', '1.2': 'on', '1.3': 'on' }))).toBe('tlsv.summary.good')
    expect(summaryKey(v({ '1.0': 'off', '1.1': 'off', '1.2': 'off', '1.3': 'on' }))).toBe('tlsv.summary.good')
    expect(summaryKey(tlsVersionsOfRow({ domain: 'x', tls_versions: { status: 'PENDING' } }))).toBeNull()
    expect(summaryKey(null)).toBeNull()
  })

  it('segment tonu: bilinmiyor asla "modernOn" değil', () => {
    expect(segmentTone('1.3', 'on')).toBe('modernOn')
    expect(segmentTone('1.0', 'on')).toBe('legacyOn')
    expect(segmentTone('1.3', 'off')).toBe('off')
    expect(segmentTone('1.3', 'unknown')).toBe('unknown')
    expect(segmentTone('1.3', undefined)).toBe('unknown')
  })

  it('sürüm notları', () => {
    expect(versionNoteKey('1.0', 'on')).toBe('tlsv.note.legacyOn')
    expect(versionNoteKey('1.1', 'off')).toBeNull()
    expect(versionNoteKey('1.3', 'on')).toBe('tlsv.note.recommended')
    expect(versionNoteKey('1.3', 'off')).toBe('tlsv.note.enable13')
    expect(versionNoteKey('1.3', 'unknown')).toBeNull()
  })

  it('normalizeVersion', () => {
    expect(normalizeVersion('TLSv1')).toBe('1.0')
    expect(normalizeVersion('TLSv1.3')).toBe('1.3')
    expect(normalizeVersion('1.2')).toBe('1.2')
    expect(normalizeVersion('SSLv3')).toBeNull()
    expect(normalizeVersion(null)).toBeNull()
  })

  it('erişilebilir ad durumu SÖZCÜKLE söyler ve anlaşılan sürümü işaretler', () => {
    const v = tlsVersionsOfRow({ tls_versions: { '1.0': 'off', '1.1': 'off', '1.2': 'on', '1.3': 'on', status: 'OK' }, tls_negotiated: '1.2' })
    const a = stripAria(t, 'a.example.com', v)
    expect(a).toContain('TLS 1.0 tlsv.state.off')
    expect(a).toContain('TLS 1.2 tlsv.state.on (tlsv.negotiatedShort)')
    expect(stripAria(t, 'a', tlsVersionsOfRow({ tls_versions: { status: 'PENDING' } }))).toBe('tlsv.aria.mode(a|tlsv.mode.pending)')
    expect(stripAria(t, 'a', null)).toBe('')
  })

  it('süzgeç seçenekleri facet sayılarıyla', () => {
    const o = tlsFilterOptions(t, { tls_versions: { legacy_on: 3, no_tls13: 0 } })
    expect(o.map((x) => x.value)).toEqual(TLS_FILTERS)
    expect(o[0].label).toBe('tlsv.filter.legacy_on (3)')
    expect(o[1].label).toBe('tlsv.filter.no_tls13 (0)')
    expect(o[2].label).toBe('tlsv.filter.tls13_only')
  })

  it('tablo metni: açık sürümler; ölçülmemiş / elle → durum ya da boş', () => {
    expect(onVersionsText({ tls_versions: { '1.0': 'off', '1.1': 'off', '1.2': 'on', '1.3': 'on', status: 'OK' } })).toBe('1.2, 1.3')
    expect(onVersionsText({ tls_versions: { status: 'PENDING' } })).toBe('pending')
    expect(onVersionsText({ cert_source: 'MANUAL', tls_versions: { status: 'OK' } })).toBe('')
  })

  it('pano kısayolu sayısı: elle yüklenen sayılmaz, bilinmeyen ayrı', () => {
    const rows = TABLE.map(rowOf)
    const s = legacyQuickState(rows)
    expect(s.count).toBe(TABLE.filter((r) => r[6] === '1').length)
    // alanı hiç olmayan satır (eski sunucu / okunamadı) "ölçülmedi" sayılmaz
    const hasMap = (r) => r[0] !== 'manual' && r[0] !== 'absent' && !!r[1]
    expect(s.unknown).toBe(TABLE.filter((r) => hasMap(r) && r[9] === '1').length)
    expect(s.known).toBe(TABLE.filter((r) => hasMap(r) && r[9] !== '1').length)
    expect(legacyQuickState([{ domain: 'a' }, { domain: 'b', tls_versions: null }])).toEqual({ count: 0, unknown: 0, known: 0 })
    expect(legacyQuickState(null)).toEqual({ count: 0, unknown: 0, known: 0 })
  })
})
