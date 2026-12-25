import { memo, useContext } from 'react'
import { useT } from '../../../i18n/index.jsx'
import { agoText, zonedMs } from '../../../utils/relativeTime.js'
import { fmtDateTime } from '../TechErrorParts.jsx'
import { FieldAuthorsContext } from './reviewContext.js'
import { newestAuthor } from './reviewModel.js'

/**
 * "Son değişiklik: Ayşe Yılmaz · 2 saat önce" (B, 2026-12-25). Bağlamdan okuyan küçük yaprak: yalnız yazarlar yeniden
 * okununca çizilir (alan bileşeni memo'lu kalır). Yazar bilinmiyorsa (kayıt yok, eski sunucu, okunamadı) HİÇBİR ŞEY
 * çizilmez — "bilinmiyor" satırı yığını yok. Tam zaman `title`'da. `k` tek anahtar; `list` verilirse en yenisi.
 */
function FieldAuthorLine({ k, list = null, className = '' }) {
  const t = useT()
  const ctx = useContext(FieldAuthorsContext)
  const keys = ctx?.keys
  if (!keys) return null
  const a = list ? newestAuthor(keys, list) : keys[k]
  if (!a?.at) return null
  const ms = zonedMs(a.at)
  if (!Number.isFinite(ms)) return null
  const when = (
    <time dateTime={a.at} title={fmtDateTime(a.at, ctx.uiLang)} className="whitespace-nowrap">{agoText(ms, t)}</time>
  )
  const who = a.system ? t('te.rev.system') : (a.by_name || null)
  return (
    <p className={`m-0 text-xs text-muted-foreground [overflow-wrap:anywhere] ${className}`} data-slot="te-field-author"
      data-key={k || (list ? list.join(',') : '')} data-system={a.system ? 'true' : undefined}>
      {who ? <>{t('te.rev.lastChange', who)} · {when}</> : <>{t('te.rev.lastChangeAt')} {when}</>}
    </p>
  )
}

export default memo(FieldAuthorLine)
