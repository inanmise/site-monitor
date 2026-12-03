import { useEffect, useMemo, useState } from 'react'
import { importWithDeadline } from '../../utils/importWithDeadline.js'
import ReactMarkdown from 'react-markdown'
import remarkGfm from 'remark-gfm'
import { useT } from '../../i18n/index.jsx'
import { LoadingBlock } from '../ui/Progress.jsx'
import { extractSection } from './helpSection.js'
import { faqKeys } from './helpFaq.js'
import { Accordion, AccordionContent, AccordionItem, AccordionTrigger } from '@/components/shadcn/accordion'

/**
 * Yardım çekmecesinin GÖVDESİ — tembel parça (2026-10-09, açılış paketi küçültme).
 *
 * <p>Eskiden HelpDrawer react-markdown + remark-gfm'i ve İKİ kılavuzu (TR + EN, ~336 KB ham metin) statik içe
 * aktarıyordu; App HelpDrawer'ı statik çizdiği için hepsi açılış paketindeydi. Artık "?" düğmesi açılışta kalır,
 * bu gövde çekmece ilk açıldığında yüklenir ve YALNIZ etkin dilin kılavuzunu (dinamik `?raw` içe aktarımı) çeker.
 * Metin modül önbelleğinde tutulur: sonraki açılışlar ve dil geri dönüşü beklemeden çizilir. İçerik ve görünüm aynı.
 */
const LOADERS = {
  tr: () => import('../../assets/whitepaper.md?raw'),
  en: () => import('../../assets/whitepaper.en.md?raw'),
}
const cache = {}

/** Etkin dilin kılavuz metni; yüklenene dek null. Yükleme başarısızsa '' (→ "ayrı bölüm yok, tam kılavuza bakın"). */
function useWhitepaper(lang) {
  const key = lang === 'en' ? 'en' : 'tr'
  const [loaded, setLoaded] = useState(() => ({ key, text: cache[key] ?? null }))
  useEffect(() => {
    if (cache[key] != null) return undefined
    let alive = true
    // Süre sınırlı (inceleme 2026-11-15): asılı parça isteği çekmeceyi sonsuza dek "yükleniyor"da bırakmaz — süre dolunca
    // başarısız yükleme gibi '' (tam kılavuza bağlantı)
    importWithDeadline(LOADERS[key])
      .then((m) => { cache[key] = m.default; if (alive) setLoaded({ key, text: m.default }) })
      .catch(() => { if (alive) setLoaded({ key, text: '' }) })
    return () => { alive = false }
  }, [key])
  if (cache[key] != null) return cache[key]
  return loaded.key === key ? loaded.text : null
}

/**
 * Sık sorulan sorular (D3 paketi, 2026-12-03, öneri 15): bölümün altında 3–5 soru, shadcn Accordion (tek açık, kapatılabilir).
 * Metinler sözlükten (helpFaq.js); sorusu olmayan bölümde hiçbir şey çizilmez. Test kancaları: data-slot="help-faq",
 * "help-faq-item".
 */
function HelpFaq({ number }) {
  const t = useT()
  const items = faqKeys(number)
  if (!items.length) return null
  return (
    <section data-slot="help-faq" aria-labelledby="help-faq-title" className="mt-6 border-t pt-3">
      <h3 id="help-faq-title" className="text-sm font-semibold">{t('helpd.faq')}</h3>
      <Accordion type="single" collapsible className="mt-1">
        {items.map((it) => (
          <AccordionItem key={it.id} value={it.id} data-slot="help-faq-item">
            <AccordionTrigger className="py-3 text-left [overflow-wrap:anywhere] pointer-coarse:min-h-10">{t(it.q)}</AccordionTrigger>
            <AccordionContent className="pb-3 text-muted-foreground">
              <p className="[overflow-wrap:anywhere]">{t(it.a)}</p>
            </AccordionContent>
          </AccordionItem>
        ))}
      </Accordion>
    </section>
  )
}

export default function HelpDrawerBody({ lang, number }) {
  const t = useT()
  const text = useWhitepaper(lang)
  const md = useMemo(() => (text == null ? null : extractSection(text, number)), [text, number])
  if (text == null) return <LoadingBlock label={t('app.loading')} />
  return (
    <>
      {md
        ? <ReactMarkdown remarkPlugins={[remarkGfm]}>{md}</ReactMarkdown>
        : <p className="text-muted-foreground">{t('helpd.none')}</p>}
      <HelpFaq number={number} />
    </>
  )
}
