import { useCallback, useEffect, useId, useRef, useState } from 'react'
import { Eye, EyeOff } from 'lucide-react'
import { api } from '../../api/client'
import { useT } from '../../i18n/index.jsx'
import AlertBanner from '../ui/AlertBanner.jsx'
import { Spinner } from '../ui/Progress.jsx'
import { Button } from '@/components/shadcn/button'
import { Checkbox } from '@/components/shadcn/checkbox'
import { Label } from '@/components/shadcn/label'
import { cn } from '@/lib/utils'
import { CopyTextButton } from './HeartbeatExamples.jsx'
import { errorTextKey, isGone, isOldServer } from './heartbeatModel.js'

/** Gösterilen anahtar bu süre sonra kendiliğinden gizlenir (k6 gizli değer göstermeyle aynı süre). */
export const KEY_REVEAL_TTL_MS = 30_000

const IDLE = Object.freeze({ phase: 'idle' })

/**
 * Gösterilen değerin hangi anahtara ait olduğunu söyleyen kimlik (saf — test edilir): izleme + anahtar ipucu + oluşturulma
 * zamanı + anahtar var mı. Anahtar yenilenince (ya da ilk kez oluşturulunca) değişir; kanca gösterilen değeri o anda düşürür
 * (eski, belki artık geçersiz anahtar ekranda ve örneklerde kalmasın).
 */
export function revealKeyIdentity(m) {
  if (m == null || m.id == null) return ''
  return [String(m.id), m.has_key === true ? '1' : '0', m.key_hint ?? '', m.key_created_at ?? ''].join('|')
}

/**
 * Sunucu yanıtını ekrandaki duruma çevirir (saf — test edilir). Anahtar YALNIZ başarılı yanıtta ve metin olarak kabul edilir.
 * @returns {{phase:'shown', value:string, hint:string|null} | {phase:'error', message:string, code?:string}}
 */
export function revealOutcome(res, t) {
  if (res?.success && res.data && typeof res.data.key === 'string' && res.data.key) {
    return { phase: 'shown', value: res.data.key, hint: typeof res.data.key_hint === 'string' ? res.data.key_hint : null }
  }
  if (isOldServer(res)) return { phase: 'error', code: 'unsupported', message: t('hbm.key.revealUnsupported') }
  if (isGone(res)) return { phase: 'error', code: 'gone', message: t('hbm.key.revealGone') }
  if (res?.code === 'RATE_LIMITED' || res?.status === 429) {
    const raw = Number(res?.retry_after_seconds ?? res?.retryAfter)
    const secs = Number.isFinite(raw) && raw > 0 ? Math.ceil(raw) : 60
    return { phase: 'error', code: 'RATE_LIMITED', message: t('hbm.key.revealLimited', secs) }
  }
  const key = errorTextKey(res?.code)
  if (key) return { phase: 'error', code: res.code, message: t(key) }
  return { phase: 'error', message: (typeof res?.error === 'string' && res.error) || t('hbm.key.revealFailed') }
}

/**
 * Kayıtlı nabız anahtarını yeniden gösterme (2026-12-25): `POST /api/monitoring/heartbeat/{id}/key/reveal`.
 *
 * <p>Değer YALNIZ bu kancanın durumunda yaşar — taslağa, yerel depoya, URL'ye, tosta yazılmaz. 30 sn sonra, pencere odağı
 * kaybedilince (`blur`), sekme gizlenince (`visibilitychange`), sayfadan çıkılınca (`pagehide`), bileşen kalkınca ya da başka
 * izlemeye geçilince ya da anahtar yenilenince (`keyIdentity` değişir — {@link revealKeyIdentity}) gizlenir. Gizlendikten
 * sonra gelen geç yanıt atılır (sıra numarası); süren istek iptal edilir.
 */
export function useHeartbeatKeyReveal(monitorId, keyIdentity = '') {
  const t = useT()
  const [state, setState] = useState(IDLE)
  const resetKey = `${monitorId ?? ''}#${keyIdentity ?? ''}`
  const [forKey, setForKey] = useState(resetKey)
  const seq = useRef(0)
  const ctrl = useRef(null)

  // Başka izlemeye geçiş ya da anahtar yenilendi: değer hemen düşer (render sırasında ayarlanır — etkide sıfırlamak ilk
  // tıklamayı geri alabilir)
  if (forKey !== resetKey) {
    setForKey(resetKey)
    setState(IDLE)
  }

  const hide = useCallback(() => {
    seq.current += 1
    ctrl.current?.abort()
    ctrl.current = null
    setState(IDLE)
  }, [])

  // İzleme / anahtar değişince ya da bileşen kalkınca süren isteği bırak, geç yanıtı yok say (yenilemeden önce başlamış bir
  // gösterme isteği ESKİ anahtarı getirebilir)
  useEffect(() => () => {
    seq.current += 1
    ctrl.current?.abort()
    ctrl.current = null
  }, [resetKey])

  const active = state.phase === 'shown' || state.phase === 'loading'
  useEffect(() => {
    if (state.phase !== 'shown') return undefined
    const timer = setTimeout(hide, KEY_REVEAL_TTL_MS)
    return () => clearTimeout(timer)
  }, [state, hide])

  useEffect(() => {
    if (!active) return undefined
    const onVisibility = () => { if (document.visibilityState === 'hidden') hide() }
    window.addEventListener('blur', hide)
    window.addEventListener('pagehide', hide)
    document.addEventListener('visibilitychange', onVisibility)
    return () => {
      window.removeEventListener('blur', hide)
      window.removeEventListener('pagehide', hide)
      document.removeEventListener('visibilitychange', onVisibility)
    }
  }, [active, hide])

  const reveal = useCallback(async () => {
    if (monitorId == null) return
    const my = ++seq.current
    ctrl.current?.abort()
    const ac = new AbortController()
    ctrl.current = ac
    setState({ phase: 'loading' })
    let res
    try {
      res = await api.monitoring.revealHeartbeatKey(monitorId, { signal: ac.signal })
    } catch (e) {
      if (my !== seq.current) return
      ctrl.current = null
      setState({ phase: 'error', message: e?.message || t('hbm.key.revealFailed') })
      return
    }
    if (my !== seq.current) return
    ctrl.current = null
    setState(revealOutcome(res, t))
  }, [monitorId, t])

  return { state, reveal, hide }
}

/**
 * Bağlantı sekmesindeki anahtar gösterme bölümü: "Anahtarı göster" düğmesi + yerinde salt okunur değer (Kopyala, Gizle) +
 * "Örneklerde anahtarımı göster" seçimi. Kanca ({@link useHeartbeatKeyReveal}) ÇAĞIRANDADIR (`reveal` prop'u): sekme aynı
 * değeri örneklere de verebilsin diye. Düğme yalnız `can_reveal_key`; eski anahtar (`key_viewable === false`) için soluk not +
 * yenileme önerisi (düğme çizilmez).
 *
 * Test kancaları: `hbm-key-reveal` (+ `data-state`), düğme `hbm-key-show`, değer `hbm-key-value`, gizle `hbm-key-hide`,
 * kopyala `hbm-key-copy`, seçim `hbm-key-in-examples`, not `hbm-key-not-viewable`, hata `hbm-key-error`.
 */
export function HeartbeatKeyRevealSection({ monitor: m, reveal: r, useInExamples, onUseInExamples, className }) {
  const t = useT()
  const valueId = useId()
  const toggleId = useId()
  const state = r?.state || IDLE
  const shown = state.phase === 'shown'

  if (m?.has_key !== true) return null
  // Eski sunucu alanı göndermez → düğme yok (uç 404 / 405 verirdi)
  if (m?.can_reveal_key !== true) return null
  if (m?.key_viewable === false) {
    return <p data-slot="hbm-key-not-viewable" className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('hbm.key.notViewable')}</p>
  }

  return (
    <div data-slot="hbm-key-reveal" data-state={state.phase} className={cn('flex min-w-0 flex-col gap-2', className)}>
      {!shown && (
        <div>
          <Button type="button" variant="outline" size="sm" data-slot="hbm-key-show" className="pointer-coarse:h-10"
            disabled={state.phase === 'loading'} aria-busy={state.phase === 'loading' || undefined} onClick={r?.reveal}>
            {state.phase === 'loading' ? <Spinner decorative size={16} /> : <Eye aria-hidden="true" />}
            {t('hbm.key.show')}
          </Button>
        </div>
      )}
      {state.phase === 'error' && (
        <AlertBanner tone="danger" role="alert" className="mb-0" onDismiss={r?.hide} dismissLabel={t('hbm.key.dismiss')}>
          <span data-slot="hbm-key-error" data-code={state.code || undefined} className="[overflow-wrap:anywhere]">{state.message}</span>
        </AlertBanner>
      )}
      {shown && (
        <div className="flex min-w-0 flex-col gap-2 rounded-md border bg-muted/40 p-3">
          <span id={valueId} className="text-xs font-semibold text-muted-foreground">{t('hbm.key.valueLabel')}</span>
          <pre aria-labelledby={valueId} data-slot="hbm-key-value" tabIndex={0} data-1p-ignore="true" data-lpignore="true"
            className="m-0 rounded-md border bg-background p-2 font-mono text-[13px] whitespace-pre-wrap [overflow-wrap:anywhere] text-foreground select-all focus-visible:ring-[3px] focus-visible:ring-ring/50 focus-visible:outline-none">
            <code>{state.value}</code>
          </pre>
          <div className="flex min-w-0 flex-wrap items-center gap-2">
            <CopyTextButton value={state.value} label={t('hbm.reveal.copyKey')} slot="hbm-key-copy" />
            <Button type="button" variant="outline" size="sm" data-slot="hbm-key-hide" className="pointer-coarse:h-10" onClick={r?.hide}>
              <EyeOff aria-hidden="true" />{t('hbm.key.hide')}
            </Button>
          </div>
          <div className="flex min-w-0 items-center gap-2">
            <Checkbox id={toggleId} data-slot="hbm-key-in-examples" checked={useInExamples === true}
              onCheckedChange={(v) => onUseInExamples?.(v === true)} />
            <Label htmlFor={toggleId} className="cursor-pointer text-xs font-normal [overflow-wrap:anywhere]">{t('hbm.key.useInExamples')}</Label>
          </div>
          <p className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('hbm.key.autoHide', Math.round(KEY_REVEAL_TTL_MS / 1000))}</p>
        </div>
      )}
    </div>
  )
}
