import { describe, expect, it } from 'vitest'
import { javaStringTable, readJavaMain, readJavaTest } from './helpers/javaTable.js'
import {
  TLS_FILTERS, TLS_VERSIONS, badgeView, conflictsOf, isUnknown, isUnreadable, legacyOn, legacyQuickState, matchesTlsFilter, noTls13,
  normalizeVersion, onRangeText, onVersionsText, segmentTone, stripAria, summaryKey, summaryText, tls13Only, tlsFilterOptions,
  tlsVersionsOfRow, tlsVersionsRank, versionNoteKey,
} from '../components/tlsversions/tlsVersionsModel.js'

// Ortak doğruluk tablosu: Java `TlsVersionsViewTest.TABLE` (sunucu süzgeci / facet / sıralama aynı kuralla)
const SRC = readJavaTest('service/tlsgrade/TlsVersionsViewTest.java')
const TABLE = javaStringTable(SRC, 'TABLE')

// Sütunlar: { tür, durum, 1.0, 1.1, 1.2, 1.3, çelişki, legacy_on, no_tls13, tls13_only, unknown, sıra }
function rowOf(r) {
  const c = { domain: 'x.example.com' }
  if (r[0] === 'manual') c.cert_source = 'MANUAL'
  if (r[0] === 'unreadable') c.tls_versions_unreadable = true
  if ((r[0] === 'net' || r[0] === 'manual') && r[1]) {
    const m = {}
    TLS_VERSIONS.forEach((v, i) => { if (r[2 + i]) m[v] = r[2 + i] })
    m.status = r[1]
    if (r[6]) m.conflict = r[6].split(' ')
    c.tls_versions = m
  }
  return c
}

/** Türün ilk satırı (sabit indeks yerine — tabloya satır eklemek testleri kaydırmasın). */
function first(kind, status) {
  const r = TABLE.find((x) => x[0] === kind && (status == null || x[1] === status))
  if (!r) throw new Error(`tabloda yok: ${kind} ${status}`)
  return r
}

const t = (k, ...a) => (a.length ? `${k}(${a.join('|')})` : k)

describe('tlsVersionsModel — Java ile ortak doğruluk tablosu', () => {
  it('tablo okunur ve dolu', () => {
    expect(TABLE.length).toBeGreaterThanOrEqual(20)
    expect(TABLE.every((r) => r.length === 12)).toBe(true)
    // her tür ve çelişki satırı tabloda
    for (const k of ['net', 'absent', 'unreadable', 'manual']) expect(TABLE.some((r) => r[0] === k)).toBe(true)
    expect(TABLE.some((r) => r[6])).toBe(true)
  })

  it.each(TABLE.map((r) => [r.join(','), r]))('%s', (_label, r) => {
    const c = rowOf(r)
    expect(legacyOn(c)).toBe(r[7] === '1')
    expect(noTls13(c)).toBe(r[8] === '1')
    expect(tls13Only(c)).toBe(r[9] === '1')
    expect(isUnknown(c)).toBe(r[10] === '1')
    expect(tlsVersionsRank(c)).toBe(Number(r[11]))
    expect(matchesTlsFilter(c, 'legacy_on')).toBe(r[7] === '1')
    expect(matchesTlsFilter(c, 'no_tls13')).toBe(r[8] === '1')
    expect(matchesTlsFilter(c, 'tls13_only')).toBe(r[9] === '1')
    expect(matchesTlsFilter(c, 'unknown')).toBe(r[10] === '1')
    expect(conflictsOf(c.tls_versions)).toEqual(r[6] ? r[6].split(' ') : [])
    expect(isUnreadable(c)).toBe(r[0] === 'unreadable')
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
    const manual = rowOf(first('manual', ''))
    expect(matchesTlsFilter(manual, '')).toBe(true)
    expect(matchesTlsFilter(manual, null)).toBe(true)
    expect(matchesTlsFilter(manual, 'bogus')).toBe(true)
    const legacy = TABLE.find((r) => r[0] === 'net' && r[7] === '1')
    expect(matchesTlsFilter(rowOf(legacy), '  LEGACY_ON ')).toBe(true)
  })

  it('alanı olmayan satır (eski sunucu / okunamadı) hiçbir TLS süzgecine uymaz', () => {
    for (const kind of ['absent', 'unreadable']) {
      const c = rowOf(first(kind, ''))
      for (const f of TLS_FILTERS) expect(matchesTlsFilter(c, f)).toBe(false)
    }
  })
})

describe('tlsVersionsOfRow — şerit görünümü', () => {
  it('elle yüklenen, alanı olmayan ya da eski sunucu satırı → null (hiçbir şey çizilmez, "kapalı" değil)', () => {
    expect(tlsVersionsOfRow(null)).toBeNull()
    expect(tlsVersionsOfRow({ domain: 'a' })).toBeNull()
    expect(tlsVersionsOfRow({ domain: 'a', cert_source: 'MANUAL', tls_versions: { '1.3': 'on', status: 'OK' } })).toBeNull()
    expect(tlsVersionsOfRow({ domain: 'a', tls_versions: [] })).toBeNull()
    // okunamadı bayrağı elle yüklenende ya da alanı OLAN satırda etkisiz
    expect(tlsVersionsOfRow({ domain: 'a', cert_source: 'MANUAL', tls_versions_unreadable: true })).toBeNull()
  })

  it('profil okunamadı → unreadable (tek nötr segment, hiçbir sürüm yeşil değil)', () => {
    const v = tlsVersionsOfRow({ domain: 'a', tls_versions_unreadable: true, tls_negotiated: '1.3' })
    expect(v.mode).toBe('unreadable')
    expect(v.negotiated).toBe('1.3')
    expect(v.versions.every((x) => x.state === 'unknown' && x.tone === 'unknown')).toBe(true)
    expect(v.conflicts).toEqual([])
    expect(v.legacyOn).toBe(false)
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
      tls_negotiated: '1.2',
    })
    expect(v.mode).toBe('measured')
    expect(v.versions.map((x) => x.tone)).toEqual(['legacyOn', 'off', 'modernOn', 'unknown'])
    expect(v.versions.find((x) => x.negotiated).version).toBe('1.2')
    // şifre takımı liste satırında yok — görünümde de yok (pencere ayrıntısından okunur)
    expect('cipher' in v).toBe(false)
    expect(v.ocsp).toBe('on')
    expect(v.weak).toBe('on')
    expect(v.weakSuite).toBe('TLS_RSA_WITH_3DES_EDE_CBC_SHA')
    expect(v.via).toBe('proxy')
    expect(v.legacyOn).toBe(true)
  })

  it('anlaşılan sürüm yoksa null; zayıf takım kapalıysa takım adı yok', () => {
    const v = tlsVersionsOfRow({ tls_versions: { '1.3': 'on', status: 'OK', weak_cipher: 'off', weak_cipher_suite: 'X' } })
    expect(v.negotiated).toBeNull()
    expect(v.weakSuite).toBeNull()
    expect(v.ocsp).toBe('unknown')
  })

  it('profil ile son bağlantı çelişiyor → sürüm bilinmiyor + çelişki işareti; başarısız ölçümde de dört segment', () => {
    const v = tlsVersionsOfRow({ tls_versions: { '1.0': 'off', '1.1': 'off', '1.2': 'unknown', '1.3': 'on', status: 'OK', conflict: ['1.2', 'x'] },
      tls_negotiated: '1.2' })
    expect(v.mode).toBe('measured')
    expect(v.conflicts).toEqual(['1.2'])
    const v12 = v.versions.find((x) => x.version === '1.2')
    expect(v12.conflict).toBe(true)
    expect(v12.tone).toBe('unknown')
    expect(v.versions.filter((x) => x.conflict)).toHaveLength(1)
    const all = { '1.0': 'unknown', '1.1': 'unknown', '1.2': 'unknown', '1.3': 'unknown' }
    expect(tlsVersionsOfRow({ tls_versions: { ...all, status: 'FAILED', conflict: ['1.3'] } }).mode).toBe('measured')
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
    expect(summaryKey(tlsVersionsOfRow({ domain: 'x', tls_versions_unreadable: true }))).toBeNull()
    expect(summaryKey(null)).toBeNull()
  })

  it('çelişki özeti: eski açık önce gelir, sonra çelişki (iyi DEMEZ); metin çelişen sürümleri sayar', () => {
    const v = (m) => tlsVersionsOfRow({ domain: 'x', tls_versions: { status: 'OK', ...m } })
    const c = v({ '1.0': 'off', '1.1': 'off', '1.2': 'unknown', '1.3': 'unknown', conflict: ['1.2', '1.3'] })
    expect(summaryKey(c)).toBe('tlsv.summary.conflict')
    expect(summaryText(t, c)).toBe('tlsv.summary.conflict(TLS 1.2, TLS 1.3)')
    expect(summaryKey(v({ '1.0': 'on', '1.1': 'off', '1.2': 'unknown', '1.3': 'on', conflict: ['1.2'] }))).toBe('tlsv.summary.legacy')
    expect(summaryText(t, v({ '1.0': 'off', '1.1': 'off', '1.2': 'on', '1.3': 'on' }))).toBe('tlsv.summary.good')
    expect(summaryText(t, null)).toBe('')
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
    expect(versionNoteKey('1.2', 'unknown', true)).toBe('tlsv.note.conflict')
    expect(versionNoteKey('1.0', 'on', true)).toBe('tlsv.note.conflict')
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
    expect(stripAria(t, 'a', tlsVersionsOfRow({ tls_versions_unreadable: true }))).toBe('tlsv.aria.mode(a|tlsv.mode.unreadable)')
    expect(stripAria(t, 'a', null)).toBe('')
    const c = tlsVersionsOfRow({ tls_versions: { '1.0': 'off', '1.1': 'off', '1.2': 'unknown', '1.3': 'on', status: 'OK', conflict: ['1.2'] }, tls_negotiated: '1.2' })
    expect(stripAria(t, 'a', c)).toContain('TLS 1.2 tlsv.state.unknown (tlsv.conflictShort, tlsv.negotiatedShort)')
  })

  it('süzgeç seçenekleri facet sayılarıyla', () => {
    const o = tlsFilterOptions(t, { tls_versions: { legacy_on: 3, no_tls13: 0 } })
    expect(o.map((x) => x.value)).toEqual(TLS_FILTERS)
    expect(o[0].label).toBe('tlsv.filter.legacy_on (3)')
    expect(o[1].label).toBe('tlsv.filter.no_tls13 (0)')
    expect(o[2].label).toBe('tlsv.filter.tls13_only')
  })

  it('seçim CSV metni ÇEVRİLMİŞ: açık sürümler, açık sürüm yok, bilinmiyor, çelişki; ölçülmemiş / okunamadı → durum; elle → boş', () => {
    const map = (m) => ({ tls_versions: { status: 'OK', ...m } })
    expect(onVersionsText(map({ '1.0': 'off', '1.1': 'off', '1.2': 'on', '1.3': 'on' }), t)).toBe('1.2, 1.3')
    expect(onVersionsText(map({ '1.0': 'off', '1.1': 'off', '1.2': 'off', '1.3': 'off' }), t)).toBe('tlsv.csv.noneOn')
    expect(onVersionsText(map({ '1.0': 'off', '1.1': 'unknown', '1.2': 'on', '1.3': 'on' }), t)).toBe('1.2, 1.3 — tlsv.csv.someUnknown')
    expect(onVersionsText(map({ '1.0': 'off', '1.1': 'unknown', '1.2': 'off', '1.3': 'unknown' }), t)).toBe('tlsv.csv.noneOn — tlsv.csv.someUnknown')
    expect(onVersionsText(map({ '1.0': 'off', '1.1': 'off', '1.2': 'unknown', '1.3': 'on', conflict: ['1.2'] }), t))
      .toBe('1.3 — tlsv.csv.conflict(TLS 1.2)')
    const all = { '1.0': 'unknown', '1.1': 'unknown', '1.2': 'unknown', '1.3': 'unknown' }
    expect(onVersionsText({ tls_versions: { ...all, status: 'PARTIAL' } }, t)).toBe('tlsv.csv.allUnknown')
    expect(onVersionsText({ tls_versions: { status: 'PENDING' } }, t)).toBe('tlsv.mode.pending')
    expect(onVersionsText({ tls_versions: { ...all, status: 'FAILED' } }, t)).toBe('tlsv.mode.unmeasured')
    expect(onVersionsText({ tls_versions: { ...all, status: 'BLOCKED' } }, t)).toBe('tlsv.mode.blocked')
    expect(onVersionsText({ tls_versions_unreadable: true }, t)).toBe('tlsv.mode.unreadable')
    expect(onVersionsText({ cert_source: 'MANUAL', tls_versions: { status: 'OK' } }, t)).toBe('')
    expect(onVersionsText({ domain: 'eski-sunucu' }, t)).toBe('')
  })

  it('pano kısayolu sayısı: elle yüklenen sayılmaz, bilinmeyen ayrı', () => {
    const rows = TABLE.map(rowOf)
    const s = legacyQuickState(rows)
    expect(s.count).toBe(TABLE.filter((r) => r[7] === '1').length)
    // alanı hiç olmayan satır (eski sunucu / okunamadı) "ölçülmedi" sayılmaz; okunamayan ayrı sayılır
    const hasMap = (r) => r[0] === 'net' && !!r[1]
    expect(s.unknown).toBe(TABLE.filter((r) => hasMap(r) && r[10] === '1').length)
    expect(s.known).toBe(TABLE.filter((r) => hasMap(r) && r[10] !== '1').length)
    expect(s.unreadable).toBe(TABLE.filter((r) => r[0] === 'unreadable').length)
    expect(legacyQuickState([{ domain: 'a' }, { domain: 'b', tls_versions: null }])).toEqual({ count: 0, unknown: 0, known: 0, unreadable: 0 })
    expect(legacyQuickState(null)).toEqual({ count: 0, unknown: 0, known: 0, unreadable: 0 })
  })
})

describe('kart rozeti (2026-12-24) — onRangeText / badgeView', () => {
  const v = (m, extra = {}) => tlsVersionsOfRow({ domain: 'x', tls_versions: { status: 'OK', ...m }, ...extra })

  it('açık sürümler ardışık aralık olarak yazılır, boşluk virgülle ayrılır', () => {
    const range = (m) => onRangeText(v(m).versions)
    expect(range({ '1.0': 'off', '1.1': 'off', '1.2': 'on', '1.3': 'on' })).toBe('1.2–1.3')
    expect(range({ '1.0': 'on', '1.1': 'on', '1.2': 'on', '1.3': 'on' })).toBe('1.0–1.3')
    expect(range({ '1.0': 'on', '1.1': 'off', '1.2': 'on', '1.3': 'on' })).toBe('1.0, 1.2–1.3')
    expect(range({ '1.0': 'off', '1.1': 'off', '1.2': 'off', '1.3': 'on' })).toBe('1.3')
    expect(range({ '1.0': 'on', '1.1': 'off', '1.2': 'on', '1.3': 'off' })).toBe('1.0, 1.2')
    expect(range({ '1.0': 'off', '1.1': 'off', '1.2': 'off', '1.3': 'off' })).toBe('')
    expect(onRangeText(null)).toBe('')
  })

  it('ton: eski açık / çelişki = uyarı; yalnız modern ve hepsi biliniyor = iyi; 1.3 kapalı = nötr; bilinmeyen asla iyi değil', () => {
    expect(badgeView(v({ '1.0': 'off', '1.1': 'off', '1.2': 'on', '1.3': 'on' }))).toEqual({ text: '1.2–1.3', mark: null, tone: 'good' })
    expect(badgeView(v({ '1.0': 'on', '1.1': 'off', '1.2': 'on', '1.3': 'on' }))).toEqual({ text: '1.0, 1.2–1.3', mark: null, tone: 'warn' })
    expect(badgeView(v({ '1.0': 'off', '1.1': 'off', '1.2': 'on', '1.3': 'off' }))).toEqual({ text: '1.2', mark: null, tone: 'neutral' })
    // bazı sürümler bilinmiyor: aralık + "?" işareti, yeşil DEĞİL
    expect(badgeView(v({ '1.0': 'off', '1.1': 'unknown', '1.2': 'on', '1.3': 'on' }))).toEqual({ text: '1.2–1.3', mark: '?', tone: 'neutral' })
    // hiçbir sürüm bilinmiyor (ölçülmüş satır): yalnız "?"
    expect(badgeView(v({ '1.0': 'unknown', '1.1': 'unknown', '1.2': 'unknown', '1.3': 'unknown' })))
      .toEqual({ text: '?', mark: null, tone: 'neutral' })
    // açık sürüm yok (hepsi kapalı): "—", nötr
    expect(badgeView(v({ '1.0': 'off', '1.1': 'off', '1.2': 'off', '1.3': 'off' }))).toEqual({ text: '—', mark: null, tone: 'neutral' })
  })

  it('çelişki: "!" işareti + uyarı tonu (iyi DEMEZ)', () => {
    const b = badgeView(v({ '1.0': 'off', '1.1': 'off', '1.2': 'unknown', '1.3': 'on', conflict: ['1.2'] }, { tls_negotiated: '1.2' }))
    expect(b).toEqual({ text: '1.3', mark: '!', tone: 'warn' })
  })

  it('ölçülmemiş / okunamadı / engellendi → kesikli "?"; alanı olmayan satır → null', () => {
    expect(badgeView(tlsVersionsOfRow({ domain: 'x', tls_versions: { status: 'PENDING' } }))).toEqual({ text: '?', mark: null, tone: 'unknown' })
    expect(badgeView(tlsVersionsOfRow({ domain: 'x', tls_versions_unreadable: true }))).toEqual({ text: '?', mark: null, tone: 'unknown' })
    expect(badgeView(null)).toBeNull()
  })
})
