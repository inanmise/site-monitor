import { useId, useState } from 'react'
import { KeyRound, TriangleAlert } from 'lucide-react'
import { useT } from '../../i18n/index.jsx'
import { useDialog } from '../ui/Dialog.jsx'
import ModalShell from '../ui/ModalShell.jsx'
import AlertBanner from '../ui/AlertBanner.jsx'
import { PHONE_FULLSCREEN } from '../ui/modalClasses.js'
import { Button } from '@/components/shadcn/button'
import { Checkbox } from '@/components/shadcn/checkbox'
import { Label } from '@/components/shadcn/label'
import { formatDateSec } from '../../api/client'
import HeartbeatExamples, { CodeBlock } from './HeartbeatExamples.jsx'
import HeartbeatGuideButton from './HeartbeatGuideButton.jsx'
import { KEY_ENV, absolutePingUrl } from './heartbeatModel.js'

/**
 * Yeni anahtarı gösteren pencere (Nabız İzleme, 2026-11-26; 2026-12-25'ten beri anahtar şifreli saklanır ve yenileyebilen
 * kişi Bağlantı sekmesinden yeniden görebilir — pencere yine "şimdi kopyalayın" der, çünkü yeniden görmek yetki ister).
 *
 * <p>Anahtar bu bileşenin durumuna girmez: çağıran sayfa onu bir `ref`te tutar (`keyRef.current`) ve pencere kapanınca
 * ref'i boşaltır. Böylece anahtar React durum ağacında, yerel depolamada, taslakta, URL'de, tostta YOK; pencere
 * kapandıktan sonra hiçbir yoldan geri okunamaz. Kod bloğu seçilebilir (kopyalama çalışmazsa elle seçilir).
 *
 * <p>Kapatma ONAY ister ("Anahtarı kaydettim" işaretlenmediyse). Örtü tıklaması ve Escape pencereyi kapatmaz.
 *
 * Test kancaları: kök `hbm-reveal` (+ `data-kind` created|rotated), anahtar `hbm-reveal-key`, adres `hbm-reveal-url`,
 * onay kutusu `hbm-reveal-saved`, kapat `hbm-reveal-close`, kılavuz `hbm-reveal-guide`.
 */
export default function HeartbeatKeyRevealDialog({ open, keyRef, name, pingUrl, kind = 'created', prevExpiresAt = null, onClose }) {
  const t = useT()
  const { showConfirm } = useDialog()
  const [saved, setSaved] = useState(false)
  const savedId = useId()
  if (!open) return null
  const key = keyRef?.current || ''
  const url = absolutePingUrl(pingUrl)

  async function requestClose() {
    if (!saved) {
      const ok = await showConfirm({
        title: t('hbm.reveal.closeTitle'), message: t('hbm.reveal.closeMsg'),
        confirmText: t('hbm.reveal.closeConfirm'), cancelText: t('hbm.reveal.closeCancel'), variant: 'danger',
      })
      if (!ok) return
    }
    setSaved(false)
    onClose?.()
  }

  return (
    <ModalShell open onClose={requestClose} icon={KeyRound} size="lg" dismissOnBackdrop={false} dismissOnEscape={false} scrollBody
      title={kind === 'rotated' ? t('hbm.reveal.titleRotated') : t('hbm.reveal.title')}
      className={PHONE_FULLSCREEN}
      footer={<>
        <div className="mr-auto flex min-w-0 items-center gap-2">
          <Checkbox id={savedId} data-slot="hbm-reveal-saved" checked={saved} onCheckedChange={(v) => setSaved(v === true)} />
          <Label htmlFor={savedId} className="cursor-pointer text-sm font-normal [overflow-wrap:anywhere]">{t('hbm.reveal.saved')}</Label>
        </div>
        <Button type="button" data-slot="hbm-reveal-close" className="pointer-coarse:h-10" onClick={requestClose}>{t('hbm.reveal.done')}</Button>
      </>}>
      <div data-slot="hbm-reveal" data-kind={kind} className="flex min-w-0 flex-col gap-4">
        <AlertBanner tone="warning" icon={TriangleAlert} title={t('hbm.reveal.onceTitle')} className="mb-0">
          <span className="[overflow-wrap:anywhere]">{t('hbm.reveal.onceBody', name || '')}</span>
        </AlertBanner>
        {kind === 'rotated' && prevExpiresAt && (
          <AlertBanner tone="info" className="mb-0">
            <span className="[overflow-wrap:anywhere]">{t('hbm.reveal.prevValid', formatDateSec(prevExpiresAt))}</span>
          </AlertBanner>
        )}
        {kind === 'rotated' && !prevExpiresAt && (
          <p className="m-0 text-sm text-muted-foreground [overflow-wrap:anywhere]">{t('hbm.reveal.prevRevoked')}</p>
        )}
        <CodeBlock slot="hbm-reveal-key" title={t('hbm.reveal.keyLabel')} code={key} copyLabel={t('hbm.reveal.copyKey')} />
        <p className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('hbm.reveal.storeHint', KEY_ENV)}</p>
        {url.url && (
          <CodeBlock slot="hbm-reveal-url" title={t('hbm.conn.pingUrl')} code={url.url} copyLabel={t('hbm.conn.copyUrl')} />
        )}
        {url.relative && <p className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('hbm.conn.relativeNote')}</p>}
        <section className="flex min-w-0 flex-col gap-2">
          <h3 className="m-0 text-sm font-semibold">{t('hbm.ex.title')}</h3>
          <HeartbeatExamples pingUrl={url.url} keyValue={key || null} />
          <div>
            <HeartbeatGuideButton monitor={{ name, ping_url: pingUrl }} variant="link" slot="hbm-reveal-guide" label={t('hbm.guide.openFull')} />
          </div>
        </section>
      </div>
    </ModalShell>
  )
}
