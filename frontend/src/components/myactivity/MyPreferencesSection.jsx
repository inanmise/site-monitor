import { useEffect, useId, useRef } from 'react'
import { SlidersHorizontal } from 'lucide-react'
import { useT } from '../../i18n/index.jsx'
import { readUrlParam } from '../../hooks/useUrlQuerySync.js'
import { followLayout } from './PushPreferencesCard.jsx'

/** URL değeri — Tercihlerim bölümüne gidiş (kullanıcı menüsü, komut paleti). */
export const PREFS_SECTION = 'prefs'

/** `ma_sec` paramını adresten düşürür (bir kez tüketilir; adres çubuğunda asılı kalmaz). */
function dropSectionParam() {
  try {
    const url = new URL(window.location.href)
    if (url.searchParams.get('ma_sec') === PREFS_SECTION) {
      url.searchParams.delete('ma_sec')
      window.history.replaceState(window.history.state, '', url)
    }
  } catch { /* yok */ }
}

/**
 * "Tercihlerim" (D2, 2026-12-03 — öneri 4): Etkinliklerim sayfasında kişinin tüm tercihleri tek bölümde — görünüm (tema,
 * dil), açılış sayfası (telefonda farklı açılış dahil), sekme başlığı / masaüstü bildirimi, push tercihleri, sessiz saat,
 * erteleme. Kartlar mevcut bileşenlerdir (yeniden kullanılır); bölüm yalnız başlık, açıklama ve iki sütunlu yerleşimdir.
 *
 * <p>Kullanıcı menüsündeki / komut paletindeki "Tercihlerim" `?tab=myactivity&ma_sec=prefs` ile gelir: bölüm görünür
 * kaydırılır ve odaklanır; param bir kez tüketilir. Sekme zaten açıkken App paramı `sm:tab-params` olayıyla iletir.
 * Yerleşim bölüm GENİŞLİĞİNE göre (kap sorgusu): dar → tek sütun, geniş → iki sütun (sol görünüm + açılış + başlık /
 * masaüstü; sağ push kartları). Kart yoğunluğu kişisel tercih olarak saklanmadığından burada yok.
 *
 * Test kancası: `data-slot="my-prefs"`.
 */
export default function MyPreferencesSection({ left, right }) {
  const t = useT()
  const ref = useRef(null)
  const headingId = useId()
  const pendingRef = useRef(readUrlParam('ma_sec') === PREFS_SECTION)
  const hasRight = Array.isArray(right) ? right.some(Boolean) : !!right

  useEffect(() => {
    let stopFollow
    const reveal = () => {
      const el = ref.current
      if (!el) return
      try { el.scrollIntoView?.({ behavior: 'smooth', block: 'start' }) } catch { /* yok */ }
      try { el.focus?.({ preventScroll: true }) } catch { /* yok */ }
      dropSectionParam()
      stopFollow?.()
      stopFollow = followLayout(el)
    }
    if (pendingRef.current) { pendingRef.current = false; reveal() }
    const onParams = (e) => { if (e?.detail?.ma_sec === PREFS_SECTION) reveal() }
    window.addEventListener('sm:tab-params', onParams)
    return () => { window.removeEventListener('sm:tab-params', onParams); stopFollow?.() }
  }, [])

  return (
    <section ref={ref} tabIndex={-1} data-slot="my-prefs" aria-labelledby={headingId}
      className="@container/prefsec flex min-w-0 scroll-mt-16 flex-col gap-3 rounded-lg outline-none focus-visible:ring-2 focus-visible:ring-ring">
      <div className="flex min-w-0 flex-col gap-1">
        <h2 id={headingId} className="m-0 flex items-center gap-2 text-base font-semibold">
          <SlidersHorizontal aria-hidden="true" className="size-4 text-primary" />
          {t('prefs.title')}
        </h2>
        <p className="m-0 text-sm text-muted-foreground">{t('prefs.desc')}</p>
      </div>
      <div className={'grid min-w-0 grid-cols-1 items-start gap-4' + (hasRight ? ' @3xl/prefsec:grid-cols-2' : '')}>
        <div className="flex min-w-0 flex-col gap-4" data-slot="my-prefs-col">{left}</div>
        {hasRight && <div className="flex min-w-0 flex-col gap-4" data-slot="my-prefs-col">{right}</div>}
      </div>
    </section>
  )
}
