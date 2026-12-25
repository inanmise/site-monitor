import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { CircleAlert, ListPlus, X } from 'lucide-react'
import { api } from '../../api/client'
import { useT } from '../../i18n/index.jsx'
import { useToast } from '../ui/Toast.jsx'
import StatusBlock from '../ui/StatusBlock.jsx'
import AlertBanner from '../ui/AlertBanner.jsx'
import SearchableSelect from '../ui/SearchableSelect.jsx'
import { BADGE_WRAP } from '../ui/badgeWrap.js'
import { Button } from '@/components/shadcn/button'
import { Badge } from '@/components/shadcn/badge'
import { Skeleton } from '@/components/shadcn/skeleton'
import { RadioGroup, RadioGroupItem } from '@/components/shadcn/radio-group'
import { FieldContent, FieldDescription, FieldLabel, FieldTitle, Field as ShField } from '@/components/shadcn/field'
import {
  Dialog, DialogClose, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle,
} from '@/components/shadcn/dialog'
import { importOptions } from './TemplateImport.jsx'
import { limitMessage } from './TemplateReorder.jsx'
import { importSection } from './templateEditOps.js'
import { sectionItemCount, sectionPreviewItems } from './templateFormModel.js'
import { allFields, resolvePlaceholders } from './techErrorModel.js'

/**
 * BAŞKA KANALDAN TEK BÖLÜM AL (2026-12-25, paket D). "Başka kanaldan şablon al"ın küçük kardeşi: okunabilen bir kanalın
 * şablonundan YALNIZ bir bölüm seçilir ve bu taslağın SONUNA kaydedilmemiş değişiklik olarak eklenir. Bölüm ve içindeki her
 * öğe yeni kimlik alır; bölüm içi bağlantılar kopyaya bağlanır, dışarıya bağlantılar bu şablonda aynı kimlik ve türde eş
 * varsa ona yönelir, yoksa kaldırılır — pencere eklemeden önce ikisini de listeler. Kaynak şablon KATI okunur (bozuk şablon
 * sistem şablonuna düşmez, 409 TEMPLATE_UNREADABLE). 404 → kanal listeden çıkar; 405 → "bu sürümde yok".
 *
 * @param onInsert `(template, sectionId, title) => result` — `templateEditOps.importSection` sonucu (`{ error }` ise pencere açık kalır)
 */
export default function TemplateSectionImportDialog({ open, channelId, channelName, draft, period, onClose, onInsert, returnFocusRef }) {
  const t = useT()
  const toast = useToast()
  const tRef = useRef(t)
  tRef.current = t
  const [list, setList] = useState({ loading: false, error: null, channels: null })
  const [selected, setSelected] = useState('')
  const [source, setSource] = useState({ loading: false, tpl: null, name: '' })
  const [sectionId, setSectionId] = useState('')
  const [gone, setGone] = useState(null)
  const [unreadable, setUnreadable] = useState(null)
  const [unsupported, setUnsupported] = useState(false)
  const listSeq = useRef(0)
  const readSeq = useRef(0)

  const loadList = useCallback(async () => {
    const my = ++listSeq.current
    setList({ loading: true, error: null, channels: null })
    try {
      const res = await api.techErrors.overview()
      if (my !== listSeq.current) return
      if (res?.success && res.data) setList({ loading: false, error: null, channels: Array.isArray(res.data.channels) ? res.data.channels : [] })
      else setList({ loading: false, error: res?.error || tRef.current('te.imp.listUnavailable'), channels: null })
    } catch (e) {
      if (my === listSeq.current) setList({ loading: false, error: e?.message || tRef.current('te.imp.listUnavailable'), channels: null })
    }
  }, [])

  useEffect(() => {
    if (open) {
      setSelected('')
      setSource({ loading: false, tpl: null, name: '' })
      setSectionId('')
      setGone(null)
      setUnreadable(null)
      setUnsupported(false)
      loadList()
    } else {
      listSeq.current++
      readSeq.current++
    }
  }, [open, loadList])

  const inactiveSuffix = t('te.imp.inactive')
  const options = useMemo(() => importOptions(list.channels, channelId, { inactiveSuffix }), [list.channels, channelId, inactiveSuffix])

  async function pickChannel(value) {
    const v = String(value || '')
    setSelected(v)
    setSectionId('')
    setUnreadable(null)
    setGone(null)
    setUnsupported(false)
    const chosen = options.find((o) => o.value === v)?.channel
    const my = ++readSeq.current
    if (!chosen) { setSource({ loading: false, tpl: null, name: '' }); return }
    setSource({ loading: true, tpl: null, name: chosen.name || '' })
    try {
      const res = await api.techErrors.template(chosen.id, { strict: true })
      if (my !== readSeq.current) return
      if (res?.success === false && res?.code === 'TEMPLATE_UNREADABLE') {
        setUnreadable(res.error || t('te.imp.unreadable', chosen.name || `#${chosen.id}`))
        setSource({ loading: false, tpl: null, name: chosen.name || '' })
        return
      }
      if (res?.success === false && res?.status === 404) {
        setList((l) => (l.channels ? { ...l, channels: l.channels.filter((c) => String(c?.id) !== String(chosen.id)) } : l))
        setSelected('')
        setGone(chosen.name || `#${chosen.id}`)
        setSource({ loading: false, tpl: null, name: '' })
        return
      }
      if (res?.success === false && res?.status === 405) {
        setUnsupported(true)
        setSource({ loading: false, tpl: null, name: '' })
        return
      }
      const tpl = res?.success ? res.data?.template : null
      if (!tpl || typeof tpl !== 'object' || !Array.isArray(tpl.sections)) {
        setSource({ loading: false, tpl: null, name: chosen.name || '' })
        toast.error(res?.error || t('te.imp.readProblem'), { details: res?.errorInfo })
        return
      }
      setSource({ loading: false, tpl, name: chosen.name || '' })
    } catch (e) {
      if (my !== readSeq.current) return
      setSource({ loading: false, tpl: null, name: chosen.name || '' })
      toast.error(e?.message || t('te.imp.readProblem'))
    }
  }

  const tpl = source.tpl
  const srcLang = tpl?.lang === 'en' ? 'en' : 'tr'
  const resolveSrc = (p) => resolvePlaceholders(p || '', source.name, period?.year, period?.month, srcLang)
  const sections = tpl?.sections || []
  const section = sections.find((s) => s.id === sectionId) || null
  const titleOf = (s) => String(resolveSrc(s?.title || '') ?? '').trim() || t('te.tpl.untitledSection')
  const plan = useMemo(() => (tpl && sectionId && draft ? importSection(draft, tpl, sectionId) : null), [tpl, sectionId, draft])
  const srcFieldLabel = useMemo(() => {
    const m = new Map(allFields(tpl).map((f) => [f.id, f.label || f.id]))
    return (id) => m.get(id) || id
  }, [tpl])

  function insert() {
    if (!section || !plan || plan.error) return
    const res = onInsert(tpl, section.id, titleOf(section))
    if (res && !res.error) onClose()
  }

  const droppedText = (d) => {
    const owner = resolveSrc(d.owner || '')
    const ref = resolveSrc(d.refLabel || d.ref || '')
    switch (d.kind) {
      case 'skip': return t('te.tplx.imp.dropped.skip', owner, ref)
      case 'calc': return t('te.tplx.imp.dropped.calc', owner, ref)
      case 'line': return t('te.tplx.imp.dropped.line', owner, d.text || '')
      case 'tile': return t('te.tplx.imp.dropped.tile', owner, ref)
      case 'series': return t('te.tplx.imp.dropped.series', owner, ref)
      case 'ratio': return t('te.tplx.imp.dropped.ratio', owner, ref)
      default: return t('te.tplx.imp.dropped.host', owner, ref)
    }
  }
  // Bağlanan hedef BU şablonda: yer tutucuları bu kanalın adı ve taslağın diliyle çözülür.
  const resolveDraft = (p) => resolvePlaceholders(p || '', channelName || '', period?.year, period?.month, draft?.lang === 'en' ? 'en' : 'tr')
  const relinkedText = (r) => {
    const label = String(resolveDraft(r.label || '') ?? '').trim() || r.ref
    return r.kind === 'host' ? t('te.tplx.imp.relinkedHost', label) : t('te.tplx.imp.relinkedField', label)
  }
  const langName = (l) => (l === 'en' ? t('te.tpl.langEn') : t('te.tpl.langTr'))
  const busy = source.loading

  return (
    <Dialog open={open} onOpenChange={(o) => { if (!o) onClose() }}>
      <DialogContent className="flex max-h-[92dvh] w-[calc(100vw-1.5rem)] flex-col gap-0 overflow-hidden p-0 sm:max-w-xl"
        data-slot="te-tplx-section-import" showCloseButton={false}
        onCloseAutoFocus={(e) => { if (returnFocusRef?.current) { e.preventDefault(); returnFocusRef.current.focus() } }}>
        <DialogClose asChild>
          <Button type="button" variant="ghost" size="icon" className="absolute top-2.5 right-2.5 size-8 pointer-coarse:size-10"
            aria-label={t('app.close')}>
            <X aria-hidden="true" />
          </Button>
        </DialogClose>
        <DialogHeader className="border-b p-4 pe-14 text-left">
          <DialogTitle className="flex items-center gap-2 [overflow-wrap:anywhere]">
            <ListPlus aria-hidden="true" className="size-4 shrink-0" /> {t('te.tplx.imp.title')}
          </DialogTitle>
          <DialogDescription className="[overflow-wrap:anywhere]">{t('te.tplx.imp.desc')}</DialogDescription>
        </DialogHeader>
        <div className="flex min-h-0 flex-1 flex-col gap-3 overflow-y-auto p-4" data-slot="te-tplx-imp-body">
          {list.loading && (
            <div className="flex flex-col gap-2" role="status" aria-live="polite">
              <span className="sr-only">{t('te.loading')}</span>
              <Skeleton className="h-4 w-40 motion-reduce:animate-none" />
              <Skeleton className="h-10 w-full motion-reduce:animate-none" />
            </div>
          )}
          {list.error && (
            <StatusBlock tone="danger" icon={CircleAlert} title={t('te.imp.listUnavailableTitle')} description={list.error}
              actions={<Button type="button" variant="outline" onClick={loadList} className="pointer-coarse:min-h-10">{t('te.retry')}</Button>} />
          )}
          {gone && (
            <AlertBanner tone="warning" className="mb-0">
              <span data-slot="te-tplx-imp-gone">{t('te.imp.gone', gone)}</span>
            </AlertBanner>
          )}
          {unsupported && (
            <AlertBanner tone="warning" className="mb-0">
              <span data-slot="te-tplx-imp-unsupported">{t('te.tplx.imp.unsupported')}</span>
            </AlertBanner>
          )}
          {list.channels && options.length === 0 && (
            <p className="m-0 text-sm text-muted-foreground" data-slot="te-tplx-imp-empty">{t('te.imp.none')}</p>
          )}
          {list.channels && options.length > 0 && (
            <div className="flex min-w-0 flex-col gap-1.5" data-touch-picker="">
              <span id="te-tplx-imp-source" className="text-sm font-semibold">{t('te.tplx.imp.source')}</span>
              <SearchableSelect ariaLabelledBy="te-tplx-imp-source" value={selected} options={options} wrapLabels
                placeholder={t('te.imp.placeholder')} onChange={pickChannel} />
            </div>
          )}
          {unreadable && (
            <AlertBanner tone="warning" className="mb-0" title={t('te.imp.unreadableTitle')}>
              <span data-slot="te-tplx-imp-unreadable">{unreadable}</span>
            </AlertBanner>
          )}
          {source.loading && (
            <div className="flex flex-col gap-2" role="status" aria-live="polite" data-slot="te-tplx-imp-reading">
              <span className="text-sm text-muted-foreground">{t('te.tplx.imp.loadingTemplate')}</span>
              <Skeleton className="h-14 w-full motion-reduce:animate-none" />
              <Skeleton className="h-14 w-full motion-reduce:animate-none" />
            </div>
          )}
          {tpl && sections.length === 0 && (
            <p className="m-0 text-sm text-muted-foreground" data-slot="te-tplx-imp-no-sections">{t('te.tplx.imp.noSections')}</p>
          )}
          {tpl && sections.length > 0 && (
            <div className="flex min-w-0 flex-col gap-1.5">
              <span id="te-tplx-imp-sections" className="text-sm font-semibold">{t('te.tplx.imp.sections')}</span>
              <RadioGroup aria-labelledby="te-tplx-imp-sections" value={sectionId} onValueChange={setSectionId}
                className="grid gap-2" data-slot="te-tplx-imp-section-list">
                {sections.map((s) => {
                  const rid = `te-tplx-imp-s-${s.id}`
                  return (
                    <FieldLabel key={s.id} htmlFor={rid} className="w-full cursor-pointer" data-slot="te-tplx-imp-section" data-section={s.id}>
                      <ShField orientation="horizontal" className="min-h-10 items-start gap-2 px-3! py-2!">
                        <RadioGroupItem value={s.id} id={rid} className="mt-0.5" />
                        <FieldContent className="gap-0.5">
                          <FieldTitle className="flex flex-wrap items-center gap-2 text-sm">
                            <span className="[overflow-wrap:anywhere]">{titleOf(s)}</span>
                            <Badge variant="outline" className={BADGE_WRAP}>{t(`te.kind.${s.kind}`)}</Badge>
                          </FieldTitle>
                          <FieldDescription className="m-0 text-xs leading-snug [overflow-wrap:anywhere]">
                            {t('te.tplx.imp.items', sectionItemCount(s))}
                          </FieldDescription>
                        </FieldContent>
                      </ShField>
                    </FieldLabel>
                  )
                })}
              </RadioGroup>
            </div>
          )}
          {section && (
            <div className="flex min-w-0 flex-col gap-2 rounded-lg border bg-muted/20 p-3" data-slot="te-tplx-imp-preview">
              <span className="text-sm font-semibold">{t('te.tplx.imp.preview')}</span>
              <SectionContents section={section} resolve={resolveSrc} fieldLabel={srcFieldLabel} t={t} />
            </div>
          )}
          {plan?.error && (
            <AlertBanner tone="danger" className="mb-0">
              <span data-slot="te-tplx-imp-limit">{limitMessage(t, plan.error)}</span>
            </AlertBanner>
          )}
          {plan && !plan.error && plan.langDiffers && (
            <AlertBanner tone="warning" className="mb-0">
              <span data-slot="te-tplx-imp-lang">{t('te.tplx.imp.langWarn', langName(srcLang), langName(draft?.lang))}</span>
            </AlertBanner>
          )}
          {plan && !plan.error && plan.relinked.length > 0 && (
            <AlertBanner tone="info" className="mb-0" title={t('te.tplx.imp.relinkedTitle')}>
              <p className="m-0 text-sm">{t('te.tplx.imp.relinkedHint')}</p>
              <ul className="m-0 mt-1 flex list-disc flex-col gap-0.5 ps-5 text-sm" data-slot="te-tplx-imp-relinked">
                {plan.relinked.map((r) => <li key={`${r.kind}:${r.ref}`} className="[overflow-wrap:anywhere]">{relinkedText(r)}</li>)}
              </ul>
            </AlertBanner>
          )}
          {plan && !plan.error && plan.dropped.length > 0 && (
            <AlertBanner tone="warning" className="mb-0" title={t('te.tplx.imp.droppedTitle')}>
              <p className="m-0 text-sm">{t('te.tplx.imp.droppedHint')}</p>
              <ul className="m-0 mt-1 flex list-disc flex-col gap-0.5 ps-5 text-sm" data-slot="te-tplx-imp-dropped">
                {plan.dropped.map((d, i) => <li key={i} className="[overflow-wrap:anywhere]" data-kind={d.kind}>{droppedText(d)}</li>)}
              </ul>
            </AlertBanner>
          )}
        </div>
        <DialogFooter className="flex-col-reverse gap-2 border-t p-4 sm:flex-row">
          <Button type="button" variant="outline" onClick={onClose} className="pointer-coarse:min-h-10">{t('te.cancel')}</Button>
          <Button type="button" onClick={insert} disabled={!section || !plan || !!plan.error || busy} className="pointer-coarse:min-h-10"
            data-slot="te-tplx-imp-insert">
            <ListPlus aria-hidden="true" /> {t('te.tplx.imp.insert')}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  )
}

function SectionContents({ section, resolve, fieldLabel, t }) {
  if (section.kind === 'text') {
    const text = String(resolve(section.text || '') ?? '').trim()
    return text
      ? <p className="m-0 line-clamp-none text-sm whitespace-pre-wrap [overflow-wrap:anywhere]">{t('te.tplx.imp.text', text.length > 300 ? `${text.slice(0, 300)}…` : text)}</p>
      : <p className="m-0 text-sm text-muted-foreground">{t('te.tplx.imp.previewEmpty')}</p>
  }
  if (section.kind === 'issues') {
    return (
      <p className="m-0 text-sm [overflow-wrap:anywhere]">
        {t('te.tplx.imp.issuesSummary', resolve(section.item_title || '') || '—')}
      </p>
    )
  }
  const items = sectionPreviewItems(section)
  if (!items.length) return <p className="m-0 text-sm text-muted-foreground">{t('te.tplx.imp.previewEmpty')}</p>
  return (
    <ul className="m-0 flex list-none flex-col gap-1 p-0" data-slot="te-tplx-imp-items">
      {section.kind === 'summary' && <li className="text-xs text-muted-foreground">{t('te.tplx.imp.linesCount', items.length)}</li>}
      {items.map((it) => (
        <li key={it.id} className="flex flex-wrap items-center gap-2 text-sm">
          <span className="min-w-0 [overflow-wrap:anywhere]">
            {it.type === 'series' ? resolve(fieldLabel(it.id)) : (resolve(it.label) || '—')}
          </span>
          <ItemBadge item={it} t={t} />
        </li>
      ))}
    </ul>
  )
}

function ItemBadge({ item, t }) {
  const key = item.calc ? 'te.calc.auto'
    : ['number', 'percent', 'yesno', 'text', 'textarea'].includes(item.type) ? `te.type.${item.type}`
      : item.type === 'full' ? 'te.tplx.prev.full'
        : item.type === 'half' ? 'te.tplx.prev.half'
          : null
  if (!key) return null
  return <Badge variant="secondary" className={BADGE_WRAP}>{t(key)}</Badge>
}
