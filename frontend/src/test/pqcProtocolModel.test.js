import { describe, it, expect } from 'vitest'
import { readJavaMain } from './helpers/javaTable.js'
import { EN } from '../i18n/en.js'
import { TR } from '../i18n/tr.js'
import {
  DEFAULT_PORT, HOST_KINDS, PROTO_FAILURES, PROTO_KINDS, PROTO_VERDICTS, SSH_PQ_KEX, VERDICT_STRIP, VERDICT_TONE,
  countVerdicts, failureKey, failureOf, filterProtocols, hostLabel, isMeasured, isProtocolRow, kindKey, kindOf,
  mxRowsOf, protocolCsv, protocolExportRows, scanLine, sshPqEligible, sshPqOutcome, verdictKey, verdictOf,
} from '../components/pqc/bulk/pqcProtocolModel.js'

/**
 * Kuantum geçişi paket K-B — SSH / e-posta (MX) denetimlerinin saf modeli. Kod listeleri Java kaynaklarından okunur
 * (iki taraf ayrışamaz); dinamik çeviri anahtarları (karar / neden / tür) iki dilde de bulunmalıdır — kullanılan-anahtar
 * kapısı yalnız düz `t('…')` çağrılarını görür.
 */
const PROTOCOLS = readJavaMain('service/crypto/PqcProtocols.java')
const SSH_PROBE = readJavaMain('service/crypto/SshKexProbe.java')
const HOST_LIST = readJavaMain('service/crypto/PqcHostList.java')
const DIALOG_OUTCOMES = ['limited', 'busy', 'unavailable', 'gone', 'unsupported', 'notSsh', 'denied', 'unsure']

/** `NAME = List.of(A, B, "c")` — sabit adları aynı sınıftaki `static final String A = "x"` değerine çözülür. */
function javaList(src, name) {
  const m = src.match(new RegExp(`${name}\\s*=\\s*List\\.of\\(([^)]*)\\)`))
  if (!m) throw new Error(`${name} yok`)
  return [...m[1].matchAll(/"([^"]+)"|([A-Z_]+)/g)].map((x) => {
    if (x[1]) return x[1]
    const c = src.match(new RegExp(`static final String ${x[2]}\\s*=\\s*"([^"]+)"`))
    if (!c) throw new Error(`${x[2]} çözülemedi`)
    return c[1]
  })
}

const dicts = { tr: TR, en: EN }

describe('pqcProtocolModel — Java ikiziyle aynı', () => {
  it('karar ve neden listeleri PqcProtocols ile aynı (sıra kalıcı)', () => {
    expect(PROTO_VERDICTS).toEqual(javaList(PROTOCOLS, 'VERDICTS'))
    expect(PROTO_FAILURES).toEqual(javaList(PROTOCOLS, 'FAILURES'))
  })

  it('hibrit SSH anahtar değişimi adları SshKexProbe.PQ_KEX ile aynı', () => {
    expect(SSH_PQ_KEX).toEqual(javaList(SSH_PROBE, 'PQ_KEX'))
  })

  it('denetim türleri PqcHostList.KINDS ile aynı; protokol türleri TLS dışı olanlar', () => {
    expect(HOST_KINDS).toEqual(javaList(HOST_LIST, 'KINDS'))
    expect(PROTO_KINDS).toEqual(HOST_KINDS.filter((k) => k !== 'tls'))
  })

  it('her karar için ton ve şerit rengi var; bilinmeyen asla yeşil değil', () => {
    for (const v of PROTO_VERDICTS) {
      expect(VERDICT_TONE[v]).toBeTruthy()
      expect(VERDICT_STRIP[v]).toBeTruthy()
    }
    expect(VERDICT_TONE.UNKNOWN).not.toMatch(/success/)
    expect(VERDICT_STRIP.UNKNOWN).not.toMatch(/success/)
    expect(VERDICT_TONE.CLASSIC_ONLY).not.toMatch(/success/)
  })
})

describe('dinamik çeviri anahtarları iki dilde de var', () => {
  for (const [lang, d] of Object.entries(dicts)) {
    it(`${lang}: karar / kısa ad / neden / tür / kutucuk / elle denetim`, () => {
      const missing = []
      const need = (k) => { if (typeof d[k] !== 'string' || !d[k].trim()) missing.push(k) }
      for (const v of PROTO_VERDICTS) {
        need(`pqp.proto.v.${v}`); need(`pqp.proto.short.${v}`); need(`sshpq.verdict.${v}`)
      }
      for (const f of PROTO_FAILURES) need(`pqp.proto.f.${f}`)
      for (const k of HOST_KINDS) need(`pqp.proto.kind.${k}`)
      for (const v of ['PQ_HYBRID', 'PARTIAL', 'CLASSIC_ONLY']) need(`pqw.tile.proto.${v}`)
      for (const o of DIALOG_OUTCOMES) need(`sshpq.${o}`)
      expect(missing).toEqual([])
    })
  }

  it('neden cümleleri ne olduğunu söyleyecek uzunlukta (≥ 25 karakter) ve iki dilde farklı', () => {
    for (const f of PROTO_FAILURES) {
      expect(TR[`pqp.proto.f.${f}`].length).toBeGreaterThanOrEqual(25)
      expect(EN[`pqp.proto.f.${f}`].length).toBeGreaterThanOrEqual(25)
      expect(TR[`pqp.proto.f.${f}`]).not.toBe(EN[`pqp.proto.f.${f}`])
    }
  })

  it('anahtar yardımcıları tanınmayan kodu güvenli anahtara çevirir', () => {
    expect(verdictKey('NOPE')).toBe('pqp.proto.v.UNKNOWN')
    expect(failureKey('NOPE')).toBe('pqp.proto.f.ERROR')
    expect(kindKey('ftp')).toBe('pqp.proto.kind.tls')
  })
})

const ssh = (o = {}) => ({ kind: 'ssh', host: 'git.example.com', port: 22, status: 'ok', ssh_verdict: 'PQ_HYBRID', ...o })
const mail = (o = {}) => ({ kind: 'mail', host: 'example.com', port: 25, status: 'ok', mail_verdict: 'PARTIAL', ...o })

describe('satır kuralları', () => {
  it('tür ve karar: eski sunucunun türsüz satırı TLS, tanınmayan karar bilinmiyor', () => {
    expect(isProtocolRow({ host: 'a', port: 443 })).toBe(false)
    expect(kindOf({ host: 'a' })).toBe('tls')
    expect(kindOf({ kind: 'ftp' })).toBe('tls')
    expect(verdictOf(ssh())).toBe('PQ_HYBRID')
    expect(verdictOf(mail())).toBe('PARTIAL')
    expect(verdictOf(ssh({ ssh_verdict: 'READY' }))).toBe('UNKNOWN')
    expect(verdictOf({ host: 'a', level: 'READY' })).toBe('UNKNOWN')
  })

  it('başarısızlık kodu: yok → null, tanınmayan → ERROR, türüne göre alan', () => {
    expect(failureOf(ssh())).toBeNull()
    expect(failureOf(ssh({ ssh_failure: 'NOT_SSH' }))).toBe('NOT_SSH')
    expect(failureOf(ssh({ ssh_failure: 'WEIRD' }))).toBe('ERROR')
    expect(failureOf(mail({ mail_failure: 'NO_MX', ssh_failure: 'CONNECT' }))).toBe('NO_MX')
  })

  it('ölçüldü sayılması: yalnız ok + bilinen karar', () => {
    expect(isMeasured(ssh())).toBe(true)
    expect(isMeasured(ssh({ ssh_verdict: 'UNKNOWN' }))).toBe(false)
    expect(isMeasured(ssh({ status: 'timeout' }))).toBe(false)
    expect(isMeasured({ host: 'a', status: 'ok' })).toBe(false)
  })

  it('ad etiketi varsayılan portu yazmaz; e-posta yalnız alan adı', () => {
    expect(DEFAULT_PORT).toEqual({ tls: 443, ssh: 22, mail: 25 })
    expect(hostLabel(ssh())).toBe('git.example.com')
    expect(hostLabel(ssh({ port: 2222 }))).toBe('git.example.com:2222')
    expect(hostLabel(mail())).toBe('example.com')
    expect(hostLabel({ host: 'a.example.com', port: 8443 })).toBe('a.example.com:8443')
  })

  it('tarama satırı sunucunun sözdizimiyle geri yazılır (TLS 22 https:// ile korunur)', () => {
    expect(scanLine(ssh())).toBe('ssh://git.example.com')
    expect(scanLine(ssh({ port: 2222 }))).toBe('ssh://git.example.com:2222')
    expect(scanLine(mail())).toBe('mx:example.com')
    expect(scanLine({ host: 'a.example.com', port: 443 })).toBe('a.example.com')
    expect(scanLine({ host: 'a.example.com', port: 22 })).toBe('https://a.example.com:22')
    expect(scanLine({ kind: 'tls', host: 'a.example.com', port: 8443 })).toBe('a.example.com:8443')
  })

  it('karar sayıları sıfırlar dâhil, türe göre süzülebilir, TLS satırı sayılmaz', () => {
    const rows = [ssh(), ssh({ host: 'b', ssh_verdict: 'CLASSIC_ONLY' }), mail(), { host: 'tls', level: 'READY' }]
    expect(countVerdicts(rows)).toEqual({ PQ_HYBRID: 1, PARTIAL: 1, CLASSIC_ONLY: 1, UNKNOWN: 0 })
    expect(countVerdicts(rows, 'mail')).toEqual({ PQ_HYBRID: 0, PARTIAL: 1, CLASSIC_ONLY: 0, UNKNOWN: 0 })
  })

  it('süzme: kötüden iyiye, bilinmeyen en sonda; arama MX adlarında ve yazılımda da', () => {
    const rows = [
      ssh({ host: 'z', ssh_verdict: 'UNKNOWN', status: 'timeout' }),
      ssh({ host: 'b', software: 'OpenSSH_9.9' }),
      ssh({ host: 'a', ssh_verdict: 'CLASSIC_ONLY' }),
      mail({ host: 'm.example.com', mx_hosts: [{ host: 'mx1.mailhost.net', verdict: 'PQ_HYBRID' }] }),
      { host: 'tls-only', level: 'READY' },
    ]
    expect(filterProtocols(rows).map((r) => r.host)).toEqual(['a', 'm.example.com', 'b', 'z'])
    expect(filterProtocols(rows, { kind: 'mail' }).map((r) => r.host)).toEqual(['m.example.com'])
    expect(filterProtocols(rows, { verdict: 'UNKNOWN' }).map((r) => r.host)).toEqual(['z'])
    expect(filterProtocols(rows, { q: 'MAILHOST' }).map((r) => r.host)).toEqual(['m.example.com'])
    expect(filterProtocols(rows, { q: 'openssh_9' }).map((r) => r.host)).toEqual(['b'])
  })

  it('MX satırları: en çok 10, bozuk girdiler atılır, tanınmayan kod güvenli', () => {
    const mx = Array.from({ length: 12 }, (_, i) => ({ host: `mx${i}.example.com`, verdict: i ? 'CLASSIC_ONLY' : 'X' }))
    const rows = mxRowsOf(mail({ mx_hosts: [null, { verdict: 'PQ_HYBRID' }, ...mx] }))
    expect(rows).toHaveLength(10)
    expect(rows[0]).toEqual({ host: 'mx0.example.com', verdict: 'UNKNOWN', failure: null, notScanned: null, tls13: null, group: null })
    expect(mxRowsOf(mail({ mx_hosts: [{ host: 'a', verdict: 'UNKNOWN', failure: 'ZZZ', not_scanned: 'TIME', tls13: false, group: 'X25519' }] })))
      .toEqual([{ host: 'a', verdict: 'UNKNOWN', failure: 'ERROR', notScanned: 'TIME', tls13: false, group: 'X25519' }])
    expect(mxRowsOf(ssh({ mx_hosts: [{ host: 'a' }] }))).toEqual([])
  })
})

describe('dışa aktarım', () => {
  const t = (k, ...a) => (a.length ? `${k}(${a.join(',')})` : k)
  it('başlık + veri; bilinmeyen hücre boş, durum ölçüldü / ölçülemedi', () => {
    const out = protocolExportRows([
      ssh({ software: 'OpenSSH_9.9', pq_kex: ['mlkem768x25519-sha256'], weak: ['diffie-hellman-group1-sha1'] }),
      mail({ mail_verdict: 'UNKNOWN', status: 'ok', mail_failure: 'NO_MX' }),
      { host: 'tls', level: 'READY' },
    ], t)
    expect(out[0]).toHaveLength(10)
    expect(out).toHaveLength(3)
    const mailRow = out.find((r) => r[1] === 'example.com')
    expect(mailRow[2]).toBe('')
    expect(mailRow[4]).toBe('pqp.proto.f.NO_MX')
    expect(mailRow[9]).toBe('pqb.res.unmeasured')
    const sshRow = out.find((r) => r[1] === 'git.example.com')
    expect(sshRow.slice(5, 8)).toEqual(['OpenSSH_9.9', 'mlkem768x25519-sha256', 'diffie-hellman-group1-sha1'])
    expect(sshRow[9]).toBe('pqb.res.ok')
  })

  it('CSV: BOM, CRLF, formül koruması', () => {
    const csv = protocolCsv([['a', '=cmd()'], ['b', 'x,y']])
    expect(csv.charCodeAt(0)).toBe(0xFEFF)
    expect(csv.endsWith('\r\n')).toBe(true)
    expect(csv).toContain('\r\n')
    expect(csv).not.toMatch(/,=cmd/)
    expect(csv).toContain('"x,y"')
  })
})

describe('elle SSH denetimi', () => {
  it('düğme yalnız port 22 TCP / BANNER için (sunucunun kuralı)', () => {
    expect(sshPqEligible({ port: 22, protocol: 'TCP' })).toBe(true)
    expect(sshPqEligible({ port: '22', protocol: 'banner' })).toBe(true)
    expect(sshPqEligible({ port: 22 })).toBe(true)
    expect(sshPqEligible({ port: 22, protocol: '' })).toBe(false)
    expect(sshPqEligible({ port: 22, protocol: 'TLS' })).toBe(false)
    expect(sshPqEligible({ port: 22, protocol: 'UDP' })).toBe(false)
    expect(sshPqEligible({ port: 2222, protocol: 'TCP' })).toBe(false)
    expect(sshPqEligible(null)).toBe(false)
  })

  it('yanıt → ekran durumu', () => {
    expect(sshPqOutcome({ success: true, data: {} })).toBe('ok')
    expect(sshPqOutcome({ success: false, status: 405 })).toBe('unsupported')
    expect(sshPqOutcome({ success: false, status: 404, code: 'NOT_FOUND' })).toBe('unsupported')
    expect(sshPqOutcome({ success: false, status: 404 })).toBe('gone')
    expect(sshPqOutcome({ success: false, status: 429, code: 'PQC_SSH_BUSY' })).toBe('busy')
    expect(sshPqOutcome({ success: false, status: 429, code: 'RATE_LIMITED' })).toBe('limited')
    expect(sshPqOutcome({ success: false, status: 503, code: 'PQC_SSH_UNAVAILABLE' })).toBe('unavailable')
    expect(sshPqOutcome({ success: false, status: 400, code: 'PQC_SSH_NOT_SSH_PORT' })).toBe('notSsh')
    expect(sshPqOutcome({ success: false, status: 403 })).toBe('denied')
    expect(sshPqOutcome(null)).toBe('unsure')
    expect(sshPqOutcome({ success: false, status: 504 })).toBe('unsure')
    expect(sshPqOutcome({ success: false, code: 'REQUEST_TIMEOUT' })).toBe('unsure')
    expect(sshPqOutcome({ success: false, status: 500 })).toBe('failed')
  })
})
