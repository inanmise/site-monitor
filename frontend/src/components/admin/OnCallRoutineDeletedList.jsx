/**
 * Ayarlar → Platform → Nöbet rutinleri → "Silinen rutinler" (2026-12-02). Silinen rutinler süresiz saklanır (otomatik temizlik
 * yok); burada en yeni silinen önce listelenir: takım, kim / ne zaman sildi, aktif görev sayısı ve — sunucunun `can_restore`'u
 * (takım yöneticisi ya da genel yönetici) olan satırda — "Geri getir". "Rutini aç" takımın Nöbet Rutinleri sayfasına gider.
 *
 * Okunamazsa "okunamadı" + yeniden dene (asla "silinen rutin yok"); eski sunucu (uç yok, 404 / 405) "bu sürümde yok" der.
 * Geri getirmenin sonucu belirsizse (zaman aşımı / ağ) "oldu" denmez, liste yeniden okunur. Aynı yetkiyle satırda
 * "Kalıcı olarak sil" (2026-12-12): takım adını yazdıran onay penceresi (`PurgeRoutineDialog`); sonra liste yeniden okunur.
 */
import { useCallback, useEffect, useRef, useState } from 'react'
import { ArchiveRestore, CircleAlert, ExternalLink, EyeOff, RefreshCw, Trash2 } from 'lucide-react'
import { api } from '../../api/client'
import { useT } from '../../i18n/index.jsx'
import { useToast } from '../ui/Toast.jsx'
import StatusBlock from '../ui/StatusBlock.jsx'
import AlertBanner from '../ui/AlertBanner.jsx'
import ToneBadge from './ToneBadge.jsx'
import { SettingsSection } from './SettingsControls.jsx'
import { applyTabView } from '../../utils/navigate.js'
import { isUnsureResult } from '../../utils/unsureResult.js'
import { Button } from '@/components/shadcn/button'
import { Card, CardContent } from '@/components/shadcn/card'
import { Skeleton } from '@/components/shadcn/skeleton'
import { cn } from '@/lib/utils'
import { codeOf, errorKey, thrownResult } from '../oncallroutine/routineModel.js'
import { istanbulStamp } from '../oncallroutine/templateEditorModel.js'
import { deletedRows, isUnsupported } from './onCallRoutineSettingsModel.js'
import PurgeRoutineDialog from '../oncallroutine/PurgeRoutineDialog.jsx'

const TOUCH = 'pointer-coarse:min-h-10'
const WRAP_BADGE = 'h-auto overflow-visible rounded-md whitespace-normal text-left'

/** Silinme satırı metni: kim + ne zaman (bilinmeyen kısım atlanır). */
export function deletedByText(t, row) {
  const st = istanbulStamp(row?.at)
  const when = st ? `${st.date} ${st.hm}` : null
  if (row?.by && when) return t('or.adm.del.by', row.by, when)
  if (when) return t('or.adm.del.at', when)
  return t('or.adm.del.unknownWhen')
}

export default function OnCallRoutineDeletedList({ onRestored = () => {} }) {
  const t = useT()
  const toast = useToast()
  const [state, setState] = useState({ status: 'loading', rows: null, error: null })
  const [busyId, setBusyId] = useState(null)
  const [purgeRow, setPurgeRow] = useState(null)
  const alive = useRef(true)
  const seq = useRef(0)
  const busyRef = useRef(false)

  const load = useCallback(async () => {
    const id = ++seq.current
    setState((s) => ({ ...s, status: s.rows ? 'refreshing' : 'loading', error: null }))
    let res
    try { res = await api.admin.oncallRoutines.deleted() } catch (e) { res = thrownResult(e) }
    if (!alive.current || id !== seq.current) return
    if (isUnsupported(res)) { setState({ status: 'unsupported', rows: null, error: null }); return }
    const rows = res?.success ? deletedRows(res.data) : null
    if (!rows) {
      setState((s) => ({ status: 'failed', rows: s.rows, error: res?.error || t('or.adm.del.loadFailed') }))
      return
    }
    setState({ status: 'ok', rows, error: null })
  }, [t])

  useEffect(() => {
    alive.current = true
    load()
    return () => { alive.current = false }
  }, [load])

  const restore = useCallback(async (row) => {
    if (busyRef.current) return
    busyRef.current = true
    setBusyId(row.id)
    let res
    try { res = await api.oncallRoutines.restoreRoutine(row.id) } catch (e) { res = thrownResult(e) } finally {
      busyRef.current = false
      if (alive.current) setBusyId(null)
    }
    if (!alive.current || res === null) return
    if (res?.success) {
      toast.success(res.data?.changed === false ? t('or.del.alreadyRestored') : t('or.adm.del.restored', row.name || ''))
      onRestored()
    } else if (codeOf(res) === 'ROUTINE_NOT_DELETED') {
      toast.info(t('or.del.alreadyRestored'))
    } else if (isUnsureResult(res)) {
      toast.info(t('or.del.unsure'), 8000)
    } else {
      const k = errorKey(codeOf(res))
      toast.error(res?.error || (k ? t(k) : t('or.del.restoreFailed')), { details: res })
    }
    load()
  }, [load, onRestored, t, toast])

  const rows = state.rows
  return (
    <SettingsSection title={t('or.adm.del.title')} description={t('or.adm.del.desc')} contentClassName="flex flex-col gap-3">
      <div className="min-w-0" data-slot="ors-deleted" data-status={state.status}>
        {state.status === 'unsupported' && (
          <StatusBlock tone="neutral" icon={Trash2} title={t('or.adm.unsupportedTitle')} description={t('or.adm.del.unsupported')} className="py-8" />
        )}
        {state.status === 'loading' && (
          <div className="flex flex-col gap-2" role="status" aria-live="polite" data-slot="ors-deleted-loading">
            <span className="sr-only">{t('settings.loading')}</span>
            <Skeleton className="h-14 w-full motion-reduce:animate-none" />
            <Skeleton className="h-14 w-full motion-reduce:animate-none" />
          </div>
        )}
        {state.status === 'failed' && !rows && (
          <StatusBlock tone="danger" role="alert" icon={CircleAlert} title={t('or.adm.del.unreadable')} description={String(state.error || '')}
            className="py-8"
            actions={(
              <Button type="button" variant="outline" onClick={load} className={TOUCH} data-slot="ors-deleted-retry">
                <RefreshCw aria-hidden="true" /> {t('or.adm.retry')}
              </Button>
            )} />
        )}
        {rows && state.status === 'failed' && (
          <AlertBanner tone="danger" title={t('or.adm.refreshFailed')} className="mb-3"
            actions={(
              <Button type="button" variant="outline" size="sm" className={cn('h-9 sm:h-8', TOUCH)} onClick={load}
                data-slot="ors-deleted-refresh-retry"><RefreshCw aria-hidden="true" />{t('or.adm.retry')}</Button>
            )}>
            {String(state.error || '')}
          </AlertBanner>
        )}
        {rows && rows.length === 0 && (
          <p className="m-0 text-sm text-muted-foreground" data-slot="ors-deleted-empty">{t('or.adm.del.empty')}</p>
        )}
        {rows && rows.length > 0 && (
          <ul className="m-0 flex list-none flex-col gap-2 p-0" data-slot="ors-deleted-list">
            {rows.map((r) => (
              <li key={r.id} data-slot="ors-deleted-row" data-team={r.id}>
                <Card className="gap-0 py-0 shadow-none">
                  <CardContent className="flex min-w-0 flex-col gap-2 p-3 sm:flex-row sm:items-start sm:justify-between">
                    <div className="flex min-w-0 flex-col gap-1">
                      <span className="font-medium [overflow-wrap:anywhere]" data-slot="ors-deleted-name">{r.name || t('or.adm.teamUnnamed')}</span>
                      <span className="text-xs text-muted-foreground [overflow-wrap:anywhere]" data-slot="ors-deleted-by">{deletedByText(t, r)}</span>
                      <span className="text-xs text-muted-foreground">
                        {r.tasks == null ? t('or.adm.del.tasksUnknown') : r.tasks === 1 ? t('or.adm.del.tasks.one', r.tasks) : t('or.adm.del.tasks', r.tasks)}
                      </span>
                      {r.moduleVisible === false && (
                        <ToneBadge tone="warning" data-slot="ors-deleted-hidden" className={cn(WRAP_BADGE, 'w-fit')}>
                          <EyeOff aria-hidden="true" className="size-3" /> {t('or.adm.moduleHidden')}
                        </ToneBadge>
                      )}
                    </div>
                    <div className="flex shrink-0 flex-wrap gap-2">
                      {r.canRestore && (
                        <Button type="button" size="sm" className="pointer-coarse:h-10" data-slot="ors-deleted-restore"
                          disabled={busyId != null} onClick={() => restore(r)}
                          aria-label={t('or.adm.del.restoreAria', r.name || t('or.adm.teamUnnamed'))}>
                          <ArchiveRestore aria-hidden="true" />{busyId === r.id ? t('or.del.restoring') : t('or.del.restore')}
                        </Button>
                      )}
                      <Button type="button" size="sm" variant="outline" className="pointer-coarse:h-10" data-slot="ors-deleted-open"
                        onClick={() => applyTabView('oncallroutines', { or_team: String(r.id) })}
                        aria-label={t('or.adm.del.openAria', r.name || t('or.adm.teamUnnamed'))}>
                        <ExternalLink aria-hidden="true" />{t('or.adm.del.open')}
                      </Button>
                      {r.canRestore && (
                        <Button type="button" size="sm" variant="destructive" className="pointer-coarse:h-10" data-slot="ors-deleted-purge"
                          disabled={busyId != null || purgeRow != null} onClick={() => setPurgeRow(r)}
                          aria-label={t('or.adm.del.purgeAria', r.name || t('or.adm.teamUnnamed'))}>
                          <Trash2 aria-hidden="true" />{t('or.purge.open')}
                        </Button>
                      )}
                    </div>
                  </CardContent>
                </Card>
              </li>
            ))}
          </ul>
        )}
      </div>
      {purgeRow && (
        <PurgeRoutineDialog teamId={purgeRow.id} teamName={purgeRow.name || ''} onClose={() => setPurgeRow(null)}
          onPurged={() => { setPurgeRow(null); onRestored(); load() }}
          onUnsure={() => { setPurgeRow(null); load() }} />
      )}
    </SettingsSection>
  )
}
