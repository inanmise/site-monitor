import { useCallback, useId, useState } from 'react'
import { ArrowBigUpDash } from 'lucide-react'
import { useT } from '../../i18n/index.jsx'
import { cn } from '@/lib/utils'

/**
 * Caps Lock uyarısı (D3 paketi, 2026-12-03, öneri 13): parola alanında klavye olayının `getModifierState('CapsLock')`
 * değeri okunur; açıksa alanın altında "Caps Lock açık" görünür. Yanlışlıkla açık Caps Lock kademeli kilitlemeyi
 * (30 sn → 30 dk) tetiklemesin. YALNIZ istemci ipucu: giriş isteği, kilitleme merdiveni, bilinmeyen-ad eşitliği değişmez;
 * parola değeri okunmaz.
 *
 * <p>Kullanım: `const caps = useCapsLock()` → alana `{...caps.inputProps}` ve `aria-describedby` içine `caps.hintId`;
 * altına `<CapsLockHint state={caps} />`. Durum yalnız alanın KENDİ klavye / fare olaylarından okunur (odaktan çıkınca
 * gizlenir — başka alana yazarken eski uyarı kalmaz). Tarayıcı durumu bildirmezse (eski tarayıcı) uyarı hiç çıkmaz:
 * bilinmeyen = gösterme.
 *
 * <p>Ekran okuyucu: canlı bölge (`aria-live="polite"`) HER ZAMAN DOM'da durur ve yalnız metni değişir — bölge açılırken
 * eklenseydi okuyucuların çoğu duyurmazdı. Görsel satır ayrı ve `aria-hidden`; alanın `aria-describedby`'ı canlı bölgeyi
 * gösterir (odak alana dönünce durum yeniden okunur). Test kancaları: data-slot="caps-lock-hint" (`data-on`),
 * "caps-lock-live".
 */
export function readCapsLock(e) {
  try {
    if (typeof e?.getModifierState !== 'function') return null
    return e.getModifierState('CapsLock') === true
  } catch {
    return null
  }
}

export function useCapsLock() {
  const [on, setOn] = useState(false)
  const hintId = useId()
  const update = useCallback((e) => {
    const v = readCapsLock(e)
    if (v != null) setOn(v)
  }, [])
  const hide = useCallback(() => setOn(false), [])
  return {
    on,
    hintId,
    inputProps: { onKeyDown: update, onKeyUp: update, onMouseDown: update, onBlur: hide },
  }
}

export default function CapsLockHint({ state, className }) {
  const t = useT()
  if (!state) return null
  const text = state.on ? t('login.capsLockOn') : ''
  return (
    <>
      <span id={state.hintId} data-slot="caps-lock-live" aria-live="polite" className="sr-only">{text}</span>
      {state.on && (
        <p data-slot="caps-lock-hint" data-on="true" aria-hidden="true"
          className={cn('m-0 flex items-center gap-1.5 text-xs font-medium text-amber-700 dark:text-amber-400', className)}>
          <ArrowBigUpDash aria-hidden="true" className="size-3.5 shrink-0" />
          <span className="min-w-0 [overflow-wrap:anywhere]">{text}</span>
        </p>
      )}
    </>
  )
}
