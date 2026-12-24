import { cn } from '@/lib/utils'

/**
 * Kenar çubuğu satır görünümü (2026-09-26 tur 2, kullanıcı geri bildirimi: "menü olduğu belli olsun").
 *
 * Her satır bir DÜĞME gibi: 40 px, yuvarlak köşe, hover zemini, odak halkası; ikon küçük yuvarlak bir kutucukta.
 * Kutucuk ayrı bir sarmalayıcı değil, ikonun (ilk svg çocuğun) KENDİSİ: dolgu + zemin alan svg kutu olur — böylece
 * InboxBell gibi yalnız `className` alan tetikler de aynı görünümü sınıf üzerinden giyer. Etkin durum DOLU: 2026-12-24'ten
 * (kullanıcı kararı "Koyu lacivert panel" — menü daha belirgin, profesyonel) birincil renkli kutu + beyaz yazı + yarı kalın
 * (`bg-sidebar-primary` / `text-sidebar-primary-foreground` — her tema kendi birincil rengini verir); etkin sekmeyi içeren
 * bölümün / alt grubun kutucuğu da dolu birincil (`ACTIVE_TILE`). Sol şerit YOK (kalıcı kullanıcı kararı).
 * Seçiciler tek katmanlı arbitrary variant'lar (`[&:hover>svg:first-child]`) — bölüm okunun (son svg) kutucuğa
 * dönüşmemesi için yalnız İLK svg hedeflenir.
 */
const ICON_TILE = [
  '[&>svg:first-child]:size-7 [&>svg:first-child]:shrink-0 [&>svg:first-child]:rounded-md [&>svg:first-child]:p-1.5',
  '[&>svg:first-child]:bg-sidebar-accent/70 [&>svg:first-child]:text-sidebar-foreground/85 [&>svg:first-child]:transition-colors',
  '[&:hover>svg:first-child]:bg-sidebar-accent-foreground/10 [&:hover>svg:first-child]:text-sidebar-accent-foreground',
  '[&[data-active=true]>svg:first-child]:bg-sidebar-primary-foreground/15 [&[data-active=true]>svg:first-child]:text-sidebar-primary-foreground',
  '[&[data-active=true]:hover>svg:first-child]:bg-sidebar-primary-foreground/20 [&[data-active=true]:hover>svg:first-child]:text-sidebar-primary-foreground',
]

/** Etkin satırın dolgusu (ana satır ve alt sekme aynı): birincil renkli kutu, beyaz yazı, hover'da da okunur. */
const ACTIVE_FILL = [
  'data-[active=true]:bg-sidebar-primary data-[active=true]:font-semibold data-[active=true]:text-sidebar-primary-foreground data-[active=true]:shadow-sm',
  'data-[active=true]:hover:bg-sidebar-primary/90 data-[active=true]:hover:text-sidebar-primary-foreground',
]

/** Etkin sekmeyi içeren bölüm / alt grup başlığının kutucuğu ("buradasın" izi; akordeon kapalıyken de görünür). */
export const ACTIVE_TILE = '[&>svg:first-child]:bg-sidebar-primary [&>svg:first-child]:text-sidebar-primary-foreground'

/** Ana menü satırı (bölümler, Pano, Yardım, Ara, Bildirimler). */
export const NAV_ITEM = cn(
  'h-10 gap-2.5 rounded-md px-1.5 text-sm text-sidebar-foreground',
  'hover:bg-sidebar-accent hover:text-sidebar-accent-foreground',
  ...ACTIVE_FILL,
  // İkon kipi: 32 px düğmede 28 px kutucuk ortada
  'group-data-[collapsible=icon]:size-8! group-data-[collapsible=icon]:p-0.5!',
  ...ICON_TILE,
)

/** Açık bölüm başlığı hafifçe vurgulu (Collapsible / yana açılan menü tetiği `data-state=open`). */
export const NAV_SECTION_OPEN = 'data-[state=open]:bg-sidebar-accent/60 data-[state=open]:text-sidebar-accent-foreground'

/**
 * Alt sekme satırı: en az 36 px (telefon çekmecesinde ve dokunmatikte 40 px dokunma hedefi), daha küçük kutucuk; kılavuz çizgi
 * SidebarMenuSub'dan. Ad SARAR (2026-11-05): izleme alt gruplarında satır daha içeride, "Database query monitoring" gibi uzun
 * adlar shadcn'in `[&>span:last-child]:truncate` kuralıyla kesiliyordu → `whitespace-normal!` + sabit yükseklik yerine en az.
 */
export const NAV_SUB_ITEM = cn(
  'h-auto min-h-9 w-full gap-2.5 rounded-md px-1.5 py-1.5 text-left text-sm leading-snug text-sidebar-foreground',
  'in-data-[mobile=true]:min-h-10 pointer-coarse:min-h-10',
  '[&>span:last-child]:whitespace-normal! [&>span:last-child]:[overflow-wrap:anywhere]',
  'hover:bg-sidebar-accent hover:text-sidebar-accent-foreground',
  ...ACTIVE_FILL,
  '[&>svg:first-child]:size-6 [&>svg:first-child]:shrink-0 [&>svg:first-child]:rounded-sm [&>svg:first-child]:p-1',
  '[&>svg:first-child]:bg-sidebar-accent/60 [&>svg:first-child]:text-sidebar-foreground/80 [&>svg:first-child]:transition-colors',
  '[&:hover>svg:first-child]:bg-sidebar-accent-foreground/10 [&:hover>svg:first-child]:text-sidebar-accent-foreground',
  '[&[data-active=true]>svg:first-child]:bg-sidebar-primary-foreground/15 [&[data-active=true]>svg:first-child]:text-sidebar-primary-foreground',
  '[&[data-active=true]:hover>svg:first-child]:bg-sidebar-primary-foreground/20 [&[data-active=true]:hover>svg:first-child]:text-sidebar-primary-foreground',
)

/**
 * İzleme alt grubu başlığı (2026-11-05 akordeon): alt sekme satırıyla aynı kutucuk, yarı kalın yazı; ad SARAR (uzun İngilizce
 * adlar dar kenar çubuğunda kırpılmaz) → sabit yükseklik yerine en az 36 px (telefon çekmecesinde ve dokunmatikte 40 px).
 */
export const NAV_SUB_GROUP = cn(
  'h-auto min-h-9 w-full gap-2.5 rounded-md px-1.5 py-1.5 text-left text-sm font-medium text-sidebar-foreground/90',
  'in-data-[mobile=true]:min-h-10 pointer-coarse:min-h-10',
  'hover:bg-sidebar-accent hover:text-sidebar-accent-foreground data-[state=open]:text-sidebar-foreground',
  '[&>svg:first-child]:size-6 [&>svg:first-child]:shrink-0 [&>svg:first-child]:rounded-sm [&>svg:first-child]:p-1',
  '[&>svg:first-child]:bg-sidebar-accent/60 [&>svg:first-child]:text-sidebar-foreground/80 [&>svg:first-child]:transition-colors',
  '[&:hover>svg:first-child]:bg-sidebar-accent-foreground/10 [&:hover>svg:first-child]:text-sidebar-accent-foreground',
)

/** Grup etiketi: küçük, büyük harf, harf aralıklı; 2026-12-24'ten daha okunur (%60 → %75 opaklık). */
export const NAV_GROUP_LABEL = 'h-7 px-2 text-[11px] font-semibold tracking-[0.12em] text-sidebar-foreground/75 uppercase'
