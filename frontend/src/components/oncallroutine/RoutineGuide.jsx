/**
 * "Nöbet rutini nasıl yapılır?" rehberi (2026-12-02) — Nöbet Rutinleri sayfasının üstünde. İlk ziyarette AÇIK; kişi kapatınca
 * kapalı kalır (kişisel depo `sm.or.guide`, `sm.or.` öneki kişisel → çıkışta silinir, kullanıcı tercihlerine yansıtılmaz) ve
 * tek satırlık "Rehberi göster" ile yeniden açılır.
 *
 * İçerik kodla birebir: haftalık görevin son günü ve kapanışı (OnCallRoutineCalendar.weeklyDueDay, iş kapanışı), atlama nedeni
 * 3–300, 7 günlük düzenleme penceresi, 16:30 / 17:30 varsayılan hatırlatmalar, silme / geri getirme kuralları. Kural değişirse
 * metin de değişir — `RoutineGuide.test.jsx` bu sayıları arka uç kaynağından okuyup metinle karşılaştırır.
 *
 * Bölümler shadcn Accordion (çoklu açılabilir); ilk bölüm açık. Uzun metin sarar, kesilmez; tetikleyiciler dokunmatikte ≥ 40 px.
 */
import { useCallback, useState } from 'react'
import { BookOpen, ChevronDown, Keyboard, X } from 'lucide-react'
import { useT } from '../../i18n/index.jsx'
import { Button } from '@/components/shadcn/button'
import { Card } from '@/components/shadcn/card'
import { Accordion, AccordionContent, AccordionItem, AccordionTrigger } from '@/components/shadcn/accordion'
import { personalKey } from '../../utils/personalStorage.js'
import { SHORTCUTS_EVENT } from '../../utils/keyboardShortcuts.js'

/** Depo anahtarının tabanı (kişisel önek `sm.or.`). Değer `closed` = kapalı; yok / başka = açık. */
export const GUIDE_KEY = 'sm.or.guide'

/** Rehber bölümleri ve her bölümün madde sayısı (anahtar `or.guide.s.<id>.<n>`, başlık `or.guide.s.<id>.title`). */
export const GUIDE_SECTIONS = Object.freeze([
  { id: 'who', items: 4 },
  { id: 'template', items: 6 },
  { id: 'weekly', items: 5, example: true },
  { id: 'monthly', items: 4 },
  { id: 'daily', items: 6 },
  { id: 'handover', items: 4 },
  { id: 'notify', items: 5 },
  { id: 'share', items: 6 },
  { id: 'delete', items: 5 },
])

export function readGuideOpen() {
  try {
    return globalThis.localStorage?.getItem(personalKey(GUIDE_KEY)) !== 'closed'
  } catch {
    return true
  }
}

function writeGuideOpen(open) {
  try {
    const k = personalKey(GUIDE_KEY)
    if (open) globalThis.localStorage?.removeItem(k)
    else globalThis.localStorage?.setItem(k, 'closed')
  } catch { /* depo kapalı — yalnız bu oturumda */ }
}

export default function RoutineGuide() {
  const t = useT()
  const [open, setOpen] = useState(readGuideOpen)

  const set = useCallback((v) => {
    setOpen(v)
    writeGuideOpen(v)
  }, [])

  if (!open) {
    return (
      <div data-slot="or-guide" data-open="false" className="flex min-w-0">
        <Button type="button" variant="ghost" size="sm"
          className="h-auto min-h-9 min-w-0 max-w-full shrink whitespace-normal text-left pointer-coarse:min-h-10"
          data-slot="or-guide-show" aria-expanded="false" onClick={() => set(true)}>
          <BookOpen aria-hidden="true" />
          <span className="min-w-0 [overflow-wrap:anywhere]">{t('or.guide.show')}</span>
          <ChevronDown aria-hidden="true" />
        </Button>
      </div>
    )
  }

  return (
    <Card data-slot="or-guide" data-open="true" className="gap-0 py-0 shadow-none">
      <div className="flex min-w-0 items-start gap-3 border-b border-border px-4 py-3">
        <span aria-hidden="true" className="mt-0.5 flex size-8 shrink-0 items-center justify-center rounded-lg bg-primary/10 text-primary">
          <BookOpen className="size-4" />
        </span>
        <div className="min-w-0 flex-1">
          <h2 className="m-0 text-base font-semibold [overflow-wrap:anywhere]" id="or-guide-title">{t('or.guide.title')}</h2>
          <p className="m-0 mt-0.5 text-sm text-muted-foreground [overflow-wrap:anywhere]">{t('or.guide.intro')}</p>
        </div>
        <Button type="button" variant="ghost" size="icon-sm" className="shrink-0 pointer-coarse:size-10" data-slot="or-guide-hide"
          aria-label={t('or.guide.hide')} title={t('or.guide.hide')} onClick={() => set(false)}>
          <X aria-hidden="true" />
        </Button>
      </div>
      <div className="px-4 pb-3" data-slot="or-guide-body">
        <Accordion type="multiple" defaultValue={['who']}>
          {GUIDE_SECTIONS.map((s, idx) => (
            <AccordionItem key={s.id} value={s.id} data-slot="or-guide-section" data-section={s.id}>
              <AccordionTrigger className="min-h-10 items-center py-2.5 text-sm font-semibold [overflow-wrap:anywhere]"
                data-slot="or-guide-trigger">
                <span className="flex min-w-0 items-baseline gap-2">
                  <span aria-hidden="true" className="shrink-0 tabular-nums text-muted-foreground">{idx + 1}.</span>
                  <span className="min-w-0">{t(`or.guide.s.${s.id}.title`)}</span>
                </span>
              </AccordionTrigger>
              <AccordionContent>
                <ul className="m-0 flex list-disc flex-col gap-1.5 ps-5 text-sm text-muted-foreground [overflow-wrap:anywhere]">
                  {Array.from({ length: s.items }, (_, i) => (
                    <li key={i} data-slot="or-guide-item">{t(`or.guide.s.${s.id}.${i + 1}`)}</li>
                  ))}
                </ul>
                {s.example && (
                  <div className="mt-3 rounded-lg border border-border bg-muted/40 px-3 py-2 text-sm [overflow-wrap:anywhere]"
                    data-slot="or-guide-example">
                    <p className="m-0 font-medium">{t(`or.guide.s.${s.id}.exampleTitle`)}</p>
                    <p className="m-0 mt-1 text-muted-foreground">{t(`or.guide.s.${s.id}.example`)}</p>
                  </div>
                )}
              </AccordionContent>
            </AccordionItem>
          ))}
        </Accordion>
        <div className="mt-2 flex flex-wrap items-center gap-2">
          <Button type="button" variant="outline" size="sm" className="pointer-coarse:h-10" data-slot="or-guide-shortcuts"
            onClick={() => window.dispatchEvent(new CustomEvent(SHORTCUTS_EVENT))}>
            <Keyboard aria-hidden="true" />{t('or.guide.shortcuts')}
          </Button>
        </div>
      </div>
    </Card>
  )
}
