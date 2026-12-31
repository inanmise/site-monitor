import { describe, it, expect } from 'vitest'
import fs from 'node:fs'
import path from 'node:path'
import {
  VENDOR_STATUSES, VENDOR_FIELDS, VENDOR_LIMITS, VENDOR_FILTERS, CHROME_RULE_DAY, LETTER_REASONS, MAILTO_MAX,
  statusTone, isOverdue, vendorCounts, filterVendors, vendorForm, vendorSaveBody, vendorFieldProblems, emailOf,
  mailtoHref, vendorLetter, tileCounts,
} from '../components/pqc/vendors/pqcVendorModel.js'

/**
 * Kuantum geçişi paket G2 — tedarikçi takibi saf kuralları: listeler Java'yla aynı, bilinmeyen asla "çözülmüş" (yeşil)
 * değil, yalnız değişen alan gönderilir, mektup yalnız ölçümden gelen bilgiyi yazar (sürüm numarası uydurulmaz).
 */
const JAVA_DIR = path.resolve(__dirname, '../../../backend/src/main/java/com/sitemonitor/service/crypto')
const SERVICE = fs.readFileSync(path.join(JAVA_DIR, 'PqcVendorService.java'), 'utf8')
const READINESS = fs.readFileSync(path.join(JAVA_DIR, 'PqcReadiness.java'), 'utf8')
const OVERVIEW = fs.readFileSync(path.join(JAVA_DIR, 'PqcOverviewService.java'), 'utf8')

const TODAY = '2026-12-12'
const item = (over = {}) => ({
  inventory_id: 1, domain: 'odeme.tedarikci.example', port: 443, level: 'CRITICAL', reasons: ['CHROME_P256_CA', 'NO_PQ_KEX'],
  active_issue: true, can_edit: true, team_name: 'Ödeme Sistemleri', request: null, ...over,
})
const req = (over = {}) => ({ status: 'CONTACTED', vendor_name: 'Acme Bilişim', vendor_contact: 'Ayşe <ayse@acme.example>',
  last_contact_date: '2026-12-01', expected_date: '2027-01-15', note: null, version: 3, ...over })

describe('pqcVendorModel ↔ Java', () => {
  it('durumlar, alanlar ve sınırlar PqcVendorService ile aynı', () => {
    const statuses = SERVICE.match(/STATUSES = List\.of\(([^)]*)\)/)[1].split(',').map((s) => s.trim())
    expect(statuses).toEqual(VENDOR_STATUSES)
    const fields = [...SERVICE.match(/FIELDS = List\.of\(([\s\S]*?)\);/)[1].matchAll(/"([a-z_]+)"/g)].map((m) => m[1])
    expect(fields).toEqual(VENDOR_FIELDS)
    expect(Number(SERVICE.match(/VENDOR_NAME_MAX = (\d+)/)[1])).toBe(VENDOR_LIMITS.vendor_name)
    expect(Number(SERVICE.match(/CONTACT_MAX = (\d+)/)[1])).toBe(VENDOR_LIMITS.vendor_contact)
    expect(Number(SERVICE.match(/NOTE_MAX = (\d+)/)[1])).toBe(VENDOR_LIMITS.note)
    expect(VENDOR_FILTERS).toEqual(['all', ...VENDOR_STATUSES, 'overdue', 'resolved'])
  })

  it('mektup cümlesi her PqcReadiness gerekçesi için var (iki dil)', () => {
    const reasons = [...READINESS.matchAll(/"([A-Z0-9_]+)"/g)].map((m) => m[1])
      .filter((r) => Object.keys(LETTER_REASONS.tr).includes(r) || /^(CHROME_P256_CA|NO_TLS13|NO_PQ_KEX|LEAF_P256|KEX_UNMEASURED|CHAIN_UNKNOWN|PRIVATE_PKI|LARGE_HELLO_DROPPED|PQ_DRAFT_GROUP|PQ_NODE_NOT_READY|PQ_NODE_UNMEASURED)$/.test(r))
    for (const r of new Set(reasons)) {
      expect(LETTER_REASONS.tr[r], r).toBeTruthy()
      expect(LETTER_REASONS.en[r], r).toBeTruthy()
    }
    expect(Object.keys(LETTER_REASONS.tr)).toEqual(Object.keys(LETTER_REASONS.en))
  })

  it('Chrome kuralı günü sunucudakiyle aynı', () => {
    expect(OVERVIEW).toContain('2027, 3, 15')
    expect(CHROME_RULE_DAY).toBe('2027-03-15')
  })
})

describe('durum, sayım, süzgeç', () => {
  it('ton: DONE yalnız sorun gerçekten geçtiyse yeşil; bilinmeyen sorun durumu yeşil değil', () => {
    expect(statusTone(item({ active_issue: false, request: req({ status: 'DONE' }) }), TODAY)).toBe('success')
    expect(statusTone(item({ request: req({ status: 'DONE' }) }), TODAY)).toBe('warning')
    expect(statusTone(item({ active_issue: undefined, request: req({ status: 'DONE' }) }), TODAY)).toBe('warning')
    expect(statusTone(item({ request: req({ status: 'NO_RESPONSE' }) }), TODAY)).toBe('warning')
    expect(statusTone(item(), TODAY)).toBe('neutral')
    expect(statusTone(item({ request: req({ status: 'PLANNED' }) }), TODAY)).toBe('info')
    expect(statusTone(item({ request: req({ status: 'PLANNED', expected_date: '2026-12-01' }) }), TODAY)).toBe('warning')
  })

  it('gecikme: beklenen gün geçti + sorun sürüyor + bitmedi; bugün / bilinmeyen gün / DONE gecikme değil', () => {
    expect(isOverdue(item({ request: req({ expected_date: '2026-12-11' }) }), TODAY)).toBe(true)
    expect(isOverdue(item({ request: req({ expected_date: TODAY }) }), TODAY)).toBe(false)
    expect(isOverdue(item({ request: req({ expected_date: '2026-12-11' }) }), null)).toBe(false)
    expect(isOverdue(item({ active_issue: false, request: req({ expected_date: '2026-12-11' }) }), TODAY)).toBe(false)
    expect(isOverdue(item({ request: req({ status: 'DONE', expected_date: '2026-12-11' }) }), TODAY)).toBe(false)
  })

  it('sayım: çözülmüş yalnız active_issue === false; bilinmeyen ayrı sayılır', () => {
    const c = vendorCounts([
      item(), item({ inventory_id: 2, active_issue: false, request: req({ status: 'DONE' }) }),
      item({ inventory_id: 3, active_issue: undefined, request: req() }),
    ], TODAY)
    expect(c.total).toBe(3)
    expect(c.resolved).toBe(1)
    expect(c.unknown).toBe(1)
    expect(c.active).toBe(1)
    expect(c.by_status).toEqual({ NOT_CONTACTED: 1, CONTACTED: 1, RESPONDED: 0, PLANNED: 0, DONE: 1, NO_RESPONSE: 0 })
  })

  it('kutucuk sayısı: sunucu sayımı tümünü sayar; yoksa ve liste kesikse yüklenen satır sayımı alt sınırdır (en az)', () => {
    const rows = [item(), item({ inventory_id: 2, request: req() })]
    const server = { total: 1500, by_status: { NOT_CONTACTED: 1400, CONTACTED: 100 }, overdue: 3, resolved: 2, active: 1490, unknown: 8 }
    expect(tileCounts({ truncated: true, counts: server }, rows, TODAY)).toMatchObject({ total: 1500 })
    expect(tileCounts({ truncated: true, counts: server }, rows, TODAY).atLeast).toBeUndefined()
    expect(tileCounts({ truncated: true }, rows, TODAY)).toMatchObject({ total: 2, atLeast: true })
    expect(tileCounts({ truncated: false }, rows, TODAY).atLeast).toBeUndefined()
  })

  it('süzgeç + Türkçe katlamalı arama (alan adı, takım, tedarikçi, iletişim)', () => {
    const list = [item(), item({ inventory_id: 2, domain: 'portal.example', team_name: 'İnternet Şubesi', request: req({ vendor_name: 'Işık Yazılım' }) })]
    expect(filterVendors(list, { q: 'internet sube' }).map((x) => x.inventory_id)).toEqual([2])
    expect(filterVendors(list, { q: 'ISIK' }).map((x) => x.inventory_id)).toEqual([2])
    expect(filterVendors(list, { q: 'ayse@acme' }).map((x) => x.inventory_id)).toEqual([2])
    expect(filterVendors(list, { filter: 'NOT_CONTACTED' }).map((x) => x.inventory_id)).toEqual([1])
    expect(filterVendors(list, { filter: 'resolved' })).toEqual([])
  })
})

describe('kaydetme gövdesi ve alan kuralları', () => {
  it('yalnız değişen alanlar + sürüm; değişiklik yoksa null; boşaltma null gönderir', () => {
    const it0 = item({ request: req() })
    expect(vendorSaveBody(vendorForm(it0), it0)).toBeNull()
    expect(vendorSaveBody({ ...vendorForm(it0), vendor_name: '  Acme Bilişim  ' }, it0)).toBeNull()
    expect(vendorSaveBody({ ...vendorForm(it0), status: 'PLANNED' }, it0)).toEqual({ status: 'PLANNED', version: 3 })
    expect(vendorSaveBody({ ...vendorForm(it0), expected_date: '' }, it0)).toEqual({ expected_date: null, version: 3 })
    // Talebi olmayan kayıt: sürüm 0 ile.
    expect(vendorSaveBody({ ...vendorForm(item()), status: 'CONTACTED' }, item())).toEqual({ status: 'CONTACTED', version: 0 })
  })

  it('uzunluk / gün / gelecek kuralları yalnız değişen alanda', () => {
    const it0 = item({ request: req({ vendor_name: 'x'.repeat(250) }) })
    // Saklı uzun değer ilgisiz düzenlemeyi kilitlemez.
    expect(vendorFieldProblems({ ...vendorForm(it0), status: 'PLANNED' }, it0, TODAY)).toEqual({})
    const p = vendorFieldProblems({ ...vendorForm(item()), vendor_name: 'ş'.repeat(201), note: 'n'.repeat(1001),
      last_contact_date: '2026-12-13', expected_date: '2026-02-31' }, item(), TODAY)
    expect(p.vendor_name).toEqual({ key: 'pqv.err.tooLong', arg: 200 })
    expect(p.note).toEqual({ key: 'pqv.err.tooLong', arg: 1000 })
    expect(p.last_contact_date).toEqual({ key: 'pqv.err.future' })
    expect(p.expected_date).toEqual({ key: 'pqv.err.day' })
    expect(vendorFieldProblems({ ...vendorForm(item()), last_contact_date: TODAY }, item(), TODAY)).toEqual({})
  })
})

describe('mektup', () => {
  const DIGITS_ALLOWED = /TLS 1\.3|X25519MLKEM768|P-256|P-384|2027|:8443|2026|15|odeme/g

  it('TR: uç nokta, seviye, gerekçe, Chrome kuralı, istekler; sürüm numarası uydurulmaz', () => {
    const l = vendorLetter(item({ port: 8443, reasons: ['CHROME_P256_CA', 'NO_TLS13', 'LARGE_HELLO_DROPPED', 'BILINMEYEN'] }),
      { lang: 'tr', requestDate: '2027-01-15', vendorName: 'Acme' })
    expect(l.subject).toBe('Kuantum geçişi: odeme.tedarikci.example:8443 için sertifika / TLS güncelleme talebi')
    expect(l.body).toContain('Sayın Acme ekibi,')
    expect(l.body).toContain('Kuantum geçişine hazırlık seviyesi: Kritik.')
    expect(l.body).toContain(LETTER_REASONS.tr.CHROME_P256_CA)
    expect(l.body).toContain(LETTER_REASONS.tr.NO_TLS13)
    expect(l.body).not.toContain('BILINMEYEN')
    expect(l.body).toContain('15 Mart 2027')
    expect(l.body).toContain('X25519MLKEM768')
    expect(l.body).toContain('üreticinin güncel belgesine bakınız')
    expect(l.body).toContain('4. Yoldaki güvenlik duvarı')
    expect(l.body).toContain('15 Ocak 2027 tarihine kadar')
    // İzinli sayılar dışında rakam yok (uydurma sürüm / ürün numarası yazılmaz).
    expect(l.body.replace(DIGITS_ALLOWED, '').replace(/^\d\. /gm, '')).not.toMatch(/\d/)
  })

  it('EN: tarih yoksa plan sorulur; LARGE_HELLO yoksa 4. madde yok; gerekçe yoksa genel satır', () => {
    const l = vendorLetter(item({ level: 'RISK', reasons: [] }), { lang: 'en' })
    expect(l.body.startsWith('Hello,')).toBe(true)
    expect(l.body).toContain('readiness level is: At risk.')
    expect(l.body).toContain('15 March 2027')
    expect(l.body).toContain('No detailed finding was recorded')
    expect(l.body).not.toContain('4. ')
    expect(l.body).toContain('Please let us know when you plan to complete this work.')
    expect(l.body).toContain('check the vendor’s current documentation')
    expect(l.body.replace(DIGITS_ALLOWED, '').replace(/^\d\. /gm, '')).not.toMatch(/\d/)
  })

  it('mailto: adres yoksa null; uzun mektupta gövde konmaz', () => {
    expect(emailOf('Ayşe Demir <ayse@acme.example>')).toBe('ayse@acme.example')
    expect(emailOf('0212 555 00 00')).toBeNull()
    expect(mailtoHref('sadece ad', 'k', 'g')).toBeNull()
    const short = mailtoHref('ayse@acme.example', 'Konu', 'Kısa gövde')
    expect(short.bodyOmitted).toBe(false)
    expect(short.href).toContain('body=')
    const long = mailtoHref('ayse@acme.example', 'Konu', 'ğ'.repeat(MAILTO_MAX))
    expect(long.bodyOmitted).toBe(true)
    expect(long.href).not.toContain('body=')
    expect(long.href.length).toBeLessThanOrEqual(MAILTO_MAX)
  })
})
