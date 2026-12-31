// Nabız gönderim örnekleri ve kullanım kılavuzu verisi — saf model kapısı (2026-12-25).
// Her örnek: anahtar başlıkta (URL'de asla), zaman aşımı ≤ 15 sn, yeniden deneme ≤ 3, işi düşürmez / bloklamaz,
// zamanlayıcı dosyalarında anahtar sabit değeri yok. Yanıt tablosu sunucunun gerçekten döndürdüğü durum + kod
// çiftlerine eşittir (Java kaynağı okunur).
import { describe, it, expect } from 'vitest'
import { readJavaMain } from './helpers/javaTable.js'
import {
  KEY_ENV, KEY_HEADER, RUN_ID_HEADER, EXIT_CODE_HEADER, PLACEHOLDER_URL, BODY_MAX_KB, RUN_ID_MAX,
  EXAMPLE_GROUPS, EXAMPLE_IDS, KEYLESS_EXAMPLES, DEFAULT_EXAMPLE, groupOfExample, normalizeExampleId,
  SIGNAL_METHODS, OPTIONAL_FIELDS, RESPONSE_FIELDS, RESPONSE_OPTIONAL_FIELDS, RESPONSE_OPTIONAL_TEXT, optionalFieldText, GUIDE_RESPONSES, guideResponseKey, EXAMPLE_PREF_BASE,
  buildExample, buildExamples, simplestExample, recommendedExample, firstSignalTest,
} from '../components/heartbeat/heartbeatExamplesModel.js'
import { PERSONAL_PREFIXES } from '../utils/personalStorage.js'

const URL = 'https://mon.example.com/api/public/heartbeat/hb_AbCdEfGhIjKlMnOpQrStUv'
const LANGS = ['tr', 'en']

/** Kimlik → zaman aşımı deseni (bağlantı + toplam ≤ 10–15 sn). */
const TIMEOUT = {
  bash: /-m 10\b/, wget: /-T 10\b/, wrapper: /-m 10\b/,
  powershell: /-TimeoutSec 10\b/, pwsh7: /TimeoutSec = 10\b/, cmd: /-m 10\b/, taskScheduler: /-TimeoutSec 10\b/,
  python: /timeout=10\b/, pythonRequests: /timeout=\(5, 10\)/, node: /AbortSignal\.timeout\(10_000\)/,
  java: /\.timeout\(Duration\.ofSeconds\(10\)\)/, csharp: /TimeSpan\.FromSeconds\(10\)/,
  go: /Timeout:\s*10 \* time\.Second/, php: /CURLOPT_TIMEOUT\s*=>\s*10\b/, ruby: /read_timeout:\s*10\b/,
  cron: /-m 10\b/, systemd: /-m 10\b/, kubernetes: /-m 10\b/, jenkins: /-m 10\b/, gitlab: /-m 10\b/,
  github: /-m 10\b/, ansible: /timeout:\s*10\b/, docker: /-m 10\b/,
}

const YAML_EXAMPLES = ['kubernetes', 'gitlab', 'github', 'ansible', 'docker']

describe('nabız örnek kataloğu', () => {
  it('her grup boş değil, kimlikler tekil, varsayılan katalogda', () => {
    expect(EXAMPLE_GROUPS.map((g) => g.id)).toEqual(['shell', 'windows', 'languages', 'schedulers'])
    for (const g of EXAMPLE_GROUPS) expect(g.examples.length).toBeGreaterThan(0)
    expect(new Set(EXAMPLE_IDS).size).toBe(EXAMPLE_IDS.length)
    expect(EXAMPLE_IDS.length).toBeGreaterThanOrEqual(20)
    expect(EXAMPLE_IDS).toContain(DEFAULT_EXAMPLE)
    for (const id of KEYLESS_EXAMPLES) expect(EXAMPLE_IDS).toContain(id)
    expect(Object.keys(TIMEOUT).sort()).toEqual([...EXAMPLE_IDS].sort())
  })

  it('grup ve kimlik doğrulama', () => {
    expect(groupOfExample('pwsh7')).toBe('windows')
    expect(groupOfExample('github')).toBe('schedulers')
    expect(groupOfExample('nope')).toBeNull()
    expect(normalizeExampleId('go')).toBe('go')
    expect(normalizeExampleId('nope')).toBe(DEFAULT_EXAMPLE)
    expect(normalizeExampleId(null)).toBe(DEFAULT_EXAMPLE)
    expect(normalizeExampleId({})).toBe(DEFAULT_EXAMPLE)
  })

  it('son seçim kişisel depolama ailesinde (çıkışta silinir)', () => {
    expect(PERSONAL_PREFIXES.some((p) => EXAMPLE_PREF_BASE.startsWith(p))).toBe(true)
  })

  it('bilinmeyen kimlik varsayılan örneği verir', () => {
    expect(buildExample('nope', { pingUrl: URL })).toBe(buildExample(DEFAULT_EXAMPLE, { pingUrl: URL }))
  })

  for (const lang of LANGS) {
    describe(`örnekler (${lang})`, () => {
      const all = buildExamples(URL, null, lang)

      it('her örnek üretilir ve izlemenin adresini kullanır', () => {
        expect(Object.keys(all).sort()).toEqual([...EXAMPLE_IDS].sort())
        for (const id of EXAMPLE_IDS) {
          expect(all[id], id).toBeTruthy()
          expect(all[id], id).toContain(URL)
          expect(all[id], id).not.toContain('[object Object]')
        }
      })

      it('anahtar başlıkta, URL\'de asla', () => {
        for (const id of EXAMPLE_IDS) {
          const code = all[id]
          expect(code, id).toContain(KEY_HEADER)
          expect(code, id).not.toMatch(/hbk_/)
          // Bir sorgu dizesinde anahtar / belirteç yok.
          expect(code, id).not.toMatch(/heartbeat\/[^\s"'`]*\?[^\s"'`]*(key|token|secret)/i)
        }
      })

      it('yalnız bilinen sonekler: başarı (yok / /success), /start, /fail', () => {
        const base = URL.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
        const re = new RegExp(`${base}(/[A-Za-z]+)?`, 'g')
        for (const id of EXAMPLE_IDS) {
          for (const m of all[id].matchAll(re)) {
            expect(['', '/start', '/fail', '/success'], `${id}: ${m[0]}`).toContain(m[1] ?? '')
          }
          // Değişkene alınmış adresle yazılan sonekler de aynı kümeden.
          for (const m of all[id].matchAll(/\}?\/(start|fail|success|ping|done|ok)\b(?=["'`\s)])/g)) {
            expect(['start', 'fail', 'success'], `${id}: ${m[0]}`).toContain(m[1])
          }
        }
      })

      it('zaman aşımı her örnekte sınırlı', () => {
        for (const id of EXAMPLE_IDS) expect(all[id], id).toMatch(TIMEOUT[id])
        for (const id of EXAMPLE_IDS) {
          for (const m of all[id].matchAll(/(?:-m|--max-time|TimeoutSec\s*=?|-T|timeout=)\s*(\d+)/g)) {
            expect(Number(m[1]), `${id}: ${m[0]}`).toBeLessThanOrEqual(15)
          }
        }
      })

      it('yeniden deneme en çok 3', () => {
        for (const id of EXAMPLE_IDS) {
          for (const m of all[id].matchAll(/(?:--retry|--tries=|MaximumRetryCount\s*=?|retries:|total=)\s*(\d+)/g)) {
            expect(Number(m[1]), `${id}: ${m[0]}`).toBeLessThanOrEqual(3)
          }
        }
      })

      it('asıl işi düşürmez / bloklamaz', () => {
        const nonBlocking = {
          bash: /\|\| true/, wget: /\|\| true/, wrapper: /\|\| true/, cron: /\|\| true/, docker: /\|\| true/,
          kubernetes: /\|\| true/, jenkins: /\|\| true/, gitlab: /\|\| true/,
          github: /continue-on-error: true/,
          systemd: /^-|ExecStart(Pre|Post)=-/m, cmd: /exit \/b 0|>nul 2>&1/i,
          powershell: /catch|SilentlyContinue/, pwsh7: /catch|SilentlyContinue/, taskScheduler: /catch|SilentlyContinue/,
          python: /except/, pythonRequests: /except/, node: /catch/, java: /catch/, csharp: /catch/,
          go: /if err != nil|_ =|err == nil/, php: /@|curl_exec/, ruby: /rescue/, ansible: /ignore_errors:\s*true|failed_when:\s*false/,
        }
        for (const id of EXAMPLE_IDS) expect(all[id], id).toMatch(nonBlocking[id])
      })

      it('zamanlayıcı / iş akışı dosyalarında anahtar sabiti yok, verilen anahtar gömülmez', () => {
        const withKey = buildExamples(URL, 'hbk_SECRET123', lang)
        for (const id of KEYLESS_EXAMPLES) {
          expect(withKey[id], id).not.toContain('hbk_SECRET123')
          expect(withKey[id], id).toBe(all[id])
        }
        for (const id of EXAMPLE_IDS.filter((x) => !KEYLESS_EXAMPLES.includes(x))) {
          expect(withKey[id], id).toContain('hbk_SECRET123')
          // Gömülen anahtar da yalnız başlıkta.
          expect(withKey[id], id).not.toMatch(/heartbeat\/[^\s"'`]*hbk_/)
        }
      })

      it('anahtarsız örnekler ortam değişkeni / gizli dosya kullanır', () => {
        for (const id of EXAMPLE_IDS.filter((x) => !KEYLESS_EXAMPLES.includes(x))) {
          expect(all[id], id).toContain(KEY_ENV)
        }
        for (const id of KEYLESS_EXAMPLES) {
          expect(all[id], id).toMatch(new RegExp(`${KEY_ENV}|secret|/etc/sitemonitor/hb\\.key|sm_heartbeat_key|hb\\.key`, 'i'))
        }
      })

      it('YAML örneklerinde ": " içeren düz değer yok (blok metni kullanılır)', () => {
        for (const id of YAML_EXAMPLES) {
          for (const raw of all[id].split('\n')) {
            const line = raw.replace(/\s+#.*$/, '')
            const m = line.match(/^\s*(?:-\s+)?[A-Za-z_][\w.-]*:\s+(.*)$/)
            if (!m) continue
            const value = m[1].trim()
            if (!value || /^[|>]/.test(value) || /^["'[{]/.test(value)) continue
            expect(value, `${id}: ${raw}`).not.toMatch(/: /)
          }
          // Liste öğesi olarak yazılmış düz komutlar da ": " taşımaz.
          for (const raw of all[id].split('\n')) {
            const m = raw.match(/^\s*-\s+([^|>"'\s].*)$/)
            if (!m || /^[A-Za-z_][\w.-]*:\s/.test(m[1])) continue
            expect(m[1], `${id}: ${raw}`).not.toMatch(/: /)
          }
        }
      })

      it('üç sinyali destekleyen örnekler başlangıç ve hata da gönderir', () => {
        for (const id of ['wrapper', 'powershell', 'pwsh7', 'python', 'node', 'java', 'csharp', 'go']) {
          expect(all[id], id).toMatch(/\/start/)
          expect(all[id], id).toMatch(/\/fail|EXIT_CODE|Exit-Code|exit_code/i)
        }
      })

      it('yer tutucu adres yalnız izleme yokken', () => {
        const anon = buildExamples('', null, lang)
        for (const id of EXAMPLE_IDS) expect(anon[id], id).toContain(PLACEHOLDER_URL)
        expect(buildExamples('   ', null, lang).bash).toContain(PLACEHOLDER_URL)
      })
    })
  }

  describe('Windows ve Node örneklerinin çalışma kuralları (inceleme 2026-12-25)', () => {
    /** `& <iş>.ps1` satırı `try {` ile `} catch {` arasında; catch hata iletisini alır ve /fail'e gider; iş kodu korunur. */
    function jobInsideTry(code) {
      const lines = code.split('\n')
      const job = lines.findIndex((l) => /^\s*&\s+\S+\.ps1\s*$/.test(l))
      const tryAt = lines.findIndex((l) => /^try \{\s*$/.test(l))
      const catchAt = lines.findIndex((l) => /^\} catch \{\s*$/.test(l))
      return { lines, job, tryAt, catchAt }
    }

    for (const lang of LANGS) {
      for (const id of ['pwsh7', 'taskScheduler']) {
        it(`${id} (${lang}): iş hata fırlatırsa /fail iletisiyle gider, işin çıkış kodu korunur`, () => {
          const code = buildExample(id, { pingUrl: URL, lang })
          const { lines, job, tryAt, catchAt } = jobInsideTry(code)
          expect(job, code).toBeGreaterThan(-1)
          expect(tryAt, code).toBeGreaterThan(-1)
          expect(catchAt, code).toBeGreaterThan(job)
          expect(tryAt).toBeLessThan(job)
          const catchBody = lines.slice(catchAt + 1, catchAt + 4).join('\n')
          expect(catchBody).toMatch(/\$rc = 1/)
          expect(catchBody).toMatch(/\$msg = .*Exception\.Message/)
          expect(code).toMatch(/\$suffix = if \(\$rc -eq 0\) \{ '' \} else \{ '\/fail' \}/)
          expect(code).toMatch(/\$url \+ \$suffix/)
          // ileti gövde sınırının altında kısaltılır
          expect(code).toMatch(/Min\(2000, \$msg\.Length\)/)
          expect(code).toMatch(/exit \$rc$/m)
          // son sinyal de try / catch içinde: ping hatası işi düşürmez
          expect(code).toMatch(/try \{ Invoke-RestMethod @\w+[^\n]*\} catch \{ \}/)
        })
      }

      it(`taskScheduler (${lang}): powershell.exe (5.1) ile koşar, TLS 1.2 açıkça açılır`, () => {
        const code = buildExample('taskScheduler', { pingUrl: URL, lang })
        expect(code).toMatch(/powershell\.exe/)
        expect(code).toContain('[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12')
        // TLS satırı ilk istekten önce
        expect(code.indexOf('Tls12')).toBeLessThan(code.indexOf('Invoke-RestMethod'))
        // PS 5.1 örneğiyle aynı satır
        expect(buildExample('powershell', { pingUrl: URL, lang })).toContain('[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12')
      })

      it(`node (${lang}): en üst düzeyde await için .mjs (ES modülü) söylenir`, () => {
        const code = buildExample('node', { pingUrl: URL, lang })
        expect(code).toMatch(/^await heartbeat\('\/start'/m)
        expect(code.split('\n')[0]).toMatch(/\.mjs/)
        expect(code.split('\n')[0]).toMatch(lang === 'en' ? /ES module/ : /ES modülü/)
      })
    }
  })

  it('yorumlar arayüz dilinde', () => {
    expect(buildExample('bash', { pingUrl: URL, lang: 'tr' })).toMatch(/En basit/)
    expect(buildExample('bash', { pingUrl: URL, lang: 'en' })).toMatch(/Simplest/)
  })
})

describe('kısa kalıplar', () => {
  it('en basit: tek satır, ortam değişkeni, işi düşürmez', () => {
    const s = simplestExample(URL)
    expect(s.split('\n')).toHaveLength(1)
    expect(s).toContain(`${KEY_HEADER}: \${${KEY_ENV}}`)
    expect(s).toContain(URL)
    expect(s).toMatch(/\|\| true$/)
    expect(simplestExample('')).toContain(PLACEHOLDER_URL)
  })

  it('önerilen: başlangıç + çıkış kodu + çalıştırma kimliği, işin kodunu korur', () => {
    for (const lang of LANGS) {
      const r = recommendedExample(URL, lang)
      expect(r).toContain('"$URL/start"')
      expect(r).toContain(RUN_ID_HEADER)
      expect(r).toContain(EXIT_CODE_HEADER)
      expect(r).toMatch(/exit \$rc$/)
      expect(r).not.toMatch(/hbk_/)
    }
  })

  it('ilk sinyal denemesi yanıtı gösterir, yeniden denemez', () => {
    const t = firstSignalTest(URL)
    expect(t).toMatch(/^curl -i /)
    expect(t).not.toMatch(/--retry/)
    expect(t).toMatch(/-m 10\b/)
    expect(t).toContain(KEY_HEADER)
  })
})

describe('kılavuz verisi sunucuyla aynı', () => {
  const ingest = readJavaMain('service/heartbeat/HeartbeatIngestService.java')
  const ctl = readJavaMain('controller/HeartbeatPingController.java')

  /** Java sabitlerini (CODE_X = "…") çözer. */
  function constants(src) {
    const map = {}
    for (const m of src.matchAll(/(CODE_[A-Z_]+)\s*=\s*"([A-Z_]+)"/g)) map[m[1]] = m[2]
    return map
  }

  /** Sunucunun döndürdüğü (durum, kod) çiftleri: Refusal + controller error(...). */
  function javaResponses() {
    const consts = constants(ingest)
    const out = new Set()
    const resolve = (tok) => {
      const t = tok.trim().replace(/^HeartbeatIngestService\./, '')
      if (t.startsWith('"')) return t.replaceAll('"', '')
      return consts[t] ?? null
    }
    for (const m of ingest.matchAll(/new Refusal\((\d{3}),\s*([A-Za-z_."]+)/g)) {
      const c = resolve(m[2]); if (c) out.add(`${m[1]} ${c}`)
    }
    for (const m of ctl.matchAll(/error\((\d{3}),\s*([A-Za-z_."]+)/g)) {
      const c = resolve(m[2]); if (c) out.add(`${m[1]} ${c}`)
    }
    return out
  }

  it('her sunucu yanıtı kılavuz tablosunda, tabloda uydurma satır yok', () => {
    const java = javaResponses()
    expect(java.size).toBeGreaterThanOrEqual(10)
    const guide = new Set(GUIDE_RESPONSES.filter((r) => r.code).map((r) => `${r.status} ${r.code}`))
    expect([...guide].sort()).toEqual([...java].sort())
  })

  it('genel hata kodlarının tamamı kılavuzda', () => {
    const m = ingest.match(/PUBLIC_ERROR_CODES\s*=\s*List\.of\(([^)]*)\)/)
    expect(m).toBeTruthy()
    const consts = constants(ingest)
    const codes = m[1].split(',').map((s) => consts[s.trim()]).filter(Boolean)
    expect(codes.length).toBeGreaterThanOrEqual(6)
    const guideCodes = GUIDE_RESPONSES.map((r) => r.code)
    for (const c of codes) expect(guideCodes, c).toContain(c)
  })

  it('başarılı yanıt alanları sunucunun Accepted.body alanlarıyla aynı sırada', () => {
    const body = ingest.match(/record Accepted[\s\S]*?body\(\)\s*\{([\s\S]*?)return m;/)
    expect(body).toBeTruthy()
    // Her zaman yazılan alanlar RESPONSE_FIELDS; yalnız koşulla (`if (…) m.put`) yazılanlar RESPONSE_OPTIONAL_FIELDS.
    const lines = body[1].split('\n').filter((l) => /m\.put\("([a-z_]+)"/.test(l))
    const key = (l) => l.match(/m\.put\("([a-z_]+)"/)[1]
    expect(RESPONSE_FIELDS).toEqual(lines.filter((l) => !/\bif\s*\(/.test(l)).map(key))
    expect(RESPONSE_OPTIONAL_FIELDS).toEqual(lines.filter((l) => /\bif\s*\(/.test(l)).map(key))
  })

  it('her isteğe bağlı yanıt alanının kendi açıklaması var (evaluated_as gerekçe metnini almaz)', () => {
    for (const f of RESPONSE_OPTIONAL_FIELDS) {
      expect(RESPONSE_OPTIONAL_TEXT[f], f).toBeTruthy()
      expect(optionalFieldText(f)).toBe(RESPONSE_OPTIONAL_TEXT[f])
    }
    expect(optionalFieldText('evaluated_as')).not.toBe(optionalFieldText('reason'))
    expect(optionalFieldText('bilinmeyen')).toBe('hbm.guide.resp.optionalField')
  })

  it('başlık adları, gövde sınırı ve çalıştırma kimliği sınırı sunucuyla aynı', () => {
    expect(ctl).toContain(`HEADER_KEY = "${KEY_HEADER}"`)
    expect(ctl).toContain(`HEADER_RUN_ID = "${RUN_ID_HEADER}"`)
    expect(ctl).toContain(`HEADER_EXIT_CODE = "${EXIT_CODE_HEADER}"`)
    expect(ctl).toMatch(new RegExp(`BODY_MAX\\s*=\\s*${BODY_MAX_KB}\\s*\\*\\s*1024`))
    expect(ingest).toMatch(new RegExp(`RUN_ID_MAX\\s*=\\s*${RUN_ID_MAX};`))
  })

  it('sinyaller ve isteğe bağlı alanlar', () => {
    expect(SIGNAL_METHODS.map((s) => s.suffix)).toEqual(['/start', '', '/fail'])
    expect(OPTIONAL_FIELDS.map((f) => f.json)).toEqual(['run_id', 'exit_code', 'message'])
    expect(ingest).toMatch(/"run_id"/)
    expect(ingest).toMatch(/"exit_code"/)
    expect(ingest).toMatch(/"message"/)
  })

  it('yanıt satırı i18n anahtarı', () => {
    expect(guideResponseKey({ status: 200, code: null })).toBe('hbm.guide.resp.OK')
    expect(guideResponseKey({ status: 401, code: 'HEARTBEAT_UNAUTHORIZED' })).toBe('hbm.guide.resp.HEARTBEAT_UNAUTHORIZED')
    expect(guideResponseKey(null)).toBe('hbm.guide.resp.OK')
  })
})
