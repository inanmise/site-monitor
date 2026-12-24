import { ChevronDown } from 'lucide-react'
import { Button } from '@/components/shadcn/button'
import { Collapsible, CollapsibleContent, CollapsibleTrigger } from '@/components/shadcn/collapsible'
import { cn } from '@/lib/utils'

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
 * @param {boolean}  open           açık mı
 * @param {Function} onOpenChange   (next) => void
 * @param {import('react').ComponentType} icon  başlık ikonu (lucide)
 * @param {import('react').ReactNode} label     başlık
 * @param {import('react').ReactNode} [hint]    KAPALIYKEN başlığın yanında (telefonda alt satırda) görünen ipucu
 * @param {import('react').ReactNode} [badge]   başlığın yanında HER İKİ durumda görünen kısa sayı / özet (rozet)
 * @param {string}   [toggleLabel]  tetiğin erişilebilir adı + title (ör. "İstatistikleri göster"); yoksa içerikten
 * @param {boolean}  [showTrigger=true] false → başlık çizilmez (ör. henüz veri yokken), içerik yine open'a bağlı
 * @param {string}   [className]    Collapsible kökü
 * @param {string}   [triggerClassName]
 * @param {string}   [contentClassName]
 */
export default function CollapsibleSection({
  open, onOpenChange, icon: Icon, label, hint, badge, toggleLabel, showTrigger = true,
  className, triggerClassName, contentClassName, children, ...rest
}) {
  return (
    <Collapsible open={!!open} onOpenChange={onOpenChange} className={cn('min-w-0', className)} {...rest}>
      {showTrigger && (
        <CollapsibleTrigger asChild>
          <Button type="button" variant="outline" data-slot="stats-toggle"
            aria-label={toggleLabel} title={toggleLabel}
            // whitespace-normal: shadcn Button'ın nowrap'ı uzun etiket/ipucunu telefonda ekran dışına taşırıyordu
            // (B2 bulgusu 2026-09-26); etiket telefonda satırın kalanını alır → ikon + etiket + ok aynı satırda kalır
            className={cn(
              'h-auto min-h-11 w-full flex-wrap justify-start gap-x-2.5 gap-y-1 rounded-[10px] border-border bg-card px-3 py-2.5 text-left font-normal whitespace-normal shadow-xs sm:flex-nowrap sm:px-4',
              'hover:border-primary/40 hover:bg-accent/40 data-[state=open]:border-primary/40 data-[state=open]:bg-primary/[0.04]',
              triggerClassName,
            )}>
            {Icon && (
              <span data-slot="stats-toggle-icon" aria-hidden="true"
                className="flex size-8 shrink-0 items-center justify-center rounded-md bg-primary/10 text-primary">
                <Icon className="size-[18px]" />
              </span>
            )}
            <span data-slot="stats-toggle-label" className="min-w-0 flex-1 text-[15px] font-semibold break-words sm:flex-none">{label}</span>
            {badge != null && badge !== false && badge !== '' && (
              <span data-slot="stats-toggle-badge"
                className="inline-flex min-h-6 shrink-0 items-center rounded-md border border-border bg-muted px-2 text-xs font-medium text-muted-foreground tabular-nums">
                {badge}
              </span>
            )}
            {!open && hint && (
              <span className={cn('order-3 min-w-0 basis-full text-[13px] break-words text-muted-foreground sm:order-none sm:ml-2 sm:basis-auto sm:flex-1',
                Icon ? 'ml-[42px]' : 'ml-0')}>
                {hint}
              </span>
            )}
            <span aria-hidden="true"
              className="ml-auto flex size-8 shrink-0 items-center justify-center rounded-md text-muted-foreground">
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
