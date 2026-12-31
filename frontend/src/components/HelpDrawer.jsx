import { lazy, Suspense, useEffect, useState } from 'react'
import { HelpCircle, BookOpen } from 'lucide-react'
import { useT, useLanguage } from '../i18n/index.jsx'
import { navigateTo } from '../utils/navigate.js'
import { useTour } from './tour/TourProvider.jsx'
import { PAGE_TOURS } from './tour/tourSteps.js'
import SimpleTooltip from './ui/SimpleTooltip.jsx'
import { LoadingBlock } from './ui/Progress.jsx'
import { extractSection } from './help/helpSection.js'
import { Button } from '@/components/shadcn/button'
import { Sheet, SheetContent, SheetDescription, SheetHeader, SheetTitle } from '@/components/shadcn/sheet'

/**
 * Bağlama duyarlı yardım (2026-09-12, zenginleştirme #24): sağ altta "?" — o sayfanın kılavuz bölümü
 * (whitepaper §14.x) yan panelde açılır; Yardım sekmesine gidip aramak gerekmez. Bölüm, sekme → "14.N"
 * numarasıyla bulunur (TR/EN kılavuzda numaralama aynı). Bölüm yoksa "Tam kılavuz" bağlantısı kalır.
 *
 * Çizim shadcn Sheet (sağdan; telefonda tam genişlik): Escape / dış tıklama / odak tuzağı / odak iadesi
 * bileşenden gelir. Katman `--z-dialog`: ürün turu (3000) "Daha fazla" ile bu paneli açar — tur örtüsünün
 * ALTINDA kalırsa panel görünmez olurdu.
 */
export const TAB_HELP_SECTION = {
  dashboard: '14.4', stats: '14.6', warnings: '14.7', all: '14.8', renewal: '14.9', 'renewal-guide': '14.10', forecast: '14.11',
  domains: '14.12', weakalgo: '14.13',
  uptime: '14.14', http: '14.14', domain: '14.14', port: '14.14', dns: '14.14', keyword: '14.14', ping: '14.14', page: '14.14', pagespeed: '14.14', scripted: '14.14', dbquery: '14.14', heartbeat: '14.14',
  incidents: '14.15', maintenance: '14.16', alerthistory: '14.17', weeklyreports: '14.18', 'incident-history': '14.19',
  activity: '14.20', myactivity: '14.21', system: '14.22', 'login-issues': '14.23', admin: '14.24', permissions: '14.25',
  settings: '14.26', health: '14.27', sqlplayground: '14.28', help: '14.29', monitorchanges: '14.14', noc: '14.31',
  channelreports: '14.32',
  // Nöbet Rutinleri (2026-11-26): kılavuzda §14.33 yoksa çekmece "ayrı bölüm yok" der ve Tam kılavuz bağlantısını gösterir
  oncallroutines: '14.33',
  reminders: '14.42',
  quantum: '14.43',   // Kuantum Geçişi (2026-12-11)
  yearreview: '14.44',   // Yıl Özeti (2026-12-31)
  // D3 paketi (2026-12-03, öneri 15): kılavuzda bölümü olmayan sayfalar
  mydash: '14.34', monitoring: '14.35', status: '14.36', storms: '14.37', dataquality: '14.38', executive: '14.39',
  manualcerts: '14.40',
}

/** "### 14.N …" başlığından bir sonraki başlığa kadar olan parça — tembel gövdeyle ortak (help/helpSection.js). */
export { extractSection }

/**
 * Gövde (markdown çizimi + etkin dilin kılavuzu) ilk açılışta yüklenir (2026-10-09): react-markdown, remark-gfm ve
 * iki kılavuz metni açılış paketinden çıktı. Sheet içeriği yalnız açıkken çizildiği için parça ilk açılışta istenir.
 */
const HelpDrawerBody = lazy(() => import('./help/HelpDrawerBody.jsx'))

export default function HelpDrawer({ tab }) {
  const t = useT()
  const { lang } = useLanguage()
  const [open, setOpen] = useState(false)
  const [section, setSection] = useState(null)
  const tour = useTour()   // ürün turu (2026-09-13): çekmeceden genel tur / sayfa turu

  useEffect(() => {
    const onHelp = (e) => { setSection(e?.detail?.section || null); setOpen(true) }
    window.addEventListener('sm:help', onHelp)
    return () => { window.removeEventListener('sm:help', onHelp) }
  }, [])

  const number = section || TAB_HELP_SECTION[tab] || null

  const go = (fn) => { setOpen(false); fn() }

  return (
    <>
      <SimpleTooltip content={t('helpd.open')} side="left">
        <Button type="button" size="icon" data-tour="help-fab" aria-label={t('helpd.open')}
          onClick={() => { setSection(null); setOpen(true) }}
          // z-40 (2026-09-27): Sheet/Dialog katmanları z-50 — eskiden z-[900] ile açık panellerin ÜSTÜNDE kalıp sağ alttaki
          // Kaydet/Uygula düğmelerini örtüyordu. Yapışkan alt eylem çubuğu varken yukarı kalkması App.css'te
          // (`body[data-sticky-bar] [data-tour="help-fab"]`; işareti hooks/useStickyBottomBar koyar).
          className="fixed right-[18px] bottom-[calc(18px+env(safe-area-inset-bottom))] z-40 size-[42px] rounded-full shadow-lg print:hidden">
          <HelpCircle aria-hidden="true" className="size-5" />
        </Button>
      </SimpleTooltip>
      <Sheet open={open} onOpenChange={setOpen}>
        <SheetContent side="right" className="z-[var(--z-dialog)] w-full gap-0 p-0 sm:max-w-[520px]">
          <SheetHeader className="gap-2 border-b px-4 py-3 pr-12">
            <SheetTitle className="flex items-center gap-2">
              <BookOpen aria-hidden="true" className="size-4" /> {t('helpd.title')}
            </SheetTitle>
            <SheetDescription className="sr-only">{t('helpd.open')}</SheetDescription>
            <div className="flex flex-wrap gap-2">
              <Button type="button" variant="secondary" size="sm" onClick={() => go(() => navigateTo('help'))}>{t('helpd.full')}</Button>
              <Button type="button" variant="secondary" size="sm" onClick={() => go(() => tour.start('main'))}>{t('tour.restart')}</Button>
              {PAGE_TOURS[tab]?.length > 0 && (
                <Button type="button" variant="secondary" size="sm" onClick={() => go(() => tour.start('page', { pageId: tab }))}>{t('tour.pageStart')}</Button>
              )}
            </div>
          </SheetHeader>
          {/* Gövde: whitepaper tipografisi (.help-content — Yardım sekmesiyle ortak markdown biçimi; shadcn öğesi değil). */}
          <div className="helpd-body help-content min-h-0">
            <Suspense fallback={<LoadingBlock label={t('app.loading')} />}>
              <HelpDrawerBody lang={lang} number={number} />
            </Suspense>
          </div>
        </SheetContent>
      </Sheet>
    </>
  )
}
