import { useEffect, useRef, useState } from 'react'
import { LayoutDashboard, Radar, X } from 'lucide-react'
import { api } from '../../api/client'
import { useT } from '../../i18n/index.jsx'
import { useTour } from '../tour/TourProvider.jsx'
import { useToast } from '../ui/Toast.jsx'
import { navigateTo } from '../../utils/navigate.js'
import { MAIN_CONTENT_ID, findPageHeading, focusProgrammatically } from '../../utils/pageFocus.js'
import {
  LANDING_SUGGEST_KEY, availableChoices, monitorTotalOf, shouldCheckMonitors, shouldShowSuggestion,
} from './landingSuggestModel.js'
import { Button } from '@/components/shadcn/button'
import { Card } from '@/components/shadcn/card'

const CHOICE = {
  monitoring: { Icon: Radar, labelKey: 'landing.suggest.monitoring', nameKey: 'nav.monitoringOverview' },
  mydash: { Icon: LayoutDashboard, labelKey: 'landing.suggest.mydash', nameKey: 'nav.myDashboard' },
}

/** İzleme Panosu okuması — süre sınırlı (istemcinin okuma zaman aşımı) ve tek seferlik. */
const OVERVIEW_TIMEOUT_MS = 20_000

/**
 * Tek seferlik açılış sayfası önerisi (D3 paketi, 2026-12-03, öneri 9) — Sertifika Panosu'nun üstünde, kuralları
 * `landingSuggestModel`. Sertifika sayısı KESİN 0 olunca bir kez İzleme Panosu okunur (izleme sayısı); okunamazsa kart
 * çıkmaz. Kabul: açılış sekmesi kullanıcının tercihine yazılır (bir sonraki girişte uygulanır — bu oturumda sayfa
 * DEĞİŞMEZ), tost "Şimdi aç" sunar. Ret ("Hayır, teşekkürler" ya da kapat): yalnız işaret yazılır. İkisi de sunucudaki tur
 * durumunda kalıcıdır. Çizim shadcn Card (başlangıç listesiyle aynı marka tonu), düğmeler sarar, dokunmatikte ≥ 40 px.
 * Test kancaları: data-slot="landing-suggest", "landing-suggest-choice" (`data-tab`), "landing-suggest-dismiss".
 */
export default function LandingSuggestCard({ hasCertificates, prefs, options }) {
  const t = useT()
  const toast = useToast()
  const { tourState, persist, active } = useTour()
  const [monitorCount, setMonitorCount] = useState(null)
  const [hidden, setHidden] = useState(false)
  const asked = useRef(null)
  const cardRef = useRef(null)
  const prefsReady = !!prefs?.ready
  const landingTab = prefs?.landingTab ?? null
  const gate = { hasCertificates, prefsReady, landingTab, tourState, options }
  const wantCount = !hidden && shouldCheckMonitors(gate)

  useEffect(() => {
    if (!wantCount) return undefined
    // Tek okuma: söz ref'te tutulur — StrictMode'un ikinci etki koşusu (geliştirme) yeni istek atmaz, aynı sözü bekler
    if (!asked.current) {
      let req
      // Eşzamanlı atış (istemci kurulmamış / bozuk) okunamadı sayılır — bilinmeyen, kart yok
      try { req = Promise.resolve(api.monitoring.getOverview(24)) } catch (e) { req = Promise.reject(e) }
      asked.current = req.then(monitorTotalOf, () => null)
    }
    let alive = true
    asked.current.then((n) => { if (alive) setMonitorCount(n) })
    // Süre sınırı: istek kendi zaman aşımına (okuma 90 sn) kadar sürse de öneri 20 sn'den sonra GÖSTERİLMEZ (geç yanıt yok sayılır)
    const timer = setTimeout(() => { alive = false }, OVERVIEW_TIMEOUT_MS)
    return () => { alive = false; clearTimeout(timer) }
  }, [wantCount])

  if (hidden || active || !shouldShowSuggestion({ ...gate, monitorCount })) return null
  const choices = availableChoices(options)

  const answer = () => {
    // Yanıt düğmesi kartla birlikte kalkar: odak gövdeye düşmesin, sayfa başlığına (yoksa <main>'e) taşınır
    const hadFocus = !!cardRef.current?.contains(document.activeElement)
    setHidden(true)
    persist?.({ checklist: { [LANDING_SUGGEST_KEY]: true } })
    if (hadFocus) {
      setTimeout(() => {
        const main = document.getElementById(MAIN_CONTENT_ID)
        const target = findPageHeading(main?.querySelector('.app-body') || main) || main
        if (target) focusProgrammatically(target)
      }, 0)
    }
  }
  const accept = (id) => {
    const ok = prefs.setLandingTab?.(id)
    if (ok === false) { toast.error(t('landing.suggest.saveFailed')); return }
    answer()
    const name = t(CHOICE[id].nameKey)
    toast.action(t('landing.suggest.saved', name), { type: 'success', label: t('landing.suggest.openNow'), onAction: () => navigateTo(id) })
  }

  return (
    <Card ref={cardRef} role="region" aria-labelledby="landing-suggest-title" data-slot="landing-suggest"
      className="mb-3.5 gap-2 border-primary/35 bg-primary/5 px-3.5 py-3 shadow-none">
      <div className="flex items-start gap-2">
        <div className="min-w-0 flex-1">
          <h2 id="landing-suggest-title" className="m-0 text-[.95em] font-semibold [overflow-wrap:anywhere]">{t('landing.suggest.title')}</h2>
          <p className="m-0 mt-0.5 text-sm text-muted-foreground [overflow-wrap:anywhere]">{monitorCount === 1 ? t('landing.suggest.body.one', 1) : t('landing.suggest.body', monitorCount)}</p>
        </div>
        <Button type="button" variant="ghost" size="icon-sm" className="shrink-0 text-muted-foreground pointer-coarse:size-10"
          aria-label={t('landing.suggest.close')} title={t('landing.suggest.close')} onClick={answer}>
          <X aria-hidden="true" />
        </Button>
      </div>
      <div className="flex flex-wrap gap-2">
        {choices.map((id) => {
          const { Icon, labelKey } = CHOICE[id]
          return (
            <Button key={id} type="button" variant={id === choices[0] ? 'default' : 'outline'} size="sm"
              data-slot="landing-suggest-choice" data-tab={id} className="h-auto min-h-9 whitespace-normal pointer-coarse:min-h-10"
              onClick={() => accept(id)}>
              <Icon aria-hidden="true" />{t(labelKey)}
            </Button>
          )
        })}
        <Button type="button" variant="ghost" size="sm" data-slot="landing-suggest-dismiss"
          className="h-auto min-h-9 whitespace-normal pointer-coarse:min-h-10" onClick={answer}>
          {t('landing.suggest.no')}
        </Button>
      </div>
      <p className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('landing.suggest.where')}</p>
    </Card>
  )
}
