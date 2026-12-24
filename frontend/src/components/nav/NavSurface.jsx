import { useTheme } from '../../i18n/theme.jsx'
import { cn } from '@/lib/utils'

/** Koyu lacivert menü yüzeyi hangi temada (2026-12-24): yalnız temel açık tema. Diğer temaların kendi kenar çubuğu rengi var. */
export const NAVY_SURFACE_THEMES = Object.freeze(['light'])

/** Etkin tema (önizleme dahil) koyu lacivert menü yüzeyi mi kullanır? */
export function navSurfaceOf(theme) {
  return NAVY_SURFACE_THEMES.includes(theme) ? 'navy' : null
}

/**
 * Kenar çubuğu içeriğinin yüzeyi (2026-12-24, kullanıcı kararı "Koyu lacivert panel": "sol taraftaki ana menüyü daha belirgin
 * görünür hale getirelim, profesyonel bir görüntü olsun").
 *
 * Temel açık temada menü, sayfadan net ayrışan koyu lacivert bir panele döner: yüzey `data-scheme="dark"` +
 * `data-nav-surface="navy"` taşır → iç içe koyu şema ile `dark:` yardımcıları ve koyu jetonlar (Kbd, rozet, kart) menünün
 * içinde geçerli olur, `styles/globals.css`'teki lacivert blok da --sidebar jetonlarını koyar. Diğer temalarda yüzey işaretsizdir
 * ve görünüm değişmez. Masaüstü kabuğunda da telefon çekmecesinde de (shadcn Sheet) aynı sarmalayıcı kullanılır: shadcn
 * `Sidebar` mobilde ek özellikleri içerik paneline geçirmediği için işaret çocuk sarmalayıcıdadır, zemini de kendisi boyar.
 * Ipucu / açılır menü / kullanıcı menüsü gövdeye taşınır → sayfanın açık görünümünde kalır.
 */
export default function NavSurface({ children, className }) {
  const { theme } = useTheme()
  const surface = navSurfaceOf(theme)
  return (
    <div data-slot="nav-surface" data-nav-surface={surface || undefined} data-scheme={surface ? 'dark' : undefined}
      className={cn('flex h-full min-h-0 w-full flex-col bg-sidebar text-sidebar-foreground', surface && '[color-scheme:dark]', className)}>
      {children}
    </div>
  )
}
