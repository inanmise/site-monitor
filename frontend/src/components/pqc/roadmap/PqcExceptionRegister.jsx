import { useCallback, useEffect, useRef, useState } from 'react'
import { ClipboardList, Pencil, RefreshCw } from 'lucide-react'
import { api } from '../../../api/client'
import { useLanguage, useT } from '../../../i18n/index.jsx'
import ModalShell from '../../ui/ModalShell.jsx'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import { Skeleton } from '@/components/shadcn/skeleton'
import { cn } from '@/lib/utils'
import { PQC_TONE } from '../pqcModel.js'
import { isUnsupported } from '../bulk/pqcBulkModel.js'
import PqcExceptionDialog from './PqcExceptionDialog.jsx'
import { exceptionOwnerText, exceptionState } from './pqcRoadmapModel.js'
import { TONE_CLASS, fmtDay, fmtNum } from './roadmapFormat.js'

const STATE_TONE = { expired: 'warning', soon: 'warning', active: 'info', unknown: 'neutral' }

/**
 * Kuantum geçişi paket K-D — risk kabulü kayıt defteri (2026-12-24). `GET /api/pqc/exceptions` (görünür takımlar; genel
 * görüntüleyici `scope=all`) listesini okur: alan adı, takım, ölçülen seviye, gerekçe, sorumlu (pasif / silinmiş belirtilir),
 * bitiş günü (süresi dolmuş / yakında / etkin), kim / ne zaman. Düzenle yalnız satırın `can_edit`'i ile. Okunamayan liste
 * "okunamadı + yeniden dene", eski sunucu "bu sürümde yok" — asla "kayıt yok".
 *
 * <p>Test kancaları: `pqx-register` (+ `data-state`), `pqx-reg-item` (+ `data-state` expired | soon | active | unknown),
 * `pqx-reg-edit`, `pqx-reg-retry`, `pqx-reg-counts`, `pqx-reg-truncated`.
 */
export default function PqcExceptionRegister({ open, onClose, onChanged }) {
  const t = useT()
  const { lang } = useLanguage()
  const [st, setSt] = useState({ state: 'loading', data: null })
  const [edit, setEdit] = useState(null)
  const seq = useRef(0)
  const ctrl = useRef(null)

  const load = useCallback(async () => {
    const my = ++seq.current
    ctrl.current?.abort()
    const c = new AbortController()
    ctrl.current = c
    setSt((p) => ({ state: 'loading', data: p.data }))
    let res
    try { res = await api.pqc.exceptions({ scope: 'all' }, { signal: c.signal }) } catch { res = { success: false } }
    if (my !== seq.current) return
    if (res?.success && res.data && typeof res.data === 'object') { setSt({ state: 'ok', data: res.data }); return }
    if (res?.status === 403) { setSt({ state: 'forbidden', data: null }); return }
    if (isUnsupported(res)) { setSt({ state: 'unsupported', data: null }); return }
    setSt((p) => ({ state: 'failed', data: p.data }))
  }, [])

  useEffect(() => {
    if (!open) return undefined
    load()
    return () => { seq.current++; ctrl.current?.abort() }
  }, [open, load])

  const data = st.data
  const items = Array.isArray(data?.items) ? data.items : []
  const counts = data?.counts || null
  const today = typeof data?.today === 'string' ? data.today : null

  return (
    <ModalShell open={open} onClose={onClose} size="lg" scrollBody icon={ClipboardList} title={t('pqx.reg.title')}
      footer={<Button type="button" variant="outline" onClick={onClose}>{t('pqx.close')}</Button>}>
      <div data-slot="pqx-register" data-state={st.state} className="flex min-w-0 flex-col gap-3">
        <p className="m-0 text-sm text-muted-foreground [overflow-wrap:anywhere]">{t('pqx.reg.desc')}</p>
        {st.state === 'loading' && !data && (
          <div className="flex flex-col gap-2"><Skeleton className="h-16 w-full" /><Skeleton className="h-16 w-full" /></div>
        )}
        {st.state === 'forbidden' && <p className="m-0 text-sm text-muted-foreground">{t('pqx.reg.forbidden')}</p>}
        {st.state === 'unsupported' && <p className="m-0 text-sm text-muted-foreground">{t('pqx.reg.unsupported')}</p>}
        {st.state === 'failed' && (
          <div role="alert" className="flex flex-wrap items-center gap-2 rounded-md border border-destructive/40 bg-destructive/5 px-3 py-2 text-sm text-destructive">
            <span className="[overflow-wrap:anywhere]">{t('pqx.reg.readFailedText')}</span>
            <Button type="button" variant="outline" size="sm" data-slot="pqx-reg-retry" className="pointer-coarse:h-10" onClick={load}>
              <RefreshCw aria-hidden="true" />{t('pqx.retry')}
            </Button>
          </div>
        )}
        {data && counts && (
          <p data-slot="pqx-reg-counts" className="m-0 text-sm [overflow-wrap:anywhere]">
            {t('pqx.reg.counts', fmtNum(counts.active, lang), fmtNum(counts.expiring_soon, lang), fmtNum(counts.expired, lang))}
          </p>
        )}
        {data && items.length === 0 && <p className="m-0 text-sm text-muted-foreground">{t('pqx.reg.empty')}</p>}
        {data && data.truncated === true && (
          <p data-slot="pqx-reg-truncated" className="m-0 text-xs text-muted-foreground">{t('pqx.reg.truncated', fmtNum(items.length, lang))}</p>
        )}
        {items.length > 0 && (
          <ul className="m-0 flex list-none flex-col gap-2 p-0">
            {items.map((it) => {
              const state = exceptionState(it, today)
              const owner = exceptionOwnerText(it, t)
              const hidden = it.people_hidden === true
              return (
                <li key={String(it.inventory_id)} data-slot="pqx-reg-item" data-state={state}
                  className="flex min-w-0 flex-col gap-1.5 rounded-lg border px-3 py-2">
                  <div className="flex min-w-0 flex-wrap items-start justify-between gap-2">
                    <div className="flex min-w-0 flex-col gap-0.5">
                      <span className="font-mono text-sm font-medium [overflow-wrap:anywhere]">
                        {it.domain}{it.port && it.port !== 443 ? `:${it.port}` : ''}
                      </span>
                      <span className="text-xs text-muted-foreground [overflow-wrap:anywhere]">
                        {it.team_name || t('pqx.teamless')}
                      </span>
                    </div>
                    <div className="flex flex-wrap items-center gap-1.5">
                      {it.level && (
                        <Badge variant="outline" className={cn('h-auto whitespace-normal rounded-md', PQC_TONE[it.level])}>
                          {t(`pqc.level.${it.level}`)}
                        </Badge>
                      )}
                      <Badge variant="outline" className={cn('h-auto whitespace-normal rounded-md', TONE_CLASS[STATE_TONE[state]])}>
                        {t(`pqx.state.${state}`)}
                      </Badge>
                    </div>
                  </div>
                  {hidden ? (
                    <p data-slot="pqx-reg-hidden" className="m-0 text-sm text-muted-foreground [overflow-wrap:anywhere]">{t('pqx.reg.reasonHidden')}</p>
                  ) : (
                    <p className="m-0 whitespace-pre-wrap text-sm [overflow-wrap:anywhere]">{it.reason}</p>
                  )}
                  <p data-slot="pqx-reg-owner" className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">
                    {t('pqx.reg.line', owner, fmtDay(it.end_date, lang))}
                  </p>
                  {(it.updated_by_name || it.created_by_name) && (
                    <p className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">
                      {t('pqx.reg.by', it.updated_by_name || it.created_by_name, fmtDay(it.updated_at || it.created_at, lang))}
                    </p>
                  )}
                  {it.can_edit === true && (
                    <Button type="button" variant="outline" size="sm" data-slot="pqx-reg-edit"
                      className="h-auto min-h-8 w-fit whitespace-normal pointer-coarse:min-h-10"
                      aria-label={t('pqx.reg.editFor', it.domain)} onClick={() => setEdit(it)}>
                      <Pencil aria-hidden="true" />{t('pqx.reg.edit')}
                    </Button>
                  )}
                </li>
              )
            })}
          </ul>
        )}
      </div>
      {edit && (
        <PqcExceptionDialog target={{ item: edit }} today={today} onClose={() => setEdit(null)}
          onSaved={() => { load(); onChanged?.() }} />
      )}
    </ModalShell>
  )
}
