import { useId } from 'react'
import { ChevronDown } from 'lucide-react'
import { Button } from '@/components/shadcn/button'
import { Collapsible, CollapsibleContent, CollapsibleTrigger } from '@/components/shadcn/collapsible'
import { cn } from '@/lib/utils'
import SectionSummaryChips from './SectionSummaryChips.jsx'

// Paylaşılan başlık sınıfları (2026-12-25): "Sizin için — bugün" başlığı (TodayPanel) aynı görsel dili kullanır.
/** İkon kutucuğu — renkli zeminli 32 px kare. */
export const SECTION_ICON_TILE = 'flex size-8 shrink-0 items-center justify-center rounded-md bg-primary/10 text-primary'
/** Başlık metni — telefonda satırın kalanını alır, sarar. */
export const SECTION_LABEL = 'min-w-0 flex-1 text-[15px] font-semibold break-words sm:flex-none'
/** Açılır-kapanır ok kutusu. */
export const SECTION_CHEVRON_BOX = 'ml-auto flex size-8 shrink-0 items-center justify-center rounded-md text-muted-foreground'

/**
 * Katlanır bölüm başlığı — projenin TEK "İstatistikler ▾" şeridi (2026-09-26). shadcn Collapsible; tetik tam genişlik
 * outline Button (aria-expanded Radix'ten, klavye yerleşik), içerik kapalıyken DOM'da yok.
 *
 * <p>Eski el yapımı `div.stats-collapse-bar[role=button]` (Pano, İstatistikler, Değişiklik Konsolu, Saklama) ve iki
 * kopya shadcn tetik (MonitorStatsSection, SystemHealth HealthSection) bunun yerine bunu kullanır. Test kancası
 * `data-slot="stats-toggle"` (headless QA notları da buna bakar).
 *
 * <p>2026-12-24 (Olay geçmişi görünürlük): başlık satırı daha belirgin — ikon renkli bir kutucukta, açıkken çerçeve
 * birincil renge döner (`data-state=open`), isteğe bağlı sayı / özet rozeti (`badge`, her iki durumda görünür,
 * `data-slot="stats-toggle-badge"`). Props ve test kancaları geriye uyumlu; dokunmatikte tetik ≥ 44 px.
 * Etiketi hedefleyen çağıran `[&>[data-slot=stats-toggle-label]]` kullanır — `span:first-of-type` artık ikon kutusudur.
 *
 * <p>2026-12-25 (kullanıcı: "istatistikler alanını daha görünür hâle getirelim"): KAPALIYKEN başlık en önemli sayıları
 * küçük tonlu çipler olarak gösterebilir (`summary`, ui/SectionSummaryChips; ipucunun yerine). Çip yoksa ipucu kalır;
 * değer bilinmiyorsa çağıran çipi hiç vermez (asla "0"). Tetik çipleri `aria-describedby` ile açıklama olarak okutur.
 *
 * @param {boolean}  open           açık mı
 * @param {Function} onOpenChange   (next) => void
 * @param {import('react').ComponentType} icon  başlık ikonu (lucide)
 * @param {import('react').ReactNode} label     başlık
 * @param {import('react').ReactNode} [hint]    KAPALIYKEN başlığın yanında (telefonda alt satırda) görünen ipucu
 * @param {import('react').ReactNode} [badge]   başlığın yanında HER İKİ durumda görünen kısa sayı / özet (rozet)
 * @param {Array<{key,label,value,tone}>} [summary] KAPALIYKEN ipucu yerine gösterilen özet çipleri (boş → ipucu)
 * @param {number}   [summaryMax=6] en çok kaç çip (kalanı "+N")
 * @param {string}   [toggleLabel]  tetiğin erişilebilir adı + title (ör. "İstatistikleri göster"); yoksa içerikten
 * @param {boolean}  [showTrigger=true] false → başlık çizilmez (ör. henüz veri yokken), içerik yine open'a bağlı
 * @param {string}   [className]    Collapsible kökü
 * @param {string}   [triggerClassName]
 * @param {string}   [contentClassName]
 */
export default function CollapsibleSection({
  open, onOpenChange, icon: Icon, label, hint, badge, summary, summaryMax = 6, toggleLabel, showTrigger = true,
  className, triggerClassName, contentClassName, children, ...rest
}) {
  const summaryId = useId()
  const chips = !open && Array.isArray(summary) && summary.length > 0 ? summary : null
  return (
    <Collapsible open={!!open} onOpenChange={onOpenChange} className={cn('min-w-0', className)} {...rest}>
      {showTrigger && (
        <CollapsibleTrigger asChild>
          <Button type="button" variant="outline" data-slot="stats-toggle"
            aria-label={toggleLabel} title={toggleLabel} aria-describedby={chips ? summaryId : undefined}
            // Çipler düğmenin içinde: erişilebilir ad yoksa ada karışıp açıklamayla iki kez okunmasın (ad = başlık)
            aria-labelledby={chips && !toggleLabel ? `${summaryId}-label` : undefined}
            // whitespace-normal: shadcn Button'ın nowrap'ı uzun etiket/ipucunu telefonda ekran dışına taşırıyordu
            // (B2 bulgusu 2026-09-26); etiket telefonda satırın kalanını alır → ikon + etiket + ok aynı satırda kalır
            className={cn(
              'h-auto min-h-11 w-full flex-wrap justify-start gap-x-2.5 gap-y-1 rounded-[10px] border-border bg-card px-3 py-2.5 text-left font-normal whitespace-normal shadow-xs sm:flex-nowrap sm:px-4',
              'hover:border-primary/40 hover:bg-accent/40 data-[state=open]:border-primary/40 data-[state=open]:bg-primary/[0.04]',
              triggerClassName,
            )}>
            {Icon && (
              <span data-slot="stats-toggle-icon" aria-hidden="true" className={SECTION_ICON_TILE}>
                <Icon className="size-[18px]" />
              </span>
            )}
            <span id={`${summaryId}-label`} data-slot="stats-toggle-label" className={SECTION_LABEL}>{label}</span>
            {badge != null && badge !== false && badge !== '' && (
              <span data-slot="stats-toggle-badge"
                className="inline-flex min-h-6 shrink-0 items-center rounded-md border border-border bg-muted px-2 text-xs font-medium text-muted-foreground tabular-nums">
                {badge}
              </span>
            )}
            {chips && (
              <SectionSummaryChips id={summaryId} chips={chips} max={summaryMax}
                className={cn('order-3 basis-full sm:order-none sm:ml-2 sm:basis-auto sm:flex-1', Icon ? 'ml-[42px]' : 'ml-0')} />
            )}
            {!chips && !open && hint && (
              <span className={cn('order-3 min-w-0 basis-full text-[13px] break-words text-muted-foreground sm:order-none sm:ml-2 sm:basis-auto sm:flex-1',
                Icon ? 'ml-[42px]' : 'ml-0')}>
                {hint}
              </span>
            )}
            <span aria-hidden="true" className={SECTION_CHEVRON_BOX}>
              <ChevronDown
                className={cn('size-[18px] transition-transform duration-200 motion-reduce:transition-none', open && 'rotate-180')} />
            </span>
          </Button>
        </CollapsibleTrigger>
      )}
      <CollapsibleContent className={contentClassName}>{children}</CollapsibleContent>
    </Collapsible>
  )
}
