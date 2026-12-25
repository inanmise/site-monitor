/**
 * N-C: görevi bir takım üyesine atama paneli (görev satırının içinde açılır).
 *
 * Kişiler yalnız panel açılınca bir kez okunur (`loadPeople`, gün sayfası düzeyinde paylaşılır). Atama yalnız görünürlüktür:
 * başkaları tiklemeye devam eder. Seçenekler: bir kişiye ata, "kimseye atanmasın" (şablon varsayılanını bu gün için bastırır),
 * "şablondaki varsayılana dön" (yalnız gün için değiştirilmiş atamada).
 */
import { useEffect, useRef, useState } from 'react'
import { Button } from '@/components/shadcn/button'
import { useT } from '../../i18n/index.jsx'
import SearchableSelect from '../ui/SearchableSelect.jsx'
import { Spinner } from '@/components/shadcn/spinner'
import { serverText } from './routineUi.jsx'
import { ASSIGNEE_SOURCE_DAY } from './routineModel.js'

export default function TaskAssignPanel({ item, loadPeople, onAssign, onClose }) {
  const t = useT()
  const [list, setList] = useState(null)
  const [failed, setFailed] = useState(null)
  const [user, setUser] = useState(item?.assignee?.user_id != null ? String(item.assignee.user_id) : '')
  const [err, setErr] = useState(null)
  const [busy, setBusy] = useState(false)
  const alive = useRef(true)
  const labelId = `or-task-assign-${String(item?.task_id || '').replace(/[^A-Za-z0-9_-]/g, '')}`

  useEffect(() => {
    alive.current = true
    if (!loadPeople) { setFailed(t('or.resp.peopleFailed')); return () => { alive.current = false } }
    loadPeople()
      .then((l) => { if (alive.current) setList(Array.isArray(l) ? l : []) })
      .catch((e) => { if (alive.current) setFailed(e?.res ? serverText(e.res, t, 'or.resp.peopleFailed') : t('or.resp.peopleFailed')) })
    return () => { alive.current = false }
  }, [loadPeople, t])

  const run = async (body) => {
    if (busy) return
    setBusy(true)
    setErr(null)
    try {
      const r = await onAssign(item, body)
      if (!alive.current) return
      if (r?.fieldError) { setErr(r.fieldError); return }
      if (r?.ok) onClose?.()
    } finally {
      if (alive.current) setBusy(false)
    }
  }

  const submit = () => {
    if (!user) { setErr(t('or.resp.pickPerson')); return }
    run({ user_id: user })
  }

  const assignee = item?.assignee || null
  // Sunucu kaynağı küçük harfle yazar: 'day' (gün düzeyinde atama) | 'template' (şablon varsayılanı)
  const canReset = assignee?.source === ASSIGNEE_SOURCE_DAY || item?.assignee_cleared === true
  const canNobody = !!assignee

  return (
    <div className="flex flex-col gap-2 rounded-lg border bg-card p-3" data-slot="or-task-assign"
      onKeyDown={(e) => { if (e.key === 'Escape') { e.preventDefault(); e.stopPropagation(); onClose?.() } }}>
      <span className="text-sm font-medium" id={labelId}>{t('or.assignTask.title')}</span>
      <p className="m-0 text-xs text-muted-foreground">{t('or.assignTask.hint')}</p>
      {failed && <p className="m-0 text-sm text-destructive" role="alert" data-slot="or-task-assign-failed">{failed}</p>}
      {list ? (
        list.length ? (
          <SearchableSelect value={user} onChange={(v) => { setUser(v); setErr(null) }} wrapLabels
            ariaLabelledBy={labelId} ariaInvalid={!!err} placeholder={t('or.resp.personPlaceholder')}
            options={list.map((p) => ({ value: String(p.user_id), label: p.is_me ? `${p.name} (${t('or.me')})` : p.name }))} />
        ) : (
          <p className="m-0 text-sm text-muted-foreground" data-slot="or-task-assign-empty">{t('or.assignTask.noPeople')}</p>
        )
      ) : !failed ? <Spinner /> : null}
      {err && <p className="m-0 text-xs text-destructive" role="alert" data-slot="or-task-assign-error">{err}</p>}
      <div className="flex flex-wrap gap-2">
        <Button type="button" size="sm" className="pointer-coarse:h-10" disabled={busy || !list?.length}
          onClick={submit} data-slot="or-task-assign-save">
          {busy && <Spinner />}{t('or.assignTask.save')}
        </Button>
        {canNobody && (
          <Button type="button" size="sm" variant="outline" className="pointer-coarse:h-10" disabled={busy}
            onClick={() => run({ user_id: null })} data-slot="or-task-assign-nobody">
            {t('or.assignTask.nobody')}
          </Button>
        )}
        {canReset && (
          <Button type="button" size="sm" variant="outline" className="pointer-coarse:h-10" disabled={busy}
            onClick={() => run({ reset: true })} data-slot="or-task-assign-reset">
            {t('or.assignTask.reset')}
          </Button>
        )}
        <Button type="button" size="sm" variant="ghost" className="pointer-coarse:h-10" disabled={busy}
          onClick={() => onClose?.()}>{t('or.cancel')}</Button>
      </div>
    </div>
  )
}
