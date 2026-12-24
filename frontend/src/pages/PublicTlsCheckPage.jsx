import { useCallback, useEffect, useId, useRef, useState } from 'react'
import { ExternalLink, Globe, LogIn, Search } from 'lucide-react'
import { Button } from '@/components/shadcn/button'
import { Input } from '@/components/shadcn/input'
import { Card } from '@/components/shadcn/card'
import { Checkbox } from '@/components/shadcn/checkbox'
import { useT, useLanguage } from '../i18n/index.jsx'
import { useBranding } from '../contexts/BrandingProvider.jsx'
import BrandLogo from '../components/BrandLogo.jsx'
import AlertBanner from '../components/ui/AlertBanner.jsx'
import { LoadingBlock, Spinner } from '../components/ui/Progress.jsx'
import SslCheckerPanel from '../components/SslCheckerPanel.jsx'
import PublicPqcSummary from '../components/pqc/PublicPqcSummary.jsx'
import {
  publicCheckHostFromSearch, publicCheckProxyFromSearch, fetchPublicTlsCheck, fetchPublicCheckConfig, fetchPublicPqcSummary,
} from './publicTlsCheckModel.js'

/**
 * Herkese açık SSL / TLS / PQC denetleyicisi (`/check`, oturum İSTEMEZ). Sunucu: `GET /api/public/tls-check?host=`
 * (yalnız public alan adları, port 443). Sonuç oturumlu SSL denetleyicisiyle AYNI bileşenle (`SslCheckerPanel`) çizilir —
 * kurallar tek yerde (sunucu + `sslModel.js`). Adres çubuğu `?host=` taşır: bağlantı paylaşılabilir, açılışta denetler.
 */
export default function PublicTlsCheckPage() {
  const t = useT()
  const { lang, toggle, pending } = useLanguage()
  const { get } = useBranding()
  const appName = get('app_name', 'SiteMonitor')
  const headingId = useId()
  const inputId = useId()
  const [host, setHost] = useState(() => publicCheckHostFromSearch(window.location.search) || '')
  const [state, setState] = useState({ loading: false, data: null, error: null })
  const [config, setConfig] = useState({ proxyAvailable: false, proxyAddress: null, apmLinks: [], apmName: null })
  const [viaProxy, setViaProxy] = useState(() => publicCheckProxyFromSearch(window.location.search))
  const proxyId = useId()
  const pqcHeadingId = useId()
  const ctrl = useRef(null)
  // Kurum kuantum geçişi özeti (2026-12-12): yalnız sayılar; okunamazsa "okunamadı" + yeniden dene, kapalı / eski
  // sunucuda yalnız Kuantum Geçişi sayfası bağlantısı.
  const [pqcSummary, setPqcSummary] = useState({ state: 'loading' })
  const pqcCtrl = useRef(null)

  const loadPqcSummary = useCallback(() => {
    pqcCtrl.current?.abort()
    const ac = new AbortController()
    pqcCtrl.current = ac
    setPqcSummary({ state: 'loading' })
    fetchPublicPqcSummary(ac.signal).then((r) => {
      if (ac.signal.aborted || r.state === 'aborted') return
      setPqcSummary(r)
    })
  }, [])

  useEffect(() => {
    const ac = new AbortController()
    fetchPublicCheckConfig(ac.signal).then((c) => { if (!ac.signal.aborted) setConfig(c) })
    loadPqcSummary()
    return () => { ac.abort(); pqcCtrl.current?.abort() }
  }, [loadPqcSummary])

  useEffect(() => {
    document.title = `${t('pcheck.title')} · ${appName}`
  }, [t, appName])

  const run = useCallback(async (target, proxy = false) => {
    const h = String(target || '').trim()
    if (!h) return
    ctrl.current?.abort()
    const ac = new AbortController()
    ctrl.current = ac
    const url = new URL(window.location.href)
    url.searchParams.set('host', h)
    if (proxy) url.searchParams.set('proxy', '1')
    else url.searchParams.delete('proxy')
    window.history.replaceState(window.history.state, '', url.pathname + url.search)
    setState((s) => ({ ...s, loading: true, error: null }))
    const res = await fetchPublicTlsCheck(h, lang, ac.signal, { proxy })
    if (ac.signal.aborted) return
    setState({ loading: false, data: res.data || null, error: res.error || null })
  }, [lang])

  useEffect(() => {
    const initial = publicCheckHostFromSearch(window.location.search)
    if (initial) run(initial, publicCheckProxyFromSearch(window.location.search))
    return () => ctrl.current?.abort()
    // yalnız açılışta
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [])

  const onSubmit = (e) => {
    e.preventDefault()
    run(host, viaProxy && config.proxyAvailable)
  }

  return (
    <div data-slot="public-check-page" className="relative isolate flex min-h-dvh flex-col overflow-x-hidden bg-background text-foreground">
      {/* Başlık (2026-12-24, mweb incelemesi): 360 px'te iki büyük düğme + ad satırı taşıyor, kök `overflow-x-hidden`
          "Giriş" düğmesini kesiyordu. Satır sarar; uygulama adı kesilmez (sarar); telefonda dil düğmesi yalnız simge
          (erişilebilir adı sr-only metin), giriş düğmesi kısa etiket. */}
      <header data-slot="pcheck-header" className="flex flex-wrap items-center justify-between gap-x-3 gap-y-2 px-4 py-3 sm:px-8 sm:py-5">
        <a href="/" data-slot="pcheck-brand" className="inline-flex min-h-10 min-w-0 items-center gap-2 rounded-md font-semibold tracking-tight outline-none focus-visible:ring-[3px] focus-visible:ring-ring/50">
          <BrandLogo status="ok" size={32} />
          <span data-slot="pcheck-app-name" className="min-w-0 text-left [overflow-wrap:anywhere]">{appName}</span>
        </a>
        <div className="ms-auto flex max-w-full flex-wrap items-center justify-end gap-1">
          <Button type="button" variant="ghost" size="lg" onClick={toggle} disabled={!!pending} data-slot="pcheck-lang"
            className="max-sm:w-10 max-sm:px-0 max-sm:has-[>svg]:px-0">
            {pending ? <Spinner size={16} inline label={t('nav.langLoading')} /> : <Globe aria-hidden="true" />}
            <span className="max-sm:sr-only">{lang === 'tr' ? 'English' : 'Türkçe'}</span>
          </Button>
          {/* Uzun uygulama adında geniş etiket de sarar (sabit 40 px değil, en az 40 px) — 640–760 px arasında taşmaz */}
          <Button asChild variant="outline" size="lg" className="h-auto min-h-10 max-w-full py-1.5 whitespace-normal max-sm:has-[>svg]:px-3">
            <a href="/" data-slot="pcheck-login">
              <LogIn aria-hidden="true" />
              {/* Erişilebilir ad görünen etiketten gelir (görünmeyen span display:none — ad ile etiket eşleşir) */}
              <span className="min-w-0 text-left [overflow-wrap:anywhere] max-sm:hidden">{t('pcheck.login', appName)}</span>
              <span className="sm:hidden">{t('pcheck.loginShort')}</span>
            </a>
          </Button>
        </div>
      </header>

      <main aria-labelledby={headingId} className="mx-auto flex w-full max-w-6xl flex-1 flex-col gap-5 px-4 pb-10 sm:px-8">
        <div className="flex flex-col gap-1">
          <h1 id={headingId} className="m-0 text-2xl font-semibold tracking-tight">{t('pcheck.title')}</h1>
          <p className="m-0 text-muted-foreground">{t('pcheck.subtitle')}</p>
        </div>

        {config.apmLinks.length > 0 && (
          <div data-slot="pcheck-apm">
          <AlertBanner tone="info" title={t('pcheck.apm.title', config.apmName || config.apmLinks[0].label)} className="mb-0"
            actions={(
              <Button asChild size="sm">
                <a href={config.apmLinks[0].url} target="_blank" rel="noopener noreferrer" data-slot="pcheck-apm-primary">
                  <ExternalLink aria-hidden="true" />{t('pcheck.apm.open', config.apmName || config.apmLinks[0].label)}
                </a>
              </Button>
            )}>
            <span>{t('pcheck.apm.body')} </span>
            <span className="font-mono">{config.apmLinks[0].url.replace(/^https?:\/\//, '')}</span>
            {config.apmLinks.length > 1 && (
              <span className="mt-1 block">
                {t(config.apmLinks.length === 2 ? 'pcheck.apm.other' : 'pcheck.apm.others')}{' '}
                {config.apmLinks.slice(1).map((l, i) => (
                  <span key={l.url}>
                    {i > 0 && ' · '}
                    <a href={l.url} target="_blank" rel="noopener noreferrer" className="underline underline-offset-2">{l.label}</a>
                  </span>
                ))}
              </span>
            )}
          </AlertBanner>
          </div>
        )}

        <Card className="p-4">
          <form onSubmit={onSubmit} className="flex flex-col gap-2 sm:flex-row sm:items-center" role="search">
            <label htmlFor={inputId} className="sr-only">{t('pcheck.placeholder')}</label>
            <Input id={inputId} value={host} onChange={(e) => setHost(e.target.value)} placeholder={t('pcheck.placeholder')}
              autoComplete="off" autoCapitalize="off" spellCheck={false} inputMode="url" maxLength={253} className="flex-1"
              data-slot="pcheck-input" />
            <Button type="submit" size="lg" disabled={state.loading || !host.trim()} data-slot="pcheck-submit">
              {state.loading ? <Spinner size={16} inline label={t('pcheck.checking')} /> : <Search aria-hidden="true" />}
              {t('pcheck.submit')}
            </Button>
          </form>
          {config.proxyAvailable && (
            <div className="mt-3 flex items-center gap-2">
              <Checkbox id={proxyId} checked={viaProxy} onCheckedChange={(v) => setViaProxy(v === true)} data-slot="pcheck-proxy" />
              <label htmlFor={proxyId} className="text-sm">
                {t('pcheck.proxy')} <span className="font-mono text-muted-foreground">{config.proxyAddress}</span>
              </label>
            </div>
          )}
          <p className="m-0 mt-2 text-xs text-muted-foreground">{t('pcheck.note')}</p>
        </Card>

        {state.error && (
          <div data-slot="pcheck-error">
            <AlertBanner tone="warning" title={t('pcheck.errorTitle')} className="mb-0">{state.error}</AlertBanner>
          </div>
        )}
        {state.loading && !state.data && <LoadingBlock label={t('pcheck.checking')} />}
        {state.data && (
          <SslCheckerPanel data={state.data} onRecheck={() => run(state.data.domain || host, state.data.via === 'proxy')}
            rechecking={state.loading} />
        )}
        <PublicPqcSummary summary={pqcSummary} onRetry={loadPqcSummary} headingId={pqcHeadingId} />
      </main>
    </div>
  )
}
