import { useState } from 'react'
import { KeyRound, RefreshCw, ShieldCheck, ShieldOff, Unplug } from 'lucide-react'
import { api, formatDateSec } from '../../api/client'
import { useT } from '../../i18n/index.jsx'
import AlertBanner from '../ui/AlertBanner.jsx'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import HeartbeatExamples, { CodeBlock } from './HeartbeatExamples.jsx'
import { KEY_HEADER, absolutePingUrl, errorTextKey, isOldServer, overlapActive } from './heartbeatModel.js'

const SECTION = 'flex min-w-0 flex-col gap-2'
const H = 'm-0 text-sm font-semibold'

/**
 * Detay penceresinin "Bağlantı" sekmesi (Nabız İzleme, 2026-11-26): işin SiteMonitor'e nasıl sinyal göndereceği.
 *
 * <p>Ping adresi (tam URL — sunucunun `ping_url`'i göreliyse tarayıcının kökü eklenir ve bunu söyler), üç uç (başarı /
 * `/fail` / `/start`), başlıklar, anahtar bilgisi (yalnız İPUCU — anahtarın kendisi sayfada asla yoktur; yalnız oluşturma /
 * yenileme anında bir kez gösterilir), önceki anahtarın örtüşme süresi + "şimdi geçersiz kıl", izinli kaynaklar ve hazır
 * örnekler (anahtar ortam değişkeninden). Yenileme düğmesi yalnız `can_rotate_key` (izlemenin kendi takımı).
 *
 * Test kancaları: `hbm-conn`, `hbm-conn-url`, `hbm-conn-key` (+ `data-has-key`), `hbm-conn-rotate`, `hbm-conn-prev`,
 * `hbm-conn-revoke`, `hbm-conn-sources`, `hbm-conn-grant-note`, `hbm-conn-runid` (run_id önerisi).
 */
export default function HeartbeatConnectionTab({ monitor: m, onRotate, onChanged }) {
  const t = useT()
  const [revoking, setRevoking] = useState(false)
  const [revokeError, setRevokeError] = useState(null)
  const url = absolutePingUrl(m?.ping_url)
  const canRotate = m?.can_rotate_key === true
  const sources = Array.isArray(m?.allowed_sources) ? m.allowed_sources.filter(Boolean) : []

  async function revokePrevious() {
    if (revoking || !m) return
    setRevoking(true); setRevokeError(null)
    try {
      const res = await api.monitoring.revokePreviousHeartbeatKey(m.id)
      if (res?.success) {
        const row = res.data && typeof res.data === 'object' && res.data.id != null ? res.data : { ...m, prev_key_expires_at: null }
        onChanged?.(row)
        return
      }
      if (isOldServer(res)) { setRevokeError(t('hbm.rotate.unsupported')); return }
      const key = errorTextKey(res?.code)
      setRevokeError(key ? t(key) : (res?.error || t('hbm.conn.revokeFailed')))
    } catch (e) {
      setRevokeError(e?.message || t('hbm.conn.revokeFailed'))
    } finally {
      setRevoking(false)
    }
  }

  return (
    <div data-slot="hbm-conn" className="flex min-w-0 flex-col gap-5">
      <section className={SECTION}>
        <h3 className={H}>{t('hbm.conn.pingUrl')}</h3>
        {url.url
          ? <CodeBlock slot="hbm-conn-url" code={url.url} copyLabel={t('hbm.conn.copyUrl')} />
          : <p className="m-0 flex items-center gap-1.5 text-sm text-muted-foreground"><Unplug aria-hidden="true" className="size-4" />{t('hbm.conn.noUrl')}</p>}
        {url.relative && <p className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('hbm.conn.relativeNote')}</p>}
        <ul className="m-0 flex list-none flex-col gap-1 p-0 text-xs text-muted-foreground">
          <li className="[overflow-wrap:anywhere]"><code className="font-mono text-foreground">POST …</code> — {t('hbm.conn.endpointSuccess')}</li>
          <li className="[overflow-wrap:anywhere]"><code className="font-mono text-foreground">POST …/fail</code> — {t('hbm.conn.endpointFail')}</li>
          <li className="[overflow-wrap:anywhere]"><code className="font-mono text-foreground">POST …/start</code> — {t('hbm.conn.endpointStart')}</li>
        </ul>
        <p className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('hbm.conn.headers', KEY_HEADER)}</p>
        <p className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]" data-slot="hbm-conn-runid">{t('hbm.conn.runIdHint')}</p>
      </section>

      <section className={SECTION} data-slot="hbm-conn-key" data-has-key={m?.has_key === true ? 'true' : 'false'}>
        <h3 className={H}>{t('hbm.conn.keyTitle')}</h3>
        {m?.has_key === true ? (
          <div className="flex min-w-0 flex-wrap items-center gap-x-3 gap-y-1.5 text-sm">
            <KeyRound aria-hidden="true" className="size-4 shrink-0 text-muted-foreground" />
            {m.key_hint && (
              <Badge variant="outline" className="h-auto rounded-md px-1.5 py-0.5 font-mono text-xs whitespace-normal [overflow-wrap:anywhere]">
                {t('hbm.conn.keyHint', m.key_hint)}
              </Badge>
            )}
            {m.key_created_at && (
              <span className="min-w-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">
                {m.key_created_by_name
                  ? t('hbm.conn.keyCreatedBy', formatDateSec(m.key_created_at), m.key_created_by_name)
                  : t('hbm.conn.keyCreated', formatDateSec(m.key_created_at))}
              </span>
            )}
          </div>
        ) : (
          <AlertBanner tone="warning" className="mb-0"><span className="[overflow-wrap:anywhere]">{t('hbm.conn.noKey')}</span></AlertBanner>
        )}
        <p className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('hbm.conn.keyNeverShown')}</p>
        {overlapActive(m) && (
          <div data-slot="hbm-conn-prev" className="flex min-w-0 flex-wrap items-center gap-2 rounded-md border bg-muted/40 px-3 py-2 text-xs">
            <span className="min-w-0 flex-1 basis-48 [overflow-wrap:anywhere]">{t('hbm.conn.prevValid', formatDateSec(m.prev_key_expires_at))}</span>
            {canRotate && (
              <Button type="button" size="sm" variant="outline" data-slot="hbm-conn-revoke" className="pointer-coarse:h-10"
                onClick={revokePrevious} disabled={revoking} aria-busy={revoking || undefined}>
                <ShieldOff aria-hidden="true" />{t('hbm.conn.revokePrev')}
              </Button>
            )}
          </div>
        )}
        {revokeError && <AlertBanner tone="danger" role="alert" className="mb-0"><span className="[overflow-wrap:anywhere]">{revokeError}</span></AlertBanner>}
        {canRotate ? (
          <div>
            <Button type="button" variant={m?.has_key ? 'outline' : 'default'} size="sm" data-slot="hbm-conn-rotate" className="pointer-coarse:h-10"
              onClick={() => onRotate?.(m)}>
              <RefreshCw aria-hidden="true" />{m?.has_key ? t('hbm.conn.rotate') : t('hbm.card.createKey')}
            </Button>
          </div>
        ) : (
          <p data-slot="hbm-conn-grant-note" className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('hbm.conn.rotateOwnTeam')}</p>
        )}
      </section>

      <section className={SECTION} data-slot="hbm-conn-sources">
        <h3 className={H}>{t('hbm.conn.sources')}</h3>
        {sources.length ? (
          <>
            <p className="m-0 flex items-center gap-1.5 text-xs text-muted-foreground"><ShieldCheck aria-hidden="true" className="size-3.5" />{t('hbm.conn.sourcesOnly')}</p>
            <ul className="m-0 flex list-none flex-wrap gap-1.5 p-0">
              {sources.map((s) => (
                <li key={s}><Badge variant="secondary" className="h-auto rounded-md px-1.5 py-0.5 font-mono text-xs whitespace-normal [overflow-wrap:anywhere]">{s}</Badge></li>
              ))}
            </ul>
          </>
        ) : <p className="m-0 text-xs text-muted-foreground">{t('hbm.conn.sourcesAny')}</p>}
      </section>

      <section className={SECTION}>
        <h3 className={H}>{t('hbm.ex.title')}</h3>
        <HeartbeatExamples pingUrl={url.url} />
      </section>
    </div>
  )
}
