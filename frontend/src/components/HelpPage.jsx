import { useDeferredValue, useEffect, useMemo, useRef, useState } from 'react'
import { useAppVersion } from '../contexts/BrandingProvider.jsx'
import ReactMarkdown from 'react-markdown'
import remarkGfm from 'remark-gfm'
import { useT, useLanguage } from '../i18n/index.jsx'
import { slugify, parseToc } from '../utils/mdToc.js'
import { focusProgrammatically } from '../utils/pageFocus.js'
import BrandLogo from './BrandLogo.jsx'
import SegmentedControl from './ui/SegmentedControl.jsx'
import ReleaseNotesPanel from './ReleaseNotesPanel.jsx'
import { readUrlParam, useUrlQuerySync } from '../hooks/useUrlQuerySync.js'
import { buildGuideIndex, filterGuideByAudience, searchGuide, MAX_QUERY_CHARS } from './help/helpGuideModel.js'
import { BookOpen, Sparkles, Compass, Search, X } from 'lucide-react'
import whitepaperTr from '../assets/whitepaper.md?raw'
import whitepaperEn from '../assets/whitepaper.en.md?raw'
import { Button } from '@/components/shadcn/button'
import { InputGroup, InputGroupAddon, InputGroupButton, InputGroupInput } from '@/components/shadcn/input-group'

/**
 * Kılavuz dile göre seçilir — monitorGuides.js'teki {tr, en} deseniyle aynı.
 * PDF'ler `frontend/scripts/gen-whitepaper-pdf.mjs` ile aynı markdown'dan üretilir;
 * whitepaper-pdf-freshness.test.jsx kaynak ile PDF'in ayrışmasını engeller.
 */
const GUIDES = {
  tr: { md: whitepaperTr, pdf: '/whitepaper.tr.pdf', file: 'Site-Monitor-Kullanim-Kilavuzu.pdf' },
  en: { md: whitepaperEn, pdf: '/whitepaper.en.pdf', file: 'Site-Monitor-User-Guide.pdf' },
}

/** Başlık metni (çocuk düğümlerden) — başlık `id`'si TOC ve arama diziniyle aynı slug'dan gelir. */
function extractText(children) {
  if (typeof children === 'string') return children
  if (Array.isArray(children)) return children.map(extractText).join('')
  if (children?.props?.children != null) return extractText(children.props.children)
  return ''
}

/**
 * Markdown başlıkları BİR SEVİYE AŞAĞI çizilir (D3 paketi, 2026-12-03, öneri 14): sayfanın tek h1'i sayfa başlığıdır
 * ("Kullanım Kılavuzu"); kılavuzun `#` başlığı h2, `##` h3 … olur. Görünüm değişmez — biçim `help-md-hN` sınıfından
 * gelir (App.css), öğe türünden değil.
 */
const MD_COMPONENTS = {
  h1: ({ children }) => <h2 id={slugify(extractText(children))} className="help-md-h1">{children}</h2>,
  h2: ({ children }) => <h3 id={slugify(extractText(children))} className="help-md-h2">{children}</h3>,
  h3: ({ children }) => <h4 id={slugify(extractText(children))} className="help-md-h3">{children}</h4>,
  h4: ({ children }) => <h5 id={slugify(extractText(children))} className="help-md-h4">{children}</h5>,
  // `code` BİLİNÇLİ olarak override edilmiyor. react-markdown 9+ sürümlerinde `inline`
  // prop'u kaldırıldı; eski override'da koşul her zaman false'a düşüyor ve satır içi
  // `kod` parçaları tam genişlikte <pre> bloğuna dönüşerek cümleleri ve tablo
  // hücrelerini parçalıyordu. Varsayılan davranış zaten doğru: çit → <pre><code>,
  // satır içi → <code>; ikisinin stili de App.css'te .help-content altında tanımlı.
}

export default function HelpPage() {
  const t = useT()
  const { lang } = useLanguage()
  const guide = GUIDES[lang] ?? GUIDES.tr
  const contentRef = useRef(null)
  const [activeId, setActiveId] = useState('')
  // Görünüm: kılavuz (markdown) | yenilikler (yayın dizini). URL `view` param'ı (PAGE_STATE_PARAMS'ta;
  // sürüm çipi `?view=releases` ile gelir). Kılavuz varsayılan → param'sız.
  const [view, setView] = useState(() => (readUrlParam('view', 'guide') === 'releases' ? 'releases' : 'guide'))
  useUrlQuerySync({ view: view === 'releases' ? 'releases' : null })
  // Okur görünümü (D3, öneri 15): Tümü (varsayılan — hiçbir şey gizlenmez) | Kullanıcı | Yönetim ve operasyon
  const [audience, setAudience] = useState('all')
  const [query, setQuery] = useState('')
  // "Aramayı temizle" kendini DOM'dan kaldırır — odak gövdeye düşmesin, arama alanına döner
  const searchRef = useRef(null)
  const deferredQuery = useDeferredValue(query)
  // Aynı sekmedeyken (Yardım açıkken çipten "Yenilikler") App param'ı olayla iletir — mount tekrar olmaz.
  useEffect(() => {
    const on = (e) => { const v = e?.detail?.view; if (v === 'releases' || v === 'guide') setView(v) }
    window.addEventListener('sm:tab-params', on)
    return () => window.removeEventListener('sm:tab-params', on)
  }, [])

  // Sürüm damgası kaynakta {{VERSION}} olarak durur ve BURADA çözülür. Elle yazılan bir
  // numara her sürümde eskiyordu (kılavuz 20.23.0 derken uygulama 20.24.1'di); doğruluk kaynağı
  // kök VERSION dosyasıdır ve ÇALIŞMA ANINDA sunucudan gelir (derleme zamanı değeri yalnız yedek —
  // gömülü olan, dev-server yeniden başlatılmadıkça bayat kalıyordu).
  const appVersion = useAppVersion()
  const markdown = useMemo(
    () => filterGuideByAudience(guide.md.split('{{VERSION}}').join(appVersion), audience),
    [guide.md, appVersion, audience]
  )
  // markdown modül seviyesi sabitten türer → memo yalnız dil / görünüm değişiminde yeniden hesaplar.
  const tocItems = useMemo(() => parseToc(markdown), [markdown])
  const index = useMemo(() => buildGuideIndex(markdown), [markdown])
  const search = useMemo(() => searchGuide(index, deferredQuery), [index, deferredQuery])
  const searching = search.tokens.length > 0
  const countText = search.total === 1 ? t('help.search.count.one', 1) : t('help.search.count', search.total)

  useEffect(() => {
    const el = contentRef.current
    if (!el) return
    // Dil / görünüm değişti: eski slug'a işaret eden aktif başlığı ve kaydırma konumunu sıfırla,
    // yoksa okuyucu yeni belgenin ortasında ve yanlış TOC vurgusuyla açılır.
    el.scrollTop = 0
    setActiveId('')
    const handler = () => {
      const headings = el.querySelectorAll('.help-md-h1[id], .help-md-h2[id], .help-md-h3[id]')
      const containerTop = el.getBoundingClientRect().top
      let current = ''
      for (const h of headings) {
        if (h.getBoundingClientRect().top - containerTop <= 40) current = h.id
      }
      setActiveId(current)
    }
    el.addEventListener('scroll', handler, { passive: true })
    return () => el.removeEventListener('scroll', handler)
  }, [lang, audience])

  function scrollTo(id, { focus = false } = {}) {
    const container = contentRef.current
    const heading = document.getElementById(id)
    if (!container || !heading) return
    const containerRect = container.getBoundingClientRect()
    const headingRect = heading.getBoundingClientRect()
    container.scrollBy({ top: headingRect.top - containerRect.top - 16, behavior: 'smooth' })
    // Arama sonucundan gelindi: klavye / ekran okuyucu kullanıcısı bölümün başlığında devam etsin
    if (focus) focusProgrammatically(heading)
  }

  return (
    <div className="help-page">
      <div className="help-header">
        {/* Nötr marka logosu + sürüm (BRAND.md: Yardım/Hakkında yüzeyi) */}
        <div style={{ display: 'flex', alignItems: 'center', gap: 12 }}>
          <BrandLogo status="ok" size={64} />
          <div>
            {/* Sayfanın tek h1'i (D3 öneri 14): sekme değişiminde klavye odağı buraya gelir */}
            <h1 data-slot="page-title" className="help-header-title rounded-sm outline-none focus-visible:ring-[3px] focus-visible:ring-ring/50" style={{ margin: 0 }}>{t('help.title')}</h1>
            <span style={{ fontSize: 12, opacity: .65 }}>
              v{appVersion} · {t('help.langNote')}
            </span>
          </div>
        </div>
        <div className="help-header-right">
          {/* Ürün turu (2026-09-13): Yardım'dan da başlatılabilir */}
          <Button type="button" variant="secondary" size="sm" onClick={() => { try { window.dispatchEvent(new CustomEvent('sm:tour-start', { detail: { kind: 'main' } })) } catch { /* yoksay */ } }}><Compass size={13} /> {t('tour.restart')}</Button>
          <SegmentedControl value={view} onChange={setView} ariaLabel={t('help.title')}
            options={[
              { value: 'guide', label: t('help.view.guide'), icon: BookOpen },
              { value: 'releases', label: t('help.view.releases'), icon: Sparkles },
            ]} />
          {view === 'guide' && (
            <Button asChild variant="outline" size="sm">
              <a href={guide.pdf} download={guide.file} title={t('help.downloadTitle')}>
                {t('help.download')}
              </a>
            </Button>
          )}
        </div>
      </div>

      {view === 'releases' && (
        <div className="help-releases">
          <ReleaseNotesPanel />
        </div>
      )}

      {view === 'guide' && (
        <div data-slot="help-tools" className="flex shrink-0 flex-wrap items-center gap-2 border-b px-4 py-2.5 sm:px-6">
          <InputGroup className="min-w-0 flex-1 basis-60 pointer-coarse:min-h-10">
            <InputGroupAddon>
              <Search aria-hidden="true" />
            </InputGroupAddon>
            <InputGroupInput ref={searchRef} type="search" data-slot="help-search" data-page-search="" value={query} maxLength={MAX_QUERY_CHARS}
              onChange={(e) => setQuery(e.target.value)}
              onKeyDown={(e) => { if (e.key === 'Escape' && query) { e.preventDefault(); setQuery('') } }}
              aria-label={t('help.search.label')} placeholder={t('help.search.placeholder')} autoComplete="off" />
            {query && (
              <InputGroupAddon align="inline-end">
                <InputGroupButton size="icon-xs" aria-label={t('help.search.clear')} title={t('help.search.clear')}
                  className="pointer-coarse:size-10" onClick={() => { setQuery(''); searchRef.current?.focus() }}>
                  <X aria-hidden="true" />
                </InputGroupButton>
              </InputGroupAddon>
            )}
          </InputGroup>
          <SegmentedControl value={audience} onChange={setAudience} ariaLabel={t('help.audience.label')}
            className="max-w-full flex-wrap"
            options={[
              { value: 'all', label: t('help.audience.all') },
              { value: 'user', label: t('help.audience.user') },
              { value: 'ops', label: t('help.audience.ops') },
            ]} />
        </div>
      )}

      {view === 'guide' && (
        <>
          {/* Sonuç sayısı tek canlı bölgede (her tuşta liste okunmasın) */}
          <p className="sr-only" aria-live="polite" data-slot="help-search-live">
            {searching ? (search.total === 0 ? t('help.search.none') : countText) : ''}
          </p>
          {searching && (
            <section data-slot="help-search-results" aria-labelledby="help-search-results-title"
              className="max-h-[40vh] shrink-0 overflow-y-auto border-b bg-muted/30 px-4 py-3 sm:px-6">
              <h2 id="help-search-results-title" className="m-0 mb-2 text-sm font-semibold">
                {search.total === 0 ? t('help.search.none')
                  : search.truncated ? t('help.search.countTruncated', search.total, search.results.length)
                    : countText}
              </h2>
              {search.total === 0 ? (
                <p className="m-0 text-sm text-muted-foreground" data-slot="help-search-empty">
                  {audience !== 'all' ? t('help.search.noneAudience') : t('help.search.noneHint')}
                </p>
              ) : (
                <ul className="m-0 flex list-none flex-col gap-1 p-0">
                  {search.results.map((r) => (
                    <li key={r.id + r.title}>
                      <Button type="button" variant="ghost" data-slot="help-search-result" data-id={r.id}
                        className="h-auto w-full flex-col items-start gap-0.5 whitespace-normal px-2.5 py-2 text-left pointer-coarse:min-h-10"
                        onClick={() => scrollTo(r.id, { focus: true })}>
                        <span className="text-sm font-semibold [overflow-wrap:anywhere]">{r.title}</span>
                        {r.snippet.length > 0 && (
                          <span className="text-xs font-normal text-muted-foreground [overflow-wrap:anywhere]">
                            {r.snippet.map((p, i) => (p.hit
                              ? <mark key={i} className="rounded-sm bg-primary/15 px-0.5 text-foreground">{p.text}</mark>
                              : <span key={i}>{p.text}</span>))}
                          </span>
                        )}
                      </Button>
                    </li>
                  ))}
                </ul>
              )}
            </section>
          )}
          <div className="help-layout">
            <nav className="help-toc" aria-label={t('help.toc')}>
              <p className="help-toc-heading">{t('help.toc')}</p>
              {tocItems.map((item, i) => (
                <a
                  key={i}
                  className={`toc-item toc-level-${item.level}${activeId === item.id ? ' toc-active' : ''}`}
                  href={`#${item.id}`}
                  onClick={e => { e.preventDefault(); scrollTo(item.id) }}
                >
                  {item.text}
                </a>
              ))}
            </nav>

            <div className="help-content" ref={contentRef}>
              <ReactMarkdown remarkPlugins={[remarkGfm]} components={MD_COMPONENTS}>
                {markdown}
              </ReactMarkdown>
            </div>
          </div>
        </>
      )}
    </div>
  )
}
