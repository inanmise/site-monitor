import { ShieldCheck, ExternalLink } from 'lucide-react'
import { useT } from '../../i18n/index.jsx'
import { useBranding } from '../../contexts/BrandingProvider.jsx'
import { PUBLIC_CHECK_PATH } from '../../pages/publicTlsCheckModel.js'
import { publicCheckEnabled } from '../login/PublicCheckLink.jsx'
import { SidebarMenuButton, SidebarMenuItem } from '@/components/shadcn/sidebar'
import { NAV_ITEM } from './navStyles.js'

/**
 * Kenar menüsünün alt (ikincil) bölümünde oturumsuz SSL / TLS denetleyicisine (/check) DIŞ bağlantı (2026-12-10).
 * Bir sekme DEĞİL (VALID_TABS / pageMeta'ya girmez): `/check` App'siz çizilen ayrı bir sayfa, bu yüzden YENİ SEKMEDE açılır
 * (çalışan oturum ve açık pencereler korunur). Yalnız sunucu `public_check === true` derse çizilir (eski sunucu / kapalı
 * özellik = öğe yok). İkon kipinde ipucu (tooltip) ad olur; telefon çekmecesinde tıklayınca çekmece kapanır.
 */
export default function NavPublicCheckItem({ onNavigate }) {
  const t = useT()
  const { branding } = useBranding()
  if (!publicCheckEnabled(branding)) return null
  const label = t('nav.publicCheck')
  return (
    <SidebarMenuItem>
      <SidebarMenuButton asChild tooltip={label} className={NAV_ITEM}>
        <a href={PUBLIC_CHECK_PATH} target="_blank" rel="noopener noreferrer" data-nav-external="public-check"
          onClick={() => onNavigate?.()}>
          <ShieldCheck aria-hidden="true" />
          <span className="min-w-0 flex-1">
            {label}
            <span className="sr-only"> {t('nav.publicCheckNewTab')}</span>
          </span>
          <ExternalLink aria-hidden="true" className="ml-auto size-3.5 text-sidebar-foreground/60 group-data-[collapsible=icon]:hidden" />
        </a>
      </SidebarMenuButton>
    </SidebarMenuItem>
  )
}
