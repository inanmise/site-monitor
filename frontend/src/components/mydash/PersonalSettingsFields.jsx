import { useMemo } from 'react'
import { ArrowDown, ArrowUp, Plus, Trash2 } from 'lucide-react'
import { useT } from '../../i18n/index.jsx'
import Field from '../ui/Field.jsx'
import { Button } from '@/components/shadcn/button'
import { Input } from '@/components/shadcn/input'
import { Textarea } from '@/components/shadcn/textarea'
import { NativeSelect, NativeSelectOption } from '@/components/shadcn/native-select'
import { ToggleGroup, ToggleGroupItem } from '@/components/shadcn/toggle-group'
import {
  LINKS_MAX, LINK_LABEL_MAX, NOTE_MAX, draftToLink, linkToDraft, linkableTabs, normalizeLinks, noteLength, noteProblem,
} from './personalModel.js'

/** Taslak satırlar için kararlı anahtar (sayaç — liste sıralanınca odak / girdi satırında kalsın). */
let draftSeq = 0
export const newDraft = (link) => ({ key: 'l' + (++draftSeq), ...(link ? linkToDraft(link) : { label: '', kind: 'tab', tab: '', params: null, url: '' }) })

/** Saklanan bağlantılar → taslak listesi. */
export const draftsOf = (links) => (normalizeLinks(links) || []).map((l) => newDraft(l))

/**
 * Taslak listesi → `{links, errors}`. `errors` alan adı → çeviri anahtarı (alanın altında gösterilir); `links` geçerli bağlantılar
 * (hata varsa null). Tamamen boş satır (ad yok, hedef yok) yok sayılır — kullanıcı "Ekle"ye basıp vazgeçmiş olabilir.
 */
export function validateDrafts(drafts, origin) {
  const errors = {}
  const links = []
  drafts.forEach((d, i) => {
    const blank = !String(d.label || '').trim() && (d.kind === 'url' ? !String(d.url || '').trim() : !d.tab)
    if (blank) return
    const r = draftToLink(d, origin)
    if (r.errors) {
      if (r.errors.label) errors[`link-${i}-label`] = 'mydash.ql.err.' + r.errors.label
      if (r.errors.target) errors[`link-${i}-target`] = 'mydash.ql.err.' + r.errors.target
    } else links.push(r.link)
  })
  return { links: Object.keys(errors).length ? null : links, errors }
}

/** Not alanı (yalnız `note` türü). */
export function NoteField({ value, onChange, error }) {
  const t = useT()
  const count = noteLength(value)
  return (
    <Field label={t('mydash.note.label')} name="note" error={error}
      hint={`${t('mydash.note.hint')} · ${t('mydash.wset.titleCount', count, NOTE_MAX)}`}>
      {({ id, describedBy, invalid }) => (
        <Textarea id={id} value={value} onChange={(e) => onChange(e.target.value)} rows={6}
          aria-describedby={describedBy} aria-invalid={invalid} className="min-h-32 [overflow-wrap:anywhere]"
          placeholder={t('mydash.note.placeholder')} data-slot="mydash-note-input" />
      )}
    </Field>
  )
}

export const noteError = (value) => {
  const p = noteProblem(value)
  return p ? 'mydash.note.err.' + p : null
}

/**
 * Hızlı bağlantı düzenleyicisi (yalnız `quick_links` türü): satır başına ad, tür (uygulama sayfası | dış adres), hedef; sıra
 * değiştirme ve silme. Uygulama sayfası listesi geçerli sekmelerden (Panom hariç), adı sayfanın başlığı. Dış adres yalnız
 * http(s); bu uygulamanın kendi adresi (`?tab=…`) kayıtta sayfa bağlantısına çevrilir.
 */
export function LinksEditor({ drafts, onChange, errors }) {
  const t = useT()
  const tabs = useMemo(() => linkableTabs()
    .map((tab) => ({ tab, label: t(`meta.tab.${tab}.title`) }))
    .sort((a, b) => a.label.localeCompare(b.label, 'tr', { sensitivity: 'base' })), [t])
  const update = (key, patch) => onChange(drafts.map((d) => (d.key === key ? { ...d, ...patch } : d)))
  const move = (i, dir) => {
    const j = i + dir
    if (j < 0 || j >= drafts.length) return
    const next = drafts.slice()
    const [it] = next.splice(i, 1)
    next.splice(j, 0, it)
    onChange(next)
  }
  const remove = (key) => onChange(drafts.filter((d) => d.key !== key))
  const full = drafts.length >= LINKS_MAX
  return (
    <fieldset className="m-0 flex min-w-0 flex-col gap-2 border-0 p-0" data-slot="mydash-ql-editor">
      <legend className="mb-1 text-sm font-semibold">{t('mydash.ql.title')}</legend>
      <p className="m-0 mb-1 text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('mydash.ql.hint', LINKS_MAX)}</p>
      {drafts.length === 0 && (
        <p className="m-0 text-sm text-muted-foreground" data-slot="mydash-ql-empty">{t('mydash.ql.editorEmpty')}</p>
      )}
      <ol className="m-0 flex list-none flex-col gap-3 p-0">
        {drafts.map((d, i) => {
          const tabKnown = !d.tab || tabs.some((x) => x.tab === d.tab)
          const paramCount = d.kind === 'tab' && d.params ? Object.keys(d.params).length : 0
          return (
            <li key={d.key} className="min-w-0 rounded-lg border p-3" data-slot="mydash-ql-row" data-kind={d.kind}>
              <div className="mb-2 flex flex-wrap items-center gap-2">
                <span className="text-sm font-semibold">{t('mydash.ql.rowTitle', i + 1)}</span>
                <span className="ml-auto flex items-center gap-1">
                  <Button type="button" variant="ghost" size="icon-sm" className="pointer-coarse:size-10" onClick={() => move(i, -1)}
                    disabled={i === 0} aria-label={t('mydash.ql.up', i + 1)} title={t('mydash.ql.up', i + 1)} data-slot="mydash-ql-up">
                    <ArrowUp aria-hidden="true" />
                  </Button>
                  <Button type="button" variant="ghost" size="icon-sm" className="pointer-coarse:size-10" onClick={() => move(i, 1)}
                    disabled={i === drafts.length - 1} aria-label={t('mydash.ql.down', i + 1)} title={t('mydash.ql.down', i + 1)}
                    data-slot="mydash-ql-down">
                    <ArrowDown aria-hidden="true" />
                  </Button>
                  <Button type="button" variant="ghost" size="icon-sm" className="pointer-coarse:size-10" onClick={() => remove(d.key)}
                    aria-label={t('mydash.ql.remove', i + 1)} title={t('mydash.ql.remove', i + 1)} data-slot="mydash-ql-remove">
                    <Trash2 aria-hidden="true" />
                  </Button>
                </span>
              </div>
              <Field label={t('mydash.ql.label')} name={`link-${i}-label`} error={errors[`link-${i}-label`] ? t(errors[`link-${i}-label`], LINK_LABEL_MAX) : null}>
                {({ id, describedBy, invalid }) => (
                  <Input id={id} value={d.label} onChange={(e) => update(d.key, { label: e.target.value })} autoComplete="off"
                    aria-describedby={describedBy} aria-invalid={invalid} className="pointer-coarse:h-10" data-slot="mydash-ql-label" />
                )}
              </Field>
              <Field label={t('mydash.ql.kind')} name={`link-${i}-kind`}>
                {({ labelId }) => (
                  <ToggleGroup type="single" variant="outline" size="sm" value={d.kind} aria-labelledby={labelId}
                    onValueChange={(v) => { if (v) update(d.key, { kind: v }) }} className="flex-wrap" data-slot="mydash-ql-kind">
                    <ToggleGroupItem value="tab" className="px-3 pointer-coarse:h-10" data-slot="mydash-ql-kind-tab">{t('mydash.ql.kindTab')}</ToggleGroupItem>
                    <ToggleGroupItem value="url" className="px-3 pointer-coarse:h-10" data-slot="mydash-ql-kind-url">{t('mydash.ql.kindUrl')}</ToggleGroupItem>
                  </ToggleGroup>
                )}
              </Field>
              {d.kind === 'url' ? (
                <Field label={t('mydash.ql.url')} name={`link-${i}-target`} hint={t('mydash.ql.urlHint')}
                  error={errors[`link-${i}-target`] ? t(errors[`link-${i}-target`]) : null}>
                  {({ id, describedBy, invalid }) => (
                    <Input id={id} value={d.url} onChange={(e) => update(d.key, { url: e.target.value })} inputMode="url" autoComplete="off"
                      placeholder="https://" aria-describedby={describedBy} aria-invalid={invalid} className="pointer-coarse:h-10"
                      data-slot="mydash-ql-url" />
                  )}
                </Field>
              ) : (
                <Field label={t('mydash.ql.tab')} name={`link-${i}-target`}
                  hint={paramCount ? t('mydash.ql.paramsKept', paramCount) : undefined}
                  error={errors[`link-${i}-target`] ? t(errors[`link-${i}-target`]) : null}>
                  {({ id, describedBy, invalid }) => (
                    <NativeSelect id={id} value={d.tab} onChange={(e) => update(d.key, { tab: e.target.value, params: e.target.value === d.tab ? d.params : null })}
                      aria-describedby={describedBy} aria-invalid={invalid} className="w-full" data-slot="mydash-ql-tab">
                      <NativeSelectOption value="">{t('mydash.ql.tabPick')}</NativeSelectOption>
                      {!tabKnown && <NativeSelectOption value={d.tab}>{t('mydash.ql.tabUnknown', d.tab)}</NativeSelectOption>}
                      {tabs.map((x) => <NativeSelectOption key={x.tab} value={x.tab}>{x.label}</NativeSelectOption>)}
                    </NativeSelect>
                  )}
                </Field>
              )}
            </li>
          )
        })}
      </ol>
      <div className="flex flex-wrap items-center gap-2">
        <Button type="button" variant="outline" size="sm" className="pointer-coarse:h-10" disabled={full}
          onClick={() => onChange([...drafts, newDraft(null)])} data-slot="mydash-ql-add">
          <Plus aria-hidden="true" />{t('mydash.ql.add')}
        </Button>
        {full && <span className="text-xs text-muted-foreground" data-slot="mydash-ql-full">{t('mydash.ql.full', LINKS_MAX)}</span>}
      </div>
    </fieldset>
  )
}
