/**
 * Nöbet Rutinleri — "Yalnız bugün için görev ekle" (N-A, 2026-12-24). Gün sayfasından şablonu düzenleyebilen kişi bugüne
 * ait TEK SEFERLİK bir görev ekler. Yan kanal yoktur: şablon okunur, sonuna `ONCE` görevi eklenir ve NORMAL şablon kaydı
 * gönderilir (sürüm denetimi, sürüm geçmişi, denetim kaydı). Başkası bu arada kaydetmişse şablon yeniden okunup bir kez daha
 * denenir (yalnız ekleme — başkasının değişikliği ezilmez). Sonucu belirsiz yanıtta ve sürüm çakışmasında (409 — önceki
 * belirsiz kayıt aslında yazılmış olabilir) şablon yeniden okunur; görev kaydedilmişse "eklendi" sayılır — körlemesine
 * ikinci kez gönderilmez.
 */
import { useEffect, useId, useRef, useState } from 'react'
import { CalendarPlus } from 'lucide-react'
import { Button } from '@/components/shadcn/button'
import { Input } from '@/components/shadcn/input'
import { Label } from '@/components/shadcn/label'
import { Switch } from '@/components/shadcn/switch'
import { Spinner } from '@/components/shadcn/spinner'
import { NativeSelect, NativeSelectOption } from '@/components/shadcn/native-select'
import { api } from '../../api/client'
import { useT } from '../../i18n/index.jsx'
import { useToast } from '../ui/Toast.jsx'
import ModalShell from '../ui/ModalShell.jsx'
import AlertBanner from '../ui/AlertBanner.jsx'
import { PHONE_FULLSCREEN } from '../ui/modalClasses.js'
import { isUnsureResult } from '../../utils/unsureResult.js'
import { codeOf, shortDate, thrownResult } from './routineModel.js'
import { serverText } from './routineUi.jsx'
import { DEFAULT_LIMITS, addTodayTask, normalizeTemplate, resolveLimits, saveWarningKeys, toWire } from './templateEditorModel.js'

/** Şablon bu arada değişirse en çok bu kadar kez yeniden okunup denenir. */
export const TODAY_TASK_RETRIES = 1

/** Okunan şablonda bugüne ait, bu başlıkta tek seferlik görev var mı (belirsiz sonuç denetimi). */
export function findTodayTask(tpl, title, today) {
  const want = String(title || '').trim()
  for (const s of tpl?.sections || []) {
    for (const t of s.tasks || []) {
      if (t.frequency === 'ONCE' && t.once_date === today && String(t.title || '').trim() === want) return t
    }
  }
  return null
}

export default function TodayTaskDialog({ open, onClose, teamId, today, onAdded }) {
  const t = useT()
  const toast = useToast()
  const uid = useId()
  const [phase, setPhase] = useState('loading')   // loading | ready | failed | unreadable
  const [tplData, setTplData] = useState(null)
  const [title, setTitle] = useState('')
  const [required, setRequired] = useState(true)
  const [sectionId, setSectionId] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState(null)
  const [titleErr, setTitleErr] = useState(null)
  const titleRef = useRef(null)
  const seq = useRef(0)

  async function readTemplate(signal) {
    let res
    try {
      res = await api.oncallRoutines.template(teamId, signal ? { signal } : undefined)
    } catch (e) {
      return { ok: false, res: thrownResult(e) }
    }
    if (res === null) return { ok: false, res: null }
    if (!res?.success || !res.data) return { ok: false, res }
    const d = res.data
    if (d.template_unreadable === true) return { ok: false, unreadable: true, res }
    const tpl = d.template ? normalizeTemplate(d.template) : null
    return {
      ok: true,
      tpl,
      version: Number.isInteger(d.template_version) ? d.template_version : 0,
      limits: resolveLimits(d.limits),
    }
  }

  useEffect(() => {
    if (!open) return undefined
    const my = ++seq.current
    const c = typeof AbortController !== 'undefined' ? new AbortController() : null
    setPhase('loading')
    setError(null)
    setTitleErr(null)
    setTitle('')
    setRequired(true)
    readTemplate(c?.signal).then((r) => {
      if (my !== seq.current) return
      if (!r.ok) {
        setPhase(r.unreadable ? 'unreadable' : 'failed')
        setError(r.res ? serverText(r.res, t, 'or.todayTask.loadFailed') : t('or.todayTask.loadFailed'))
        return
      }
      setTplData(r)
      const secs = r.tpl?.sections || []
      setSectionId(secs.length ? secs[secs.length - 1].id : '')
      setPhase(secs.length ? 'ready' : 'failed')
      if (!secs.length) setError(t('or.todayTask.noSections'))
      setTimeout(() => titleRef.current?.focus(), 0)
    })
    return () => { c?.abort(); seq.current++ }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [open, teamId])

  const limits = tplData?.limits || DEFAULT_LIMITS
  const sections = tplData?.tpl?.sections || []

  async function submit() {
    if (busy || phase !== 'ready') return
    const clean = title.replace(/[\r\n]+/g, ' ').trim()
    if (!clean) { setTitleErr(t('or.todayTask.titleRequired')); titleRef.current?.focus(); return }
    if (clean.length > limits.title) { setTitleErr(t('or.tpl.v.tooLong', limits.title)); titleRef.current?.focus(); return }
    setBusy(true)
    setError(null)
    try {
      let data = tplData
      for (let attempt = 0; attempt <= TODAY_TASK_RETRIES; attempt++) {
        const next = addTodayTask(data.tpl, { title: clean, today, required, sectionId })
        if (!next) { setError(t('or.todayTask.noSections')); return }
        let res
        try {
          res = await api.oncallRoutines.saveTemplate(teamId, { version: data.version, template: toWire(next.template), source: 'EDITOR' })
        } catch (e) {
          res = thrownResult(e)
        }
        if (res === null) return
        if (res?.success) {
          toast.success(t('or.todayTask.added', clean))
          for (const k of saveWarningKeys(res.data)) toast.info(t(k), 10000)
          onAdded?.()
          onClose?.()
          return
        }
        if (isUnsureResult(res)) {
          // Sonucu bilinmiyor: şablon yeniden okunur — görev kaydedilmişse eklendi sayılır, tekrar gönderilmez
          const again = await readTemplate()
          if (again.ok && findTodayTask(again.tpl, clean, today)) {
            toast.success(t('or.todayTask.added', clean))
            onAdded?.()
            onClose?.()
            return
          }
          setError(t('or.todayTask.unsure'))
          if (again.ok) setTplData(again)
          return
        }
        if (codeOf(res) === 'CONCURRENT_MODIFICATION') {
          // Şablon bu arada değişti. Değiştiren bu görevin önceki (sonucu bilinmeyen) kaydı olabilir: görev şablonda
          // varsa eklendi sayılır — ikinci kopya gönderilmez (inceleme 2026-12-24 #4).
          const again = await readTemplate()
          if (!again.ok) { setError(t('or.todayTask.conflict')); return }
          setTplData(again)
          if (findTodayTask(again.tpl, clean, today)) {
            toast.success(t('or.todayTask.added', clean))
            onAdded?.()
            onClose?.()
            return
          }
          if (attempt < TODAY_TASK_RETRIES) { data = again; continue }
          setError(t('or.todayTask.conflict'))
          return
        }
        setError(serverText(res, t, 'or.todayTask.saveFailed'))
        return
      }
    } finally {
      setBusy(false)
    }
  }

  const onKeyDown = (e) => {
    if (e.key === 'Enter' && (e.ctrlKey || e.metaKey) && !e.nativeEvent?.isComposing) { e.preventDefault(); submit() }
  }

  return (
    <ModalShell open={open} onClose={busy ? () => {} : onClose} busy={busy} size="md" icon={CalendarPlus} scrollBody
      title={t('or.todayTask.title', shortDate(today, true))} className={PHONE_FULLSCREEN}
      footer={(
        <div className="flex flex-wrap items-center justify-end gap-2">
          <Button type="button" variant="ghost" onClick={onClose} disabled={busy}>{t('or.cancel')}</Button>
          <Button type="button" onClick={submit} disabled={busy || phase !== 'ready'} data-slot="or-today-task-save"
            aria-keyshortcuts="Control+Enter">
            {busy ? <Spinner /> : <CalendarPlus aria-hidden="true" />}{t('or.todayTask.save')}
          </Button>
        </div>
      )}>
      <div data-slot="or-today-task" data-phase={phase} className="flex flex-col gap-4" onKeyDown={onKeyDown}>
        <p className="m-0 text-sm text-muted-foreground [overflow-wrap:anywhere]">{t('or.todayTask.intro')}</p>
        {phase === 'loading' && <p className="m-0 flex items-center gap-2 text-sm text-muted-foreground"><Spinner />{t('or.todayTask.loading')}</p>}
        {phase === 'ready' && (
          <>
            <div className="flex flex-col gap-1.5" data-field="title">
              <Label htmlFor={`${uid}-title`}>{t('or.todayTask.titleLabel')}</Label>
              <Input id={`${uid}-title`} ref={titleRef} data-slot="or-today-task-title" value={title}
                aria-invalid={titleErr ? true : undefined} aria-describedby={titleErr ? `${uid}-title-e` : undefined}
                placeholder={t('or.todayTask.titlePh')} onChange={(e) => { setTitle(e.target.value); setTitleErr(null) }} />
              {titleErr && <p id={`${uid}-title-e`} className="m-0 text-xs text-destructive" role="alert">{titleErr}</p>}
            </div>
            {sections.length > 1 && (
              <div className="flex flex-col gap-1.5">
                <Label htmlFor={`${uid}-sec`}>{t('or.todayTask.section')}</Label>
                <NativeSelect id={`${uid}-sec`} data-slot="or-today-task-section" value={sectionId}
                  onChange={(e) => setSectionId(e.target.value)}>
                  {sections.map((s) => (
                    <NativeSelectOption key={s.id} value={s.id}>{s.title.trim() || t('or.tpl.untitledSection')}</NativeSelectOption>
                  ))}
                </NativeSelect>
              </div>
            )}
            <div className="flex items-center gap-2">
              <Switch id={`${uid}-req`} checked={required} onCheckedChange={(v) => setRequired(v === true)} data-slot="or-today-task-required" />
              <Label htmlFor={`${uid}-req`} className="text-sm font-normal">{t('or.tpl.required')}</Label>
            </div>
            <p className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('or.todayTask.hint')}</p>
          </>
        )}
        {error && <AlertBanner tone="danger" className="mb-0" role="alert">{error}</AlertBanner>}
      </div>
    </ModalShell>
  )
}
