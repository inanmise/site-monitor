import { useT } from '../i18n/index.jsx'
import { MAIN_CONTENT_ID, focusMainContent } from '../utils/pageFocus.js'

/**
 * "İçeriğe geç" bağlantısı (D3 paketi, 2026-12-03, öneri 14 — WCAG 2.4.1): kabuğun İLK odaklanabilir öğesi. Görünmez;
 * Tab ile odağa gelince sol üstte belirir. Etkinleştirilince odak `<main id="main-content">`'e taşınır — klavye / ekran
 * okuyucu kullanıcısı her sayfada 40+ menü öğesini geçmez. Adres çubuğuna `#main-content` YAZILMAZ (varsayılan engellenir;
 * uygulama `#çapa`ları sekme değişiminde temizler, bağlantı geçmiş kaydı da bırakmaz). Dokunmatikte ≥ 40 px.
 * Test kancası: data-slot="skip-to-content".
 */
export default function SkipToContent() {
  const t = useT()
  return (
    <a href={`#${MAIN_CONTENT_ID}`} data-slot="skip-to-content"
      onClick={(e) => { e.preventDefault(); focusMainContent() }}
      className="sr-only focus:not-sr-only focus:fixed focus:top-2 focus:left-2 focus:z-(--z-critical) focus:inline-flex focus:min-h-10 focus:items-center focus:rounded-md focus:border focus:border-border focus:bg-background focus:px-4 focus:py-2 focus:text-sm focus:font-semibold focus:text-foreground focus:shadow-lg focus:outline-none focus:ring-[3px] focus:ring-ring/50">
      {t('a11y.skipToContent')}
    </a>
  )
}
