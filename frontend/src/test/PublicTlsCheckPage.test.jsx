import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, screen, fireEvent, waitFor } from './test-utils.jsx'

const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', async (orig) => withApiFallback(await orig()))

import PublicTlsCheckPage from '../pages/PublicTlsCheckPage.jsx'
import { BrandingProvider } from '../contexts/BrandingProvider.jsx'
import {
  isPublicCheckPath, publicCheckHostFromSearch, publicCheckProxyFromSearch, fetchPublicTlsCheck, fetchPublicCheckConfig,
  PUBLIC_CHECK_API, PUBLIC_CHECK_CONFIG_API,
} from '../pages/publicTlsCheckModel.js'
import { healthyPreview } from './helpers/sslPreviewFixture.js'

describe('publicTlsCheckModel', () => {
  it('yalnız /check (sondaki eğik çizgi serbest) public sayfadır', () => {
    expect(isPublicCheckPath('/check')).toBe(true)
    expect(isPublicCheckPath('/check/')).toBe(true)
    expect(isPublicCheckPath('/checks')).toBe(false)
    expect(isPublicCheckPath('/')).toBe(false)
  })

  it('?host= okunur ve kırpılır', () => {
    expect(publicCheckHostFromSearch('?host=%20example.com%20')).toBe('example.com')
    expect(publicCheckHostFromSearch('')).toBe('')
  })

  it('çerez göndermez, dili başlıkla iletir; sunucu iletisi ve ağ hatası ayrı', async () => {
    const ok = vi.fn().mockResolvedValue({ ok: true, json: async () => ({ success: true, data: { domain: 'example.com' } }) })
    expect(await fetchPublicTlsCheck('example.com', 'en', undefined, { fetchImpl: ok })).toEqual({ data: { domain: 'example.com' } })
    const [url, init] = ok.mock.calls[0]
    expect(url).toBe(`${PUBLIC_CHECK_API}?host=example.com`)
    expect(init.credentials).toBe('omit')
    expect(init.headers['X-Lang']).toBe('en')

    const denied = vi.fn().mockResolvedValue({ ok: false, json: async () => ({ success: false, error: 'yalnız public' }) })
    expect(await fetchPublicTlsCheck('x.example', 'tr', undefined, { fetchImpl: denied })).toEqual({ error: 'yalnız public' })

    const down = vi.fn().mockRejectedValue(new TypeError('network'))
    expect((await fetchPublicTlsCheck('x.example', 'tr', undefined, { fetchImpl: down })).error).toBeTruthy()
  })
})

describe('publicTlsCheckModel — proxy ve ayar', () => {
  it('?proxy=1 okunur ve isteğe &proxy=1 eklenir', async () => {
    expect(publicCheckProxyFromSearch('?host=a.example&proxy=1')).toBe(true)
    expect(publicCheckProxyFromSearch('?host=a.example')).toBe(false)
    const f = vi.fn().mockResolvedValue({ ok: true, json: async () => ({ success: true, data: {} }) })
    await fetchPublicTlsCheck('a.example', 'tr', undefined, { proxy: true, fetchImpl: f })
    expect(f.mock.calls[0][0]).toBe(`${PUBLIC_CHECK_API}?host=a.example&proxy=1`)
  })

  it('ayar: yalnız http(s) bağlantılar; okunamazsa boş ayar', async () => {
    const f = vi.fn().mockResolvedValue({ ok: true, json: async () => ({ data: {
      proxy_available: true, proxy_address: 'http://proxy.example.test:8080',
      apm_links: [{ label: 'APM prod', url: 'https://apm.example.test' }, { label: 'x', url: 'javascript:alert(1)' }],
    } }) })
    expect(await fetchPublicCheckConfig(undefined, f)).toEqual({
      proxyAvailable: true, proxyAddress: 'http://proxy.example.test:8080',
      apmLinks: [{ label: 'APM prod', url: 'https://apm.example.test' }], apmName: null,
    })
    expect(f.mock.calls[0][0]).toBe(PUBLIC_CHECK_CONFIG_API)
    const down = vi.fn().mockRejectedValue(new TypeError('network'))
    expect(await fetchPublicCheckConfig(undefined, down)).toEqual({ proxyAvailable: false, proxyAddress: null, apmLinks: [], apmName: null })
  })
})

describe('PublicTlsCheckPage', () => {
  let fetchSpy
  beforeEach(() => {
    window.history.replaceState({}, '', '/check')
    fetchSpy = vi.spyOn(globalThis, 'fetch').mockImplementation(async (url) => {
      if (String(url) === PUBLIC_CHECK_CONFIG_API) {
        return { ok: true, json: async () => ({ success: true, data: {
          proxy_available: true, proxy_address: 'http://proxy.example.test:8080', apm_name: 'APM',
          apm_links: [{ label: 'APM prod', url: 'https://apm-prod.example.test' }, { label: 'APM test', url: 'https://apm-test.example.test' }],
        } }) }
      }
      if (String(url).startsWith(PUBLIC_CHECK_API)) {
        return { ok: true, json: async () => ({ success: true, data: { ...healthyPreview, pq_key_exchange: 'SUPPORTED', chrome_p256_ca: 'OK' } }) }
      }
      return { ok: true, json: async () => ({}) }
    })
  })
  afterEach(() => {
    fetchSpy.mockRestore()
    window.history.replaceState({}, '', '/')
  })

  it('girilen adı denetler, adres çubuğuna ?host= yazar ve sonucu SSL paneliyle çizer', async () => {
    const { container } = render(<BrandingProvider><PublicTlsCheckPage /></BrandingProvider>)
    fireEvent.change(container.querySelector('[data-slot="pcheck-input"]'), { target: { value: 'example.com' } })
    fireEvent.click(container.querySelector('[data-slot="pcheck-submit"]'))
    await waitFor(() => expect(container.querySelector('[data-slot="ssl-panel"]')).not.toBeNull())
    expect(window.location.search).toBe('?host=example.com')
    // PQ sonucu kafada çip olarak (ayrıntı satırına inmeden görünür)
    expect(container.querySelector('[data-slot="ssl-fact-pq"]').dataset.status).toBe('ok')
    expect(fetchSpy.mock.calls.some(([u]) => String(u).startsWith(`${PUBLIC_CHECK_API}?host=example.com`))).toBe(true)
  })

  it('bilgi şeridi ilk bağlantıyı öne çıkarır; proxy seçilince istek &proxy=1 taşır', async () => {
    const { container } = render(<BrandingProvider><PublicTlsCheckPage /></BrandingProvider>)
    await waitFor(() => expect(container.querySelector('[data-slot="pcheck-apm"]')).not.toBeNull())
    expect(container.querySelector('[data-slot="pcheck-apm-primary"]').getAttribute('href')).toBe('https://apm-prod.example.test')
    expect(container.textContent).toContain('APM test')
    expect(container.querySelector('[data-slot="pcheck-apm"]').textContent).not.toContain('APM prod —')
    expect(container.querySelector('[data-slot="pcheck-login"]').getAttribute('href')).toBe('/')
    fireEvent.click(container.querySelector('[data-slot="pcheck-proxy"]'))
    fireEvent.change(container.querySelector('[data-slot="pcheck-input"]'), { target: { value: 'example.com' } })
    fireEvent.click(container.querySelector('[data-slot="pcheck-submit"]'))
    await waitFor(() => expect(fetchSpy.mock.calls.some(([u]) => String(u) === `${PUBLIC_CHECK_API}?host=example.com&proxy=1`)).toBe(true))
    expect(window.location.search).toBe('?host=example.com&proxy=1')
  })

  it('açılışta ?host= varsa kendiliğinden denetler', async () => {
    window.history.replaceState({}, '', '/check?host=example.com')
    const { container } = render(<BrandingProvider><PublicTlsCheckPage /></BrandingProvider>)
    await waitFor(() => expect(container.querySelector('[data-slot="ssl-panel"]')).not.toBeNull())
    expect(screen.getAllByRole('heading').length).toBeGreaterThan(0)
  })
})
