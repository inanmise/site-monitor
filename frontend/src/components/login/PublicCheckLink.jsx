import { ShieldCheck, ArrowRight } from 'lucide-react'
import { useT } from '../../i18n/index.jsx'
import { useBranding } from '../../contexts/BrandingProvider.jsx'
import { PUBLIC_CHECK_PATH } from '../../pages/publicTlsCheckModel.js'
import { Button } from '@/components/shadcn/button'

/**
 * `/check` oturumsuz SSL / TLS denetleyicisine hızlı geçiş (2026-12-10). Yalnız sunucu `public_check === true`
 * dediğinde çizilir (`GET /api/branding`, `site.monitor.public-check.enabled`); alan yoksa (eski sunucu) ya da false ise
 * hiç çizilmez — kapalı uca giden ölü bağlantı olmaz. Kart görünümlü sade bir bağlantı (formu bastırmaz): ikon kutucuğu,
 * başlık + kısa açıklama, ok. Metin SARAR (adı ve dil uzunluğu ne olursa olsun kesilmez), dokunmatikte ≥ 40 px.
 */
export function publicCheckEnabled(branding) {
  return branding?.public_check === true
}

export default function PublicCheckLink({ className = '' }) {
  const t = useT()
  const { branding } = useBranding()
  if (!publicCheckEnabled(branding)) return null
  // Koyu tanıtım alanında, başlığın hemen altında (2026-12-10, kullanıcı isteği: "login sayfasında uygun bir yere"):
  // formun en altında dizüstünde ekranın kıyısında, telefonda ekranın altında kalıyordu. Panel her ekranda (geniş ekranda
  // sol sütun, telefon / tablette üst bant) ilk bakışta görünür. Panel her temada koyu olduğundan renkler sabit beyaz tonlar.
  return (
    <Button asChild variant="outline"
      className={`h-auto min-h-12 w-full max-w-md justify-start gap-3 self-start border-white/20 bg-white/5 px-3 py-2.5 text-left text-white whitespace-normal shadow-none hover:bg-white/10 hover:text-white focus-visible:ring-white/40 dark:border-white/20 dark:bg-white/5 dark:hover:bg-white/10 ${className}`}>
      <a href={PUBLIC_CHECK_PATH} data-slot="login-public-check">
        <ShieldCheck aria-hidden="true" className="size-8 shrink-0 rounded-md bg-white/10 p-1.5 text-emerald-300" />
        <span className="flex min-w-0 flex-1 flex-col gap-0.5">
          <span className="font-medium leading-snug [overflow-wrap:anywhere]">{t('login.publicCheckTitle')}</span>
          <span className="text-xs leading-snug font-normal text-white/70 [overflow-wrap:anywhere]">
            {t('login.publicCheckDesc')}
          </span>
        </span>
        <ArrowRight aria-hidden="true" className="shrink-0 text-white/70" />
      </a>
    </Button>
  )
}
