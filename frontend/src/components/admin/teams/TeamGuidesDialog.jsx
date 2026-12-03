import { useCallback, useEffect, useRef, useState } from 'react'
import { BookOpen, ChevronDown, Pencil, RefreshCw, Save } from 'lucide-react'
import { api, formatDate } from '../../../api/client'
import { useT } from '../../../i18n/index.jsx'
import ModalShell from '../../ui/ModalShell.jsx'
import AlertBanner from '../../ui/AlertBanner.jsx'
import MarkdownEditor from '../../ui/MarkdownEditor.jsx'
import { LoadingBlock } from '../../ui/Progress.jsx'
import { useToast } from '../../ui/Toast.jsx'
import { Button } from '@/components/shadcn/button'
import { Badge } from '@/components/shadcn/badge'
import { cn } from '@/lib/utils'
import { draftError, guideRows, isUnsupported, MAX_CHARS } from './teamGuidesModel.js'

/**
 * Takım × izleme ailesi çalışma kılavuzu penceresi (İ3 §13, 2026-12-03) — Takımlar sayfası takım menüsünden açılır.
 * Her aile için bir satır: kılavuz varsa okunur (markdown), yazabilen kişi düzenler; aynı anda tek aile düzenlenir.
 * Boş kaydetmek kılavuzu siler. Eşzamanlı düzenlemede sunucu 409 döner → çakışma bandı + "güncel metni yükle".
 *
 * Test kancaları: `data-slot="tguide-dialog|tguide-row|tguide-toggle|tguide-editor|tguide-save|tguide-conflict|tguide-error"`.
 */
export default function TeamGuidesDialog({ team, onClose }) {
  const t = useT()
  const toast = useToast()
  const [state, setState] = useState('loading')   // loading | ready | failed | unsupported
  const [rows, setRows] = useState([])
  const [canEdit, setCanEdit] = useState(false)
  const [openFamily, setOpenFamily] = useState(null)
  const [editing, setEditing] = useState(null)   // { family, draft, version, error, conflict }
  const [saving, setSaving] = useState(false)
  const seq = useRef(0)

  const load = useCallback(async () => {
    const my = ++seq.current
    setState((s) => (s === 'ready' ? s : 'loading'))
    try {
      const res = await api.teamGuides.list(team.id)
      if (my !== seq.current) return null
      if (res?.success) {
        const next = guideRows(res.data)
        setRows(next)
        setCanEdit(res.data?.can_edit === true)
        setState('ready')
        return next
      }
      setState(isUnsupported(res) ? 'unsupported' : 'failed')
    } catch {
      if (my === seq.current) setState('failed')
    }
    return null
  }, [team.id])

  useEffect(() => { load() }, [load])

  const famLabel = (f) => t(`tguide.family.${f}`)

  const startEdit = (row) => {
    setOpenFamily(row.family)
    setEditing({ family: row.family, draft: row.guide, version: row.version, error: null, conflict: null })
  }

  const save = async () => {
    if (!editing || saving || editing.conflict) return
    const err = draftError(editing.draft, { t })
    if (err) { setEditing((e) => ({ ...e, error: err })); return }
    setSaving(true)
    try {
      const res = await api.teamGuides.save(team.id, editing.family, editing.draft, editing.version)
      if (res?.success) {
        toast.success(t(res.changed === false ? 'tguide.unchanged' : (editing.draft.trim() ? 'tguide.saved' : 'tguide.deleted')))
        setEditing(null)
        await load()
      } else if (res?.code === 'CONCURRENT_MODIFICATION') {
        setEditing((e) => (e ? { ...e, conflict: { by: res.updated_by || null, at: res.updated_at || null } } : e))
      } else if (res?.field === 'guide') {
        setEditing((e) => (e ? { ...e, error: res.error } : e))
      } else {
        toast.error(res?.error || t('tguide.saveFailed'))
      }
    } catch (e) {
      toast.error(e?.message || t('tguide.saveFailed'))
    } finally {
      setSaving(false)
    }
  }

  // Çakışmada: güncel metni getir, düzenleyiciye onu koy (kullanıcının metni yerine — kararı kullanıcı verdi)
  const loadLatest = async () => {
    const fam = editing?.family
    const next = await load()
    const latest = next?.find((r) => r.family === fam)
    if (latest) setEditing({ family: fam, draft: latest.guide, version: latest.version, error: null, conflict: null })
  }

  const footer = (
    <Button variant="secondary" onClick={onClose} className="pointer-coarse:h-10">{t('tguide.close')}</Button>
  )

  return (
    <ModalShell open onClose={onClose} title={t('tguide.title', team.name)} icon={BookOpen} size="lg" scrollBody footer={footer}
      dismissOnBackdrop={!editing} dismissOnEscape={!editing}>
      <div data-slot="tguide-dialog" className="flex min-w-0 flex-col gap-4">
        <p className="text-sm text-muted-foreground">{t('tguide.intro')}</p>
        {state === 'loading' && <LoadingBlock label={t('tguide.loading')} />}
        {state === 'failed' && (
          <AlertBanner tone="danger" role="alert" title={t('tguide.loadFailed')} className="mb-0">
            <Button variant="secondary" size="sm" className="mt-2 pointer-coarse:h-10" onClick={() => load()}>
              <RefreshCw aria-hidden="true" /> {t('tguide.retry')}
            </Button>
          </AlertBanner>
        )}
        {state === 'unsupported' && (
          <AlertBanner tone="info" className="mb-0">{t('tguide.unsupported')}</AlertBanner>
        )}
        {state === 'ready' && !canEdit && (
          <AlertBanner tone="info" className="mb-0">{t('tguide.readOnly')}</AlertBanner>
        )}
        {state === 'ready' && (
          <ul className="flex flex-col gap-2" aria-label={t('tguide.listLabel')}>
            {rows.map((row) => {
              const open = openFamily === row.family
              const isEditing = editing?.family === row.family
              const panelId = `tguide-panel-${team.id}-${row.family}`
              return (
                <li key={row.family} data-slot="tguide-row" data-family={row.family} data-has={row.has ? 'true' : 'false'}
                  className="rounded-lg border bg-card">
                  <div className="flex min-w-0 flex-wrap items-center gap-2 px-3 py-2">
                    <Button variant="ghost" data-slot="tguide-toggle" aria-expanded={open} aria-controls={panelId}
                      className="h-auto min-h-9 min-w-0 flex-1 justify-start gap-2 px-1 text-left whitespace-normal pointer-coarse:min-h-10"
                      onClick={() => setOpenFamily(open ? null : row.family)}>
                      <ChevronDown aria-hidden="true" className={cn('shrink-0 transition-transform', open && 'rotate-180')} />
                      <span className="min-w-0 font-semibold [overflow-wrap:anywhere]">{famLabel(row.family)}</span>
                    </Button>
                    <Badge variant={row.has ? 'secondary' : 'outline'} className="rounded-md overflow-visible whitespace-normal">
                      {row.has ? t('tguide.has') : t('tguide.none')}
                    </Badge>
                    {canEdit && !isEditing && (
                      <Button variant="secondary" size="sm" className="pointer-coarse:h-10" onClick={() => startEdit(row)}
                        aria-label={t('tguide.editFor', famLabel(row.family))}>
                        <Pencil aria-hidden="true" /> {row.has ? t('tguide.edit') : t('tguide.write')}
                      </Button>
                    )}
                  </div>
                  {open && (
                    <div id={panelId} className="border-t px-3 py-3">
                      {isEditing ? (
                        <div data-slot="tguide-editor" className="flex flex-col gap-2">
                          {editing.conflict && (
                            <div data-slot="tguide-conflict">
                            <AlertBanner tone="warning" role="alert" className="mb-0" title={t('tguide.conflictTitle')}>
                              <p className="[overflow-wrap:anywhere]">{editing.conflict.by
                                ? t('tguide.conflictBy', editing.conflict.by, editing.conflict.at ? formatDate(editing.conflict.at) : '—')
                                : t('tguide.conflictBody')}</p>
                              <Button variant="secondary" size="sm" className="mt-2 pointer-coarse:h-10" onClick={loadLatest}>
                                <RefreshCw aria-hidden="true" /> {t('tguide.loadLatest')}
                              </Button>
                            </AlertBanner>
                            </div>
                          )}
                          <MarkdownEditor value={editing.draft} height={220}
                            onChange={(v) => setEditing((e) => (e ? { ...e, draft: v ?? '', error: null } : e))}
                            textareaProps={{ 'aria-label': t('tguide.editorLabel', famLabel(row.family)),
                              'aria-invalid': editing.error ? 'true' : undefined }} />
                          <div className="flex flex-wrap items-center justify-between gap-2 text-xs text-muted-foreground">
                            <span>{t('tguide.blankDeletes')}</span>
                            <span data-over={editing.draft.length > MAX_CHARS ? 'true' : undefined}
                              className={cn(editing.draft.length > MAX_CHARS && 'font-semibold text-destructive')}>
                              {t('tguide.count', editing.draft.length, MAX_CHARS)}
                            </span>
                          </div>
                          {editing.error && (
                            <p data-slot="tguide-error" role="alert" className="text-sm font-medium text-destructive [overflow-wrap:anywhere]">
                              {editing.error}
                            </p>
                          )}
                          <div className="flex flex-wrap justify-end gap-2">
                            <Button variant="secondary" size="sm" className="pointer-coarse:h-10" onClick={() => setEditing(null)} disabled={saving}>
                              {t('tguide.cancel')}
                            </Button>
                            <Button size="sm" data-slot="tguide-save" className="pointer-coarse:h-10" onClick={save}
                              disabled={saving || !!editing.conflict} aria-busy={saving || undefined}>
                              <Save aria-hidden="true" /> {saving ? t('tguide.saving') : t('tguide.save')}
                            </Button>
                          </div>
                        </div>
                      ) : row.has ? (
                        <div className="flex flex-col gap-2">
                          <div className="mnote-md min-w-0"><MarkdownEditor value={row.guide} editable={false} /></div>
                          {row.updatedBy && (
                            <div className="text-xs text-muted-foreground [overflow-wrap:anywhere]">
                              {t('tguide.updatedBy', row.updatedBy, row.updatedAt ? formatDate(row.updatedAt) : '—')}
                            </div>
                          )}
                        </div>
                      ) : (
                        <p className="text-sm text-muted-foreground">{t('tguide.emptyBody', famLabel(row.family))}</p>
                      )}
                    </div>
                  )}
                </li>
              )
            })}
          </ul>
        )}
      </div>
    </ModalShell>
  )
}
