import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import fs from 'node:fs'
import path from 'node:path'
import { render, fireEvent, waitFor } from './test-utils.jsx'

const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', async (orig) => withApiFallback(await orig()))

import PublicTlsCheckPage from '../pages/PublicTlsCheckPage.jsx'
import { BrandingProvider } from '../contexts/BrandingProvider.jsx'
import { TR } from '../i18n/tr.js'
import { EN } from '../i18n/en.js'
import {
  PUBLIC_CHECK_API, PUBLIC_CHECK_CONFIG_API, PUBLIC_PQC_SUMMARY_API, PQC_SUMMARY_LEVELS, QUANTUM_TAB_HREF,
  fetchPublicPqcSummary, normalizePqcSummary,
} from '../pages/publicTlsCheckModel.js'
import { healthyPreview } from './helpers/sslPreviewFixture.js'

/**
 * /check sayfasından kuantum geçişi verilerine erişim (2026-12-12, kullanıcı isteği): (1) denetlenen adın kuantum
 * hazırlık kartı, (2) oturumlu Kuantum Geçişi sayfasına bağlantı, (3) oturumsuz kurum özeti (yalnız sayılar).
 * Bilinmeyen / okunamayan ASLA sıfır ya da yeşil değildir; eski sunucuda / kapalı özellikte sayı çizilmez.
 */
const JAVA = path.resolve(__dirname, '../../../backend/src/main/java/com/sitemonitor/controller/PublicPqcSummaryController.java')

const SUMMARY = { deadline: '2027-03-15', days_left: 92, total: 12,
  levels: { CRITICAL: 3, RISK: 4, PARTIAL: 0, READY: 2, UNKNOWN: 3 }, generated_at: '2026-12-12T10:00:00Z' }

const resp = (status, body, { badJson = false } = {}) => ({
  ok: status >= 200 && status < 300, status,
  json: async () => { if (badJson) throw new SyntaxError('Unexpected token <'); return body },
})

describe('kurum kuantum özeti modeli', () => {
  it('seviye listesi Java PublicPqcSummaryController.LEVELS ile aynı sırada; her biri için TR + EN kısa ad', () => {
    const src = fs.readFileSync(JAVA, 'utf8')
    const m = src.match(/List<String> LEVELS = List\.of\(([^;]*)\);/)
    expect(m).toBeTruthy()
    const ids = m[1].split(',').map((s) => s.trim().replace(/^PqcReadiness\./, ''))
    expect(ids).toEqual(PQC_SUMMARY_LEVELS)
    for (const dict of [TR, EN]) for (const l of PQC_SUMMARY_LEVELS) expect(dict[`pqc.short.${l}`], l).toBeTruthy()
  })

  it('normalize: beş seviye ve toplam sayı olmalı; eksik / negatif / yabancı → null', () => {
    expect(normalizePqcSummary(SUMMARY)).toEqual({ deadline: '2027-03-15', daysLeft: 92, total: 12, levels: SUMMARY.levels })
    expect(normalizePqcSummary({ ...SUMMARY, levels: { CRITICAL: 1 } })).toBeNull()
    expect(normalizePqcSummary({ ...SUMMARY, levels: { ...SUMMARY.levels, READY: -1 } })).toBeNull()
    expect(normalizePqcSummary({ ...SUMMARY, total: '12' })).toBeNull()
    expect(normalizePqcSummary(null)).toBeNull()
    expect(normalizePqcSummary({ ...SUMMARY, days_left: null }).daysLeft).toBeNull()
  })

  it('durumlar: 200 → ok; 404 / 401 / 405 / tanınmayan gövde → hidden; 503 / ağ / süre sınırı → failed; iptal → aborted', async () => {
    const call = (r, opts = {}) => fetchPublicPqcSummary(opts.signal, { fetchImpl: vi.fn().mockImplementation(r), timeoutMs: opts.timeoutMs })
    const ok = vi.fn().mockResolvedValue(resp(200, { success: true, data: SUMMARY }))
    expect(await fetchPublicPqcSummary(undefined, { fetchImpl: ok })).toEqual({ state: 'ok', data: normalizePqcSummary(SUMMARY) })
    const [url, init] = ok.mock.calls[0]
    expect(url).toBe(PUBLIC_PQC_SUMMARY_API)
    expect(init.credentials).toBe('omit')
    for (const st of [404, 401, 403, 405]) expect((await call(async () => resp(st, { success: false }))).state, String(st)).toBe('hidden')
    expect((await call(async () => resp(200, null, { badJson: true }))).state).toBe('hidden')   // eski sunucu: index.html
    expect((await call(async () => resp(200, { success: true, data: { levels: {} } }))).state).toBe('hidden')
    expect((await call(async () => resp(503, { success: false, code: 'PQC_SUMMARY_UNAVAILABLE' }))).state).toBe('failed')
    expect((await call(async () => resp(429, {}))).state).toBe('failed')
    expect((await call(async () => { throw new TypeError('network') })).state).toBe('failed')
    const never = (u, init) => new Promise((_, reject) => init.signal.addEventListener('abort', () => reject(init.signal.reason)))
    expect((await call(never, { timeoutMs: 20 })).state).toBe('failed')
    const ac = new AbortController()
    const p = call(never, { signal: ac.signal, timeoutMs: 5000 })
    ac.abort()
    expect((await p).state).toBe('aborted')
  })
})

describe('/check sayfası — kuantum kartı, bağlantı ve kurum özeti', () => {
  let fetchSpy
  let summaryAnswer
  let checkData

  beforeEach(() => {
    window.history.replaceState({}, '', '/check')
    summaryAnswer = async () => resp(200, { success: true, data: SUMMARY })
    checkData = { ...healthyPreview, pq_key_exchange: 'SUPPORTED', chrome_p256_ca: 'AFFECTED', tls13_supported: true,
      pqc_level: 'CRITICAL', pqc_reasons: ['CHROME_P256_CA'] }
    fetchSpy = vi.spyOn(globalThis, 'fetch').mockImplementation(async (url) => {
      const u = String(url)
      if (u === PUBLIC_CHECK_CONFIG_API) return resp(200, { success: true, data: {} })
      if (u === PUBLIC_PQC_SUMMARY_API) return summaryAnswer()
      if (u.startsWith(PUBLIC_CHECK_API)) return resp(200, { success: true, data: checkData })
      return resp(200, {})
    })
  })
  afterEach(() => {
    fetchSpy.mockRestore()
    window.history.replaceState({}, '', '/')
  })

  const page = () => render(<BrandingProvider><PublicTlsCheckPage /></BrandingProvider>)
  const tile = (c, level) => c.querySelector(`[data-slot="pcheck-pqc-tile"][data-level="${level}"]`)

  it('özet: kalan gün, ağ toplamı ve beş kutucuk; yalnız READY (> 0) yeşil, BİLİNMİYOR ve sıfır nötr', async () => {
    const { container } = page()
    await waitFor(() => expect(container.querySelector('[data-slot="pcheck-pqc"]').dataset.state).toBe('ok'))
    expect(container.querySelectorAll('[data-slot="pcheck-pqc-tile"]')).toHaveLength(5)
    expect(tile(container, 'CRITICAL').dataset.count).toBe('3')
    expect(tile(container, 'READY').className).toMatch(/text-success/)
    expect(tile(container, 'UNKNOWN').className).not.toMatch(/success|destructive|warning|orange/)
    expect(tile(container, 'PARTIAL').dataset.count).toBe('0')
    expect(tile(container, 'PARTIAL').className).not.toMatch(/success|warning/)
    expect(container.querySelector('[data-slot="pcheck-pqc-days"]').textContent).toMatch(/92/)
    expect(container.querySelector('[data-slot="pcheck-pqc-total"]').textContent).toMatch(/12/)
    expect(fetchSpy.mock.calls.find(([u]) => String(u) === PUBLIC_PQC_SUMMARY_API)[1].credentials).toBe('omit')
  })

  it('ekran okuyucu: kutucuk metni li aria-label değil sr-only metin (VoiceOver okur); 1 sertifikada tekil EN biçim', async () => {
    summaryAnswer = async () => resp(200, { success: true, data: { ...SUMMARY, levels: { ...SUMMARY.levels, READY: 1 } } })
    const { container } = page()
    await waitFor(() => expect(container.querySelector('[data-slot="pcheck-pqc"]').dataset.state).toBe('ok'))
    const crit = tile(container, 'CRITICAL')
    expect(crit.hasAttribute('aria-label')).toBe(false)
    const sr = (el) => el.querySelector('[data-slot="pcheck-pqc-tile-sr"]')
    expect(sr(crit).className).toMatch(/sr-only/)
    expect(sr(crit).hasAttribute('aria-hidden')).toBe(false)
    expect(sr(crit).textContent).toMatch(/3 certificates$/)
    expect(sr(tile(container, 'READY')).textContent).toMatch(/1 certificate$/)
  })

  it('Kuantum Geçişi sayfası bağlantısı: /?tab=quantum, aynı sekme; özet gizliyken de görünür', async () => {
    summaryAnswer = async () => resp(404, { success: false, code: 'PQC_SUMMARY_DISABLED' })
    const { container } = page()
    await waitFor(() => expect(container.querySelector('[data-slot="pcheck-pqc"]').dataset.state).toBe('hidden'))
    const a = container.querySelector('[data-slot="pcheck-pqc-open"]')
    expect(a.getAttribute('href')).toBe(QUANTUM_TAB_HREF)
    expect(QUANTUM_TAB_HREF).toBe('/?tab=quantum')
    expect(a.getAttribute('target')).toBeNull()
    expect(container.querySelector('[data-slot="pcheck-pqc-tile"]')).toBeNull()
    expect(container.querySelector('[data-slot="pcheck-pqc-days"]')).toBeNull()
  })

  it('eski sunucu (uç yok → 401): sayı çizilmez, bağlantı kalır', async () => {
    summaryAnswer = async () => resp(401, { success: false, error: 'Unauthorized' })
    const { container } = page()
    await waitFor(() => expect(container.querySelector('[data-slot="pcheck-pqc"]').dataset.state).toBe('hidden'))
    expect(container.querySelector('[data-slot="pcheck-pqc-tile"]')).toBeNull()
    expect(container.querySelector('[data-slot="pcheck-pqc-open"]')).not.toBeNull()
  })

  it('okuma hatası (503): "okunamadı" + yeniden dene; asla sıfır kutucuk; yeniden dene başarılı olunca sayılar', async () => {
    summaryAnswer = async () => resp(503, { success: false, code: 'PQC_SUMMARY_UNAVAILABLE' })
    const { container } = page()
    await waitFor(() => expect(container.querySelector('[data-slot="pcheck-pqc"]').dataset.state).toBe('failed'))
    expect(container.querySelector('[data-slot="pcheck-pqc-failed"]')).not.toBeNull()
    expect(container.querySelector('[data-slot="pcheck-pqc-tile"]')).toBeNull()
    summaryAnswer = async () => resp(200, { success: true, data: SUMMARY })
    fireEvent.click(container.querySelector('[data-slot="pcheck-pqc-retry"]'))
    await waitFor(() => expect(container.querySelector('[data-slot="pcheck-pqc"]').dataset.state).toBe('ok'))
    expect(tile(container, 'RISK').dataset.count).toBe('4')
  })

  it('denetim sonucu: sunucu pqc_level gönderince kuantum hazırlık kartı çizilir', async () => {
    window.history.replaceState({}, '', '/check?host=example.com')
    const { container } = page()
    await waitFor(() => expect(container.querySelector('[data-slot="ssl-panel"]')).not.toBeNull())
    const card = container.querySelector('[data-slot="pqc-ssl-card"]')
    expect(card).not.toBeNull()
    expect(card.dataset.level).toBe('CRITICAL')
    expect(container.querySelector('[data-slot="pqc-ssl-reason"][data-code="CHROME_P256_CA"]')).not.toBeNull()
  })

  it('eski sunucu (pqc_level yok): kuantum hazırlık kartı çizilmez', async () => {
    checkData = { ...healthyPreview }
    window.history.replaceState({}, '', '/check?host=example.com')
    const { container } = page()
    await waitFor(() => expect(container.querySelector('[data-slot="ssl-panel"]')).not.toBeNull())
    expect(container.querySelector('[data-slot="pqc-ssl-card"]')).toBeNull()
  })
})
