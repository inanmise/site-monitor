import { useState } from 'react'
import { KeyRound, RefreshCw } from 'lucide-react'
import { api } from '../../api/client'
import { useT } from '../../i18n/index.jsx'
import ModalShell from '../ui/ModalShell.jsx'
import AlertBanner from '../ui/AlertBanner.jsx'
import SegmentedControl from '../ui/SegmentedControl.jsx'
import { Button } from '@/components/shadcn/button'
import { OVERLAP_OPTIONS, errorTextKey, extractKeyResponse, isOldServer } from './heartbeatModel.js'

/** Örtüşme seçeneğinin etiketi. */
const OVERLAP_LABEL = { 0: 'hbm.rotate.overlap0', 60: 'hbm.rotate.overlap60', 1440: 'hbm.rotate.overlap1440' }

/**
 * Anahtarı oluştur / yenile onayı (Nabız İzleme, 2026-11-26). `POST /monitoring/heartbeat/{id}/key`.
 *
 * <p>Anahtarı olan izlemede eski anahtarın ne kadar daha geçerli kalacağı seçilir (hemen / 1 saat / 1 gün — işin
 * sunucularındaki anahtar o sürede değiştirilir). `expected_hint`: pencere açılırken görülen anahtar ipucu — başka biri
 * arada yenilediyse sunucu 409 `HEARTBEAT_KEY_CHANGED` verir ve hiçbir şey değişmez (ikinci yenileme ilkinin anahtarını
 * sessizce geçersiz kılmasın). Yalnız izlemenin KENDİ takımı yenileyebilir (paylaşımla 403 `HEARTBEAT_KEY_OWN_TEAM`).
 *
 * <p>Başarıda yeni anahtar `onDone({ key, row, prevExpiresAt })` ile ÇAĞIRANA verilir (o, açılış penceresinin ref'ine
 * koyar) — bu bileşen anahtarı durumunda tutmaz. Hata pencerede söylenir; yanıtsız / eski sunucu ayrı metin.
 *
 * Test kancaları: `hbm-rotate` (+ `data-mode` create|rotate), seçim `hbm-rotate-overlap`, hata `hbm-rotate-error`
 * (+ `data-code`), onay `hbm-rotate-confirm`.
 */
export default function HeartbeatRotateKeyDialog({ monitor: m, onClose, onDone, onConflict }) {
  const t = useT()
  const hasKey = m?.has_key === true
  const [overlap, setOverlap] = useState(0)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState(null)   // { code, text }

  async function confirm() {
    if (busy || !m) return
    setBusy(true); setError(null)
    try {
      const body = { overlap_minutes: hasKey ? overlap : 0 }
      if (hasKey && m.key_hint) body.expected_hint = m.key_hint
      const res = await api.monitoring.rotateHeartbeatKey(m.id, body)
      if (res?.success) {
        const out = extractKeyResponse(res)
        if (!out.key) { setError({ code: 'NO_KEY', text: t('hbm.rotate.noKey') }); return }
        onDone?.(out)
        return
      }
      if (isOldServer(res)) { setError({ code: 'OLD_SERVER', text: t('hbm.rotate.unsupported') }); return }
      const key = errorTextKey(res?.code)
      if (res?.code === 'HEARTBEAT_KEY_CHANGED') onConflict?.()
      setError({ code: res?.code || 'ERROR', text: key ? t(key) : (res?.error || t('hbm.rotate.failed')) })
    } catch (e) {
      setError({ code: 'NETWORK_ERROR', text: e?.message || t('hbm.rotate.failed') })
    } finally {
      setBusy(false)
    }
  }

  return (
    <ModalShell open onClose={onClose} icon={KeyRound} size="md" busy={busy} dismissOnBackdrop={false}
      title={hasKey ? t('hbm.rotate.title') : t('hbm.rotate.titleCreate')}
      footer={<>
        <Button type="button" variant="secondary" className="pointer-coarse:h-10" onClick={onClose} disabled={busy}>{t('hbm.rotate.cancel')}</Button>
        <Button type="button" data-slot="hbm-rotate-confirm" variant={hasKey ? 'destructive' : 'default'} className="pointer-coarse:h-10"
          onClick={confirm} disabled={busy} aria-busy={busy || undefined}>
          <RefreshCw aria-hidden="true" className={busy ? 'animate-spin' : undefined} />
          {hasKey ? t('hbm.rotate.confirm') : t('hbm.rotate.confirmCreate')}
        </Button>
      </>}>
      <div data-slot="hbm-rotate" data-mode={hasKey ? 'rotate' : 'create'} className="flex min-w-0 flex-col gap-3">
        <p className="m-0 text-sm [overflow-wrap:anywhere]">
          {hasKey ? t('hbm.rotate.body', m?.name || '') : t('hbm.rotate.bodyCreate', m?.name || '')}
        </p>
        {hasKey && (
          <div className="flex min-w-0 flex-col gap-1.5">
            <span id="hbm-rotate-overlap-label" className="text-sm font-semibold">{t('hbm.rotate.overlapLabel')}</span>
            <div data-slot="hbm-rotate-overlap">
              <SegmentedControl value={overlap} onChange={setOverlap} ariaLabel={t('hbm.rotate.overlapLabel')}
                options={OVERLAP_OPTIONS.map((v) => ({ value: v, label: t(OVERLAP_LABEL[v]) }))}
                className="flex w-full flex-wrap" itemClassName="flex-1 basis-24" />
            </div>
            <p className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">
              {overlap === 0 ? t('hbm.rotate.overlapHint0') : t('hbm.rotate.overlapHint')}
            </p>
          </div>
        )}
        {error && (
          <AlertBanner tone="danger" role="alert" className="mb-0">
            <span data-slot="hbm-rotate-error" data-code={error.code} className="[overflow-wrap:anywhere]">{error.text}</span>
          </AlertBanner>
        )}
      </div>
    </ModalShell>
  )
}
