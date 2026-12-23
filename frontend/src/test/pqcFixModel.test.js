import { describe, it, expect } from 'vitest'
import { TR } from '../i18n/tr.js'
import { EN } from '../i18n/en.js'
import { PQC_REASONS } from '../components/pqc/pqcModel.js'
import {
  REASON_TARGET, RINGS, caLabels, caNameParts, daysToDeadline, deadlineTone, fixInputFromPreview, fixInputFromRow,
  fixTabs, hostForCommand, istanbulDay, sectionLinks, stepsOf,
} from '../components/pqc/pqcFixModel.js'
import {
  CONFIG_PARTS, CONFIG_SERVERS, CONFIG_SERVER_IDS, HYBRID_GROUP, serverById, verifyCommands,
} from '../components/pqc/configExamples.js'
import { CA_CATALOG, CA_KINDS, matchCa } from '../components/pqc/caGuide.js'

/**
 * Kuantum geçişi paket F1 — "Nasıl düzeltilir" saf modeli ve kataloglar: girdi biçimleri, nedenin rehberi, son tarihe
 * kalan gün (İstanbul günü), komuta giren host doğrulaması, CA eşleştirmesi ve dinamik i18n anahtarlarının TAMAMI.
 */
const both = (k) => (k in TR) && (k in EN) && TR[k] && EN[k]

describe('pqcFixModel', () => {
  it('her neden kodunun bir rehber hedefi var (sıra PqcReadiness.REASONS)', () => {
    expect(Object.keys(REASON_TARGET)).toEqual(PQC_REASONS)
    for (const v of Object.values(REASON_TARGET)) expect(['config', 'ca']).toContain(v)
  })

  it('son tarihe kalan gün İstanbul günüyle sayılır', () => {
    expect(istanbulDay(Date.parse('2027-03-14T21:30:00Z'))).toBe('2027-03-15')
    expect(daysToDeadline(Date.parse('2027-03-14T21:30:00Z'))).toBe(0)
    expect(daysToDeadline(Date.parse('2027-03-14T20:30:00Z'))).toBe(1)
    expect(daysToDeadline(Date.parse('2026-12-11T09:00:00Z'))).toBe(94)
    expect(daysToDeadline(Date.parse('2027-04-01T09:00:00Z'))).toBeLessThan(0)
  })

  it('son tarih tonu yalnız Kritik seviyede renklenir; bilinmeyen gün nötr', () => {
    expect(deadlineTone('CRITICAL', 94)).toBe('warning')
    expect(deadlineTone('CRITICAL', 30)).toBe('danger')
    expect(deadlineTone('CRITICAL', -2)).toBe('danger')
    expect(deadlineTone('RISK', 5)).toBe('neutral')
    expect(deadlineTone('CRITICAL', null)).toBe('neutral')
  })

  it('önizleme yanıtı: seviye yoksa null (eski sunucu); bilinmeyen neden atlanır; halka ve CA adları okunur', () => {
    expect(fixInputFromPreview({ domain: 'a.example.com' })).toBeNull()
    expect(fixInputFromPreview(null)).toBeNull()
    const i = fixInputFromPreview({
      domain: 'a.example.com', port: 443, pqc_level: 'CRITICAL', pqc_reasons: ['CHROME_P256_CA', 'BOGUS', 'LEAF_P256'],
      chrome_p256_ca_link: 'intermediate', chrome_p256_ca_subjects: ['CN=Example ECC CA,O=DigiCert Inc,C=US'],
      issuer_dn: 'CN=Example ECC CA,O=DigiCert Inc,C=US', tls13_supported: true, pq_kex_group: 'X25519MLKEM768',
    })
    expect(i).toMatchObject({ domain: 'a.example.com', port: 443, level: 'CRITICAL', ring: 'INTERMEDIATE', upload: false,
      reasons: ['CHROME_P256_CA', 'LEAF_P256'], tls13: true, kexGroup: 'X25519MLKEM768', issuer: 'Example ECC CA' })
    expect(caLabels(i.subjects)).toEqual(['Example ECC CA'])
    expect(caNameParts(i)).toEqual(['DigiCert Inc', 'Example ECC CA'])
    expect(fixInputFromPreview({ pqc_level: 'READY', chrome_p256_ca_link: 'NOPE' }).ring).toBeNull()
  })

  it('yüklenen sertifika (via upload / NOT_APPLICABLE) sunucu yapılandırması sekmesi almaz', () => {
    const up = fixInputFromPreview({ via: 'upload', pqc_level: 'CRITICAL', pqc_reasons: ['CHROME_P256_CA'] })
    expect(up.upload).toBe(true)
    expect(fixTabs(up)).toEqual(['steps', 'ca'])
    expect(sectionLinks(up)).toEqual({ config: false, ca: true })
    const na = fixInputFromPreview({ pqc_level: 'NOT_APPLICABLE', pqc_reasons: [] })
    expect(na.upload).toBe(true)
    expect(sectionLinks(na)).toEqual({ config: false, ca: false })
  })

  it('eylem listesi satırı aynı biçime çevrilir; kısayollar nedenlere göre', () => {
    const r = fixInputFromRow({ domain: 'odeme.example.com', port: 8443, level: 'RISK', reasons: ['NO_TLS13', 'NO_PQ_KEX'],
      issuer_cn: 'R11', chrome_p256_ca_link: null, tls13_supported: false })
    expect(r).toMatchObject({ port: 8443, level: 'RISK', ring: null, issuer: 'R11', tls13: false, upload: false })
    expect(fixTabs(r)).toEqual(['steps', 'config', 'ca'])
    expect(sectionLinks(r)).toEqual({ config: true, ca: false })
    expect(stepsOf(r)).toEqual([{ code: 'NO_TLS13', target: 'config' }, { code: 'NO_PQ_KEX', target: 'config' }])
    expect(fixInputFromRow({ domain: 'x', level: 'NOPE' })).toBeNull()
  })

  it('paket H: yüklenen (elle) KRİTİK satır yapılandırma sekmesi almaz — `uploaded: true`; alan yoksa ağ satırı', () => {
    const up = fixInputFromRow({ domain: 'yuklenen-kok', level: 'CRITICAL', reasons: ['CHROME_P256_CA'],
      chrome_p256_ca_link: 'INTERMEDIATE', uploaded: true })
    expect(up.upload).toBe(true)
    expect(fixTabs(up)).toEqual(['steps', 'ca'])
    expect(sectionLinks(up).config).toBe(false)
    const old = fixInputFromRow({ domain: 'ag.example.com', level: 'CRITICAL', reasons: ['CHROME_P256_CA'] })
    expect(old.upload).toBe(false)
    expect(fixInputFromRow({ domain: 'ag.example.com', level: 'CRITICAL', reasons: [], uploaded: 'true' }).upload).toBe(false)
  })

  it('komuta yalnız geçerli host adı girer; aksi yer tutucu', () => {
    expect(hostForCommand('www.example.com')).toBe('www.example.com')
    expect(hostForCommand('a.b; rm -rf /')).toBe('example.com')
    expect(hostForCommand('*.example.com')).toBe('example.com')
    expect(hostForCommand('')).toBe('example.com')
    expect(hostForCommand(null)).toBe('example.com')
  })

  it('her neden / halka için neden önemli + ne yapmalı + halka metni TR ve EN sözlükte', () => {
    for (const c of PQC_REASONS) {
      expect(both(`pqc.fix.reason.${c}.why`), c).toBeTruthy()
      expect(both(`pqc.fix.reason.${c}.do`), c).toBeTruthy()
    }
    for (const r of [...RINGS, 'unknown']) expect(both(`pqc.fix.ring.${r}`), r).toBeTruthy()
    for (const tab of ['steps', 'config', 'ca']) expect(both(`pqc.fix.tab.${tab}`), tab).toBeTruthy()
  })
})

describe('configExamples', () => {
  it('beş sunucu, iki bölüm; komut yoksa üretici notu zorunlu; metinler TR + EN', () => {
    expect(CONFIG_SERVERS.map((s) => s.id)).toEqual(CONFIG_SERVER_IDS)
    expect(CONFIG_SERVER_IDS).toEqual(['nginx', 'apache', 'iis', 'f5', 'netscaler'])
    for (const s of CONFIG_SERVERS) {
      for (const part of CONFIG_PARTS) {
        const p = s.parts[part]
        expect(p, `${s.id}.${part}`).toBeTruthy()
        if (!p.code) expect(p.vendorCheck, `${s.id}.${part} komutsuz`).toBe(true)
        expect(both(`pqc.fix.cfg.${s.id}.${part}`), `${s.id}.${part}`).toBeTruthy()
      }
      for (const part of [...CONFIG_PARTS, 'verify']) expect(both(`pqc.fix.cfg.part.${part}`)).toBeTruthy()
    }
    expect(serverById('nope').id).toBe('nginx')
  })

  it('hibrit grup X25519 yedeğiyle; OpenSSL 3.5 şartı nginx / Apache notunda ve doğrulama notunda yazılı', () => {
    expect(serverById('nginx').parts.pq.code).toContain(`ssl_ecdh_curve ${HYBRID_GROUP}:X25519`)
    expect(serverById('apache').parts.pq.code).toContain(`SSLOpenSSLConfCmd Groups ${HYBRID_GROUP}:X25519`)
    for (const k of ['pqc.fix.cfg.nginx.pq', 'pqc.fix.cfg.apache.pq', 'pqc.fix.cfg.verify.pq']) {
      expect(TR[k]).toContain('OpenSSL 3.5')
      expect(EN[k]).toContain('OpenSSL 3.5')
    }
    // Üreticiye bağlı olanlarda sürüm numarası UYDURULMAZ
    expect(serverById('iis').parts.pq.code).toBeNull()
    expect(serverById('f5').parts.pq.code).toBeNull()
    for (const k of ['pqc.fix.cfg.f5.pq', 'pqc.fix.cfg.netscaler.pq']) expect(EN[k].replace(/TLS 1\.3/g, '')).not.toMatch(/\b\d+\.\d+(\.\d+)?\b/)
  })

  it('doğrulama komutları host:port ile kurulur; geçersiz port 443', () => {
    expect(verifyCommands('a.example.com', 8443)).toEqual({
      pq: 'openssl s_client -connect a.example.com:8443 -servername a.example.com -tls1_3 -groups X25519MLKEM768 </dev/null',
      chain: 'openssl s_client -connect a.example.com:8443 -servername a.example.com -showcerts </dev/null',
    })
    expect(verifyCommands('a.example.com', 0).pq).toContain('a.example.com:443')
  })
})

describe('caGuide', () => {
  it('her tür için metin TR + EN; katalog türleri bilinen', () => {
    for (const k of CA_KINDS) expect(both(`pqc.fix.ca.kind.${k}`), k).toBeTruthy()
    for (const e of CA_CATALOG) {
      expect(CA_KINDS).toContain(e.kind)
      for (const tok of e.tokens) expect(tok).toBe(tok.toLowerCase())
    }
  })

  it('zincirdeki O / CN Türkçe katlanarak eşleşir; tanınmayan genel, ad yoksa bilinmiyor', () => {
    expect(matchCa(['DigiCert Inc'])).toMatchObject({ id: 'digicert', kind: 'commercial', matched: true })
    expect(matchCa(["Let's Encrypt"])).toMatchObject({ id: 'letsencrypt', kind: 'acme' })
    expect(matchCa(['E-TUĞRA EBG A.Ş.'])).toMatchObject({ id: 'etugra' })
    expect(matchCa(['Amazon RSA 2048 M01'])).toMatchObject({ id: 'amazon', kind: 'cloud' })
    expect(matchCa(['Kurumsal Örnek ECC CA'])).toMatchObject({ id: 'generic', kind: 'generic', matched: false, known: true,
      name: 'Kurumsal Örnek ECC CA' })
    expect(matchCa([])).toMatchObject({ kind: 'generic', known: false })
  })
})
