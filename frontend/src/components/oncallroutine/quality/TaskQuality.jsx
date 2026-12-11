/**
 * Nöbet Rutinleri — görev satırının KALİTE parçaları (paket A, 2026-12-11).
 *
 *  - `QualityMeta`: satırın bilgi şeridindeki rozetler (ölçülen değer + aralık dışı uyarısı, sistem doğrulaması, adım
 *    ilerlemesi, kanıt eksikliği, dört göz durumu + hızlı "Onayla").
 *  - `TaskQualityPanel`: satırın İÇİNDE açılan panel — talimat (güvenli markdown alt kümesi), işaretlenebilir alt adımlar,
 *    "yapıldı" formu (ölçüm, kanıt durumu, sistem doğrulaması), kanıt görselleri, dört göz onayı.
 *
 * Kurallar: aralık dışı ölçüm YALNIZ uyarıdır (otomatik sorun açılmaz; tek tıkla dolu bir sorun önerilir); bilinmeyen /
 * gizli / okunamayan sayaç hiçbir zaman "doğrulandı" sayılmaz (öneri gösterilmez); ham HTML çizilmez.
 */
import { useEffect, useId, useRef, useState } from 'react'
import {
  BadgeCheck, CircleAlert, ClipboardCheck, ImagePlus, Ruler, ShieldCheck, ShieldQuestion, StickyNote, Trash2, TriangleAlert, Undo2,
} from 'lucide-react'
import { Button } from '@/components/shadcn/button'
import { Badge } from '@/components/shadcn/badge'
import { Checkbox } from '@/components/shadcn/checkbox'
import { Input } from '@/components/shadcn/input'
import { Label } from '@/components/shadcn/label'
import { ToggleGroup, ToggleGroupItem } from '@/components/shadcn/toggle-group'
import { cn } from '@/lib/utils'
import { useT } from '../../../i18n/index.jsx'
import { api } from '../../../api/client'
import { safeHref } from '../../../utils/safeHref.js'
import { hmOf } from '../routineModel.js'
import {
  MAX_ITEM_IMAGES, OP_SYMBOL, acceptsImage, acceptsNote, alertProblemNote, approvalView, checkMeasure, evidenceSatisfied,
  doneErrorField, inlineParts, instructionBlocks, keepQualityPanelOpen, measureDisplay, qualityOfItem, rangeText, stepsProgress,
  verifyState,
} from './taskQualityModel.js'
import { serverText } from '../routineUi.jsx'

const BADGE = 'h-auto min-h-5 rounded-md px-1.5 text-[11px] font-normal whitespace-normal overflow-visible'
const IMAGE_MAX_BYTES = 5 * 1024 * 1024
const IMAGE_TYPES = ['image/png', 'image/jpeg']

/** Satır içi parçaları çizer (kalın, kod, güvenli bağlantı). */
function Inline({ text }) {
  return inlineParts(text).map((p, i) => {
    if (p.kind === 'bold') return <strong key={i} className="font-semibold">{p.text}</strong>
    if (p.kind === 'code') return <code key={i} className="rounded bg-muted px-1 font-mono text-[0.85em] [overflow-wrap:anywhere]">{p.text}</code>
    if (p.kind === 'link') {
      const href = safeHref(p.href, ['http:', 'https:'])
      return href
        ? <a key={i} href={href} target="_blank" rel="noopener noreferrer" className="text-primary underline underline-offset-2 [overflow-wrap:anywhere]">{p.text}</a>
        : <span key={i}>{p.text}</span>
    }
    return <span key={i}>{p.text}</span>
  })
}

/** Talimat metni — doğrusal, güvenli markdown alt kümesi (ham HTML metin olarak kalır). */
export function InstructionsView({ text }) {
  const blocks = instructionBlocks(text)
  if (!blocks.length) return null
  return (
    <div data-slot="or-q-instructions" className="flex flex-col gap-1.5 text-xs leading-relaxed text-foreground/90 [overflow-wrap:anywhere]">
      {blocks.map((b, i) => {
        if (b.kind === 'h') return <p key={i} className="m-0 font-semibold"><Inline text={b.text} /></p>
        if (b.kind === 'ul') return <ul key={i} className="m-0 list-disc ps-5">{b.items.map((x, j) => <li key={j}><Inline text={x} /></li>)}</ul>
        if (b.kind === 'ol') return <ol key={i} start={b.start} className="m-0 list-decimal ps-5">{b.items.map((x, j) => <li key={j}><Inline text={x} /></li>)}</ol>
        return <p key={i} className="m-0"><Inline text={b.text} /></p>
      })}
    </div>
  )
}

/** Ölçülen değerin metni (Evet / Hayır çevrilir). */
function useMeasureText(item) {
  const t = useT()
  const shown = measureDisplay(item)
  if (!shown) return null
  return shown.key ? t(shown.key) : shown.text
}

/** Satırın bilgi şeridindeki kalite rozetleri. */
export function QualityMeta({ item, editable, onQuality }) {
  const t = useT()
  const q = qualityOfItem(item)
  const measureText = useMeasureText(item)
  if (!q) return null
  const done = item.state === 'DONE'
  const steps = stepsProgress(item)
  const ap = approvalView(item)
  const evidenceMissing = !done && q.evidence && q.evidence !== 'none' && !evidenceSatisfied(item)
  return (
    <>
      {measureText != null && (
        <Badge variant={item.measure_alert ? 'warning' : 'outline'} data-slot="or-q-measure" data-alert={item.measure_alert ? 'true' : 'false'}
          className={BADGE}>
          {item.measure_alert ? <TriangleAlert aria-hidden="true" /> : <Ruler aria-hidden="true" />}
          <span className="[overflow-wrap:anywhere]">{item.measure_alert ? t('or.q.measuredAlert', measureText) : t('or.q.measured', measureText)}</span>
        </Badge>
      )}
      {item.verified_signal && (
        <Badge variant="outline" data-slot="or-q-verified" className={cn(BADGE, 'border-success/40 text-success')}>
          <ShieldCheck aria-hidden="true" />
          {t('or.q.verifiedBadge', t(`or.sig.${item.verified_signal}.label`), item.verified_value ?? '—')}
        </Badge>
      )}
      {steps.total > 0 && (
        <span data-slot="or-q-steps-progress" className="tabular-nums">{t('or.q.stepsProgress', steps.done, steps.total)}</span>
      )}
      {evidenceMissing && (
        <Badge variant="outline" data-slot="or-q-evidence-missing" className={BADGE}>{t(`or.q.evidenceNeeded.${q.evidence}`)}</Badge>
      )}
      {ap.awaiting && (
        <Badge variant="warning" data-slot="or-q-awaiting" className={BADGE}>
          <ShieldQuestion aria-hidden="true" />{t('or.q.awaiting')}
        </Badge>
      )}
      {ap.approved && (
        <Badge variant="outline" data-slot="or-q-approved" className={cn(BADGE, 'border-success/40 text-success')}>
          <BadgeCheck aria-hidden="true" />
          <span className="[overflow-wrap:anywhere]">{t('or.q.approvedBy', item.approved_by_name || t('or.resp.unknownPerson'), hmOf(item.approved_at) || '')}</span>
        </Badge>
      )}
      {ap.canApprove && editable && (
        <Button type="button" size="sm" variant="outline" data-slot="or-q-approve-quick"
          className="h-6 px-2 text-[11px] pointer-coarse:h-10" onClick={() => onQuality?.(item, 'approve', { approve: true })}>
          {t('or.q.approve')}
        </Button>
      )}
    </>
  )
}

/** Ölçüm girdisi (türüne göre). */
function MeasureInput({ measure, value, onChange, id, describedBy, invalid, disabled }) {
  const t = useT()
  if (measure.type === 'yesno') {
    return (
      <ToggleGroup id={id} type="single" variant="outline" value={value || ''} disabled={disabled}
        aria-describedby={describedBy} aria-invalid={invalid} data-slot="or-q-measure-yesno"
        onValueChange={(v) => onChange(v || '')} className="w-fit">
        <ToggleGroupItem value="yes" className="px-4 pointer-coarse:h-10">{t('or.q.yes')}</ToggleGroupItem>
        <ToggleGroupItem value="no" className="px-4 pointer-coarse:h-10">{t('or.q.no')}</ToggleGroupItem>
      </ToggleGroup>
    )
  }
  const numeric = measure.type === 'number' || measure.type === 'percent'
  return (
    <div className="flex items-center gap-2">
      <Input id={id} value={value} disabled={disabled} inputMode={numeric ? 'decimal' : undefined} aria-describedby={describedBy}
        aria-invalid={invalid} data-slot="or-q-measure-input" className={cn('h-9 pointer-coarse:h-10', numeric ? 'w-36' : 'w-full')}
        onChange={(e) => onChange(e.target.value)} />
      {numeric && (measure.unit || measure.type === 'percent') && (
        <span className="text-sm text-muted-foreground [overflow-wrap:anywhere]">{measure.unit || '%'}</span>
      )}
    </div>
  )
}

/** Kanıt görselleri (yükle / sil). */
function EvidenceImages({ item, teamId, editable, onQuality }) {
  const t = useT()
  const fileRef = useRef(null)
  const [busy, setBusy] = useState(false)
  const [problem, setProblem] = useState(null)
  const imgs = Array.isArray(item.evidence_images) ? item.evidence_images : []
  const full = imgs.length >= MAX_ITEM_IMAGES
  const pick = async (e) => {
    const file = e.target.files?.[0]
    e.target.value = ''
    if (!file) return
    if (!IMAGE_TYPES.includes(file.type)) { setProblem(t('or.q.imgType')); return }
    if (file.size > IMAGE_MAX_BYTES) { setProblem(t('or.q.imgSize')); return }
    setProblem(null)
    setBusy(true)
    try { await onQuality?.(item, 'upload', { file }) } finally { setBusy(false) }
  }
  const remove = async (img) => {
    setBusy(true)
    try { await onQuality?.(item, 'deleteImage', { imageId: img.id }) } finally { setBusy(false) }
  }
  return (
    <div data-slot="or-q-images" className="flex flex-col gap-2">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <span className="text-xs font-medium">{t('or.q.images')}</span>
        <span className="text-xs tabular-nums text-muted-foreground">{t('or.tpl.countOf', imgs.length, MAX_ITEM_IMAGES)}</span>
      </div>
      {imgs.length > 0 && (
        <ul className="grid grid-cols-2 gap-2 @md:grid-cols-4">
          {imgs.map((img) => {
            const url = item.item_id != null ? api.oncallRoutines.itemImageUrl(teamId, item.item_id, img.id) : null
            return (
              <li key={img.id} data-slot="or-q-image" className="flex flex-col gap-1 rounded-md border border-border p-1">
                {url && (
                  <a href={url} target="_blank" rel="noopener noreferrer" className="block overflow-hidden rounded">
                    <img src={url} alt={t('or.q.imageAlt', item.title)} loading="lazy" className="aspect-video w-full object-cover" />
                  </a>
                )}
                <span className="text-[11px] text-muted-foreground [overflow-wrap:anywhere]">
                  {[img.created_by_name, hmOf(img.created_at)].filter(Boolean).join(' · ')}
                </span>
                {editable && (
                  <Button type="button" size="sm" variant="ghost" disabled={busy} data-slot="or-q-image-delete"
                    className="h-7 justify-start px-1.5 text-xs text-destructive pointer-coarse:h-10"
                    onClick={() => remove(img)}>
                    <Trash2 aria-hidden="true" />{t('or.q.imageDelete')}
                  </Button>
                )}
              </li>
            )
          })}
        </ul>
      )}
      {editable && (
        <div className="flex flex-wrap items-center gap-2">
          <Input ref={fileRef} type="file" accept="image/png,image/jpeg" className="sr-only" tabIndex={-1} aria-hidden="true"
            data-slot="or-q-image-file" onChange={pick} />
          <Button type="button" size="sm" variant="outline" disabled={busy || full} data-slot="or-q-image-add"
            className="pointer-coarse:h-10" onClick={() => fileRef.current?.click()}>
            <ImagePlus aria-hidden="true" />{busy ? t('or.q.imageBusy') : t('or.q.imageAdd')}
          </Button>
          {full && <span className="text-xs text-muted-foreground">{t('or.q.imageFull', MAX_ITEM_IMAGES)}</span>}
        </div>
      )}
      {problem && <p role="alert" className="m-0 text-xs text-destructive">{problem}</p>}
    </div>
  )
}

/**
 * Satırın kalite paneli. `onDone({ measureValue, verify })` tiki gönderir; `onQuality(item, op, payload)` adım / onay /
 * görsel işlemleri; `onOpenNote()` not panelini, `onOpenProblem(note)` önceden doldurulmuş sorun panelini açar.
 */
export function TaskQualityPanel({ item, teamId, editable, signals, onDone, onQuality, onOpenNote, onOpenProblem, onClose }) {
  const t = useT()
  const uid = useId()
  const alive = useRef(true)
  useEffect(() => { alive.current = true; return () => { alive.current = false } }, [])
  const q = qualityOfItem(item)
  const [value, setValue] = useState(() => (item.measure_value != null ? String(item.measure_value) : ''))
  const [shownError, setShownError] = useState(false)
  // Sunucunun "yapıldı" reddi (inceleme 2026-12-11 #8): { field, text } — alan hatası girdinin altında, kural hatası panelde
  const [serverErr, setServerErr] = useState(null)
  const [doneBusy, setDoneBusy] = useState(false)
  const [stepBusy, setStepBusy] = useState(null)
  const [apBusy, setApBusy] = useState(false)
  const measureText = useMeasureText(item)
  if (!q) return null
  const done = item.state === 'DONE'
  const steps = Array.isArray(q.steps) ? q.steps : []
  const stepsDone = item.steps_done && typeof item.steps_done === 'object' ? item.steps_done : {}
  const prog = stepsProgress(item)
  const ap = approvalView(item)
  const check = checkMeasure(q.measure, value)
  const measureBad = !!q.measure && (check.problem || (check.empty && q.measure.required))
  const evOk = evidenceSatisfied(item)
  const vstate = q.verify ? verifyState(q.verify, signals) : null
  const vSignal = q.verify ? signals?.[q.verify.signal] : null
  const measureErrId = `${uid}-merr`
  const measureServerErr = !!q.measure && serverErr?.field === 'measure_value'
  const range = rangeText(q.measure)

  const submit = async (verify = false) => {
    if (measureBad) { setShownError(true); return }
    if (doneBusy) return
    setServerErr(null)
    setDoneBusy(true)
    let r
    try {
      r = await onDone?.({ measureValue: q.measure && check.ok ? check.value : null, verify })
    } finally {
      if (alive.current) setDoneBusy(false)
    }
    if (alive.current && keepQualityPanelOpen(r)) {
      setServerErr({ field: doneErrorField(r.res), text: serverText(r.res, t, 'or.task.saveFailed') })
    }
  }
  const toggleStep = async (s, checked) => {
    setStepBusy(s.id)
    try { await onQuality?.(item, 'step', { stepId: s.id, checked }) } finally { setStepBusy(null) }
  }
  const approve = async (on) => {
    setApBusy(true)
    try { await onQuality?.(item, 'approve', { approve: on }) } finally { setApBusy(false) }
  }

  return (
    <div data-slot="or-quality-panel" className="flex flex-col gap-3 rounded-lg border border-border bg-card p-3 @container">
      {q.instructions && <InstructionsView text={q.instructions} />}

      {steps.length > 0 && (
        <div data-slot="or-q-steps" className="flex flex-col gap-1.5">
          <div className="flex items-center justify-between gap-2">
            <span className="text-xs font-medium">{t('or.q.steps')}</span>
            <span className="text-xs tabular-nums text-muted-foreground">{t('or.q.stepsProgress', prog.done, prog.total)}</span>
          </div>
          <p className="m-0 text-[11px] text-muted-foreground">{t('or.q.stepsOptional')}</p>
          <ul className="flex flex-col gap-1">
            {steps.map((s) => {
              const d = stepsDone[s.id]
              const id = `${uid}-s-${s.id}`
              return (
                <li key={s.id} data-slot="or-q-step" data-step={s.id} data-checked={d ? 'true' : 'false'}
                  className="flex items-start gap-2 rounded-md px-1 py-1 pointer-coarse:min-h-10">
                  <Checkbox id={id} checked={!!d} disabled={!editable || stepBusy === s.id} className="mt-0.5 pointer-coarse:after:-inset-[13px]"
                    onCheckedChange={(v) => toggleStep(s, v === true)} />
                  <Label htmlFor={id} className={cn('flex flex-col items-start gap-0.5 text-xs font-normal leading-snug', d && 'text-muted-foreground')}>
                    <span className="[overflow-wrap:anywhere]">{s.text}</span>
                    {d && <span className="text-[11px] text-muted-foreground">{[d.by_name, hmOf(d.at)].filter(Boolean).join(' · ')}</span>}
                  </Label>
                </li>
              )
            })}
          </ul>
        </div>
      )}

      {!done && editable && (
        <div data-slot="or-q-done-form" className="flex flex-col gap-2 border-t border-border pt-3">
          {q.measure && (
            <div className="flex flex-col gap-1" data-field="measure_value">
              <Label htmlFor={`${uid}-m`} className="text-xs font-medium">
                {t('or.q.measureLabel', t(`or.q.type.${q.measure.type}`))}
                {q.measure.required && <span className="req-star" aria-hidden="true">*</span>}
              </Label>
              <MeasureInput measure={q.measure} value={value} id={`${uid}-m`} disabled={!editable}
                describedBy={(shownError && measureBad) || measureServerErr ? measureErrId : undefined}
                invalid={(shownError && measureBad) || measureServerErr ? true : undefined}
                onChange={(v) => { setValue(v); setShownError(false); if (measureServerErr) setServerErr(null) }} />
              {range && <p className="m-0 text-[11px] text-muted-foreground">{t('or.q.expectedRange', range)}</p>}
              {check.ok && check.alert && (
                <p data-slot="or-q-alert-preview" className="m-0 flex items-start gap-1 text-xs text-warning">
                  <TriangleAlert aria-hidden="true" className="mt-0.5 size-3.5 shrink-0" />{t('or.q.alertPreview')}
                </p>
              )}
              {shownError && measureBad && (
                <p id={measureErrId} role="alert" className="m-0 text-xs text-destructive">
                  {check.problem ? t(`or.q.measureProblem.${check.problem}`) : t('or.q.measureRequired')}
                </p>
              )}
              {!(shownError && measureBad) && measureServerErr && (
                <p id={measureErrId} role="alert" data-slot="or-q-server-error" data-field="measure_value"
                  className="m-0 text-xs text-destructive [overflow-wrap:anywhere]">{serverErr.text}</p>
              )}
            </div>
          )}

          {q.evidence && q.evidence !== 'none' && (
            <div data-slot="or-q-evidence" data-ok={evOk ? 'true' : 'false'}
              className={cn('flex flex-wrap items-center gap-2 text-xs', evOk ? 'text-success' : 'text-muted-foreground')}>
              {evOk ? <ClipboardCheck aria-hidden="true" className="size-3.5" /> : <CircleAlert aria-hidden="true" className="size-3.5" />}
              <span className="[overflow-wrap:anywhere]">{evOk ? t('or.q.evidenceOk') : t(`or.q.evidenceNeeded.${q.evidence}`)}</span>
              {!evOk && acceptsNote(q) && (
                <Button type="button" size="sm" variant="ghost" className="h-7 px-2 text-xs pointer-coarse:h-10" data-slot="or-q-open-note"
                  onClick={onOpenNote}>
                  <StickyNote aria-hidden="true" />{t('or.q.addNote')}
                </Button>
              )}
            </div>
          )}

          {q.verify && (
            <div data-slot="or-q-verify" data-state={vstate} className="flex flex-col gap-1 text-xs">
              <span className="text-muted-foreground [overflow-wrap:anywhere]">
                {t('or.q.verifyRule', t(`or.sig.${q.verify.signal}.label`), OP_SYMBOL[q.verify.op] || q.verify.op, q.verify.value)}
              </span>
              {vstate === 'met' && (
                <Button type="button" size="sm" variant="outline" data-slot="or-q-verify-done"
                  className="w-fit border-success/50 text-success pointer-coarse:h-10" disabled={!evOk}
                  onClick={() => submit(true)}>
                  <ShieldCheck aria-hidden="true" />{t('or.q.verifyDone', vSignal?.value ?? '')}
                </Button>
              )}
              {vstate === 'notMet' && <span data-slot="or-q-verify-notmet">{t('or.q.verifyNotMet', vSignal?.value ?? '')}</span>}
              {vstate === 'unknown' && <span data-slot="or-q-verify-unknown" className="text-muted-foreground">{t('or.q.verifyUnknown')}</span>}
            </div>
          )}

          <div className="flex flex-wrap gap-2">
            <Button type="button" size="sm" data-slot="or-q-done" className="pointer-coarse:h-10" disabled={!evOk || doneBusy}
              onClick={() => submit(false)}>
              {t('or.q.markDone')}
            </Button>
            <Button type="button" size="sm" variant="ghost" className="pointer-coarse:h-10" onClick={onClose}>{t('or.cancel')}</Button>
          </div>
          {!evOk && <p className="m-0 text-[11px] text-muted-foreground">{t('or.q.evidenceBlocks')}</p>}
          {serverErr && !measureServerErr && (
            <p role="alert" data-slot="or-q-server-error" className="m-0 text-xs text-destructive [overflow-wrap:anywhere]">{serverErr.text}</p>
          )}
        </div>
      )}

      {done && measureText != null && (
        <div data-slot="or-q-measured" className="flex flex-col gap-1 border-t border-border pt-3 text-xs">
          <span>{t('or.q.measured', measureText)}{range ? ` · ${t('or.q.expectedRange', range)}` : ''}</span>
          {item.measure_alert && (
            <div data-slot="or-q-alert" className="flex flex-wrap items-center gap-2 rounded-md border border-warning/50 bg-warning/10 px-2 py-1.5 text-warning">
              <TriangleAlert aria-hidden="true" className="size-3.5 shrink-0" />
              <span className="[overflow-wrap:anywhere]">{t('or.q.alertSuggest')}</span>
              {editable && (
                <Button type="button" size="sm" variant="outline" data-slot="or-q-alert-problem" className="h-7 bg-card px-2 text-xs pointer-coarse:h-10"
                  onClick={() => onOpenProblem?.(alertProblemNote(t, item))}>
                  {t('or.q.openProblem')}
                </Button>
              )}
            </div>
          )}
        </div>
      )}

      {acceptsImage(q) && <EvidenceImages item={item} teamId={teamId} editable={editable} onQuality={onQuality} />}

      {ap.needed && (
        <div data-slot="or-q-approval" data-state={ap.approved ? 'approved' : ap.awaiting ? 'awaiting' : 'idle'}
          className="flex flex-col gap-1.5 border-t border-border pt-3 text-xs">
          <span className="font-medium">{t('or.q.fourEyes')}</span>
          {!done && <span className="text-muted-foreground">{t('or.q.fourEyesPending')}</span>}
          {ap.awaiting && (
            <span className="text-warning">{ap.byMeTick ? t('or.q.awaitingOther') : t('or.q.awaitingYou')}</span>
          )}
          {ap.approved && (
            <span className="text-success [overflow-wrap:anywhere]">
              {t('or.q.approvedBy', item.approved_by_name || t('or.resp.unknownPerson'), hmOf(item.approved_at) || '')}
            </span>
          )}
          {editable && (
            <div className="flex flex-wrap gap-2">
              {ap.canApprove && (
                <Button type="button" size="sm" data-slot="or-q-approve" disabled={apBusy} className="pointer-coarse:h-10" onClick={() => approve(true)}>
                  <BadgeCheck aria-hidden="true" />{t('or.q.approve')}
                </Button>
              )}
              {ap.approved && (
                <Button type="button" size="sm" variant="outline" data-slot="or-q-unapprove" disabled={apBusy} className="pointer-coarse:h-10"
                  onClick={() => approve(false)}>
                  <Undo2 aria-hidden="true" />{t('or.q.unapprove')}
                </Button>
              )}
            </div>
          )}
        </div>
      )}
    </div>
  )
}
