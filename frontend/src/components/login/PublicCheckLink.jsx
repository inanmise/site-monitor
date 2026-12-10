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
  // Giriş formunun bulunduğu açık panelin EN ÜSTÜNDE (2026-12-11, kullanıcı isteği: "login yaptığımız beyaz yerin üstüne"):
  // koyu tanıtım alanında başlığın altında yeterince göze çarpmıyordu. Panel temaya göre açık / koyu olabildiğinden renkler
  // tema belirteçleriyle (primary vurgusu) — her temada okunur.
  return (
    <Button asChild variant="outline"
      className={`h-auto min-h-12 w-full justify-start gap-3 border-primary/40 bg-primary/5 px-3 py-2.5 text-left text-foreground whitespace-normal shadow-none hover:bg-primary/10 hover:text-foreground dark:border-primary/40 dark:bg-primary/10 dark:hover:bg-primary/15 ${className}`}>
      <a href={PUBLIC_CHECK_PATH} data-slot="login-public-check">
        <ShieldCheck aria-hidden="true" className="size-8 shrink-0 rounded-md bg-primary/10 p-1.5 text-primary" />
        <span className="flex min-w-0 flex-1 flex-col gap-0.5">
          <span className="font-medium leading-snug [overflow-wrap:anywhere]">{t('login.publicCheckTitle')}</span>
          <span className="text-xs leading-snug font-normal text-muted-foreground [overflow-wrap:anywhere]">
            {t('login.publicCheckDesc')}
          </span>
        </span>
        <ArrowRight aria-hidden="true" className="shrink-0 text-muted-foreground" />
      </a>
    </Button>
  )
}
