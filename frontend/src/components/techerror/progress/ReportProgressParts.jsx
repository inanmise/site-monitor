/**
 * Kanal raporu düzenleyicisinde HIZLI İLERLEME (2026-12-25, UX paketi A — kullanıcı onayı): doluluk çubuğu, "sıradaki boş
 * alana git" düğmesi (+ Alt+N) ve alan araması. Hepsi küçük `memo` yapraklardır — yalnız ilkel değerler ya da kararlı işlevler
 * alır; yazarken bölümleri yeniden çizdirmez. Kurallar `progressModel.js`'te (saf); gidiş yolu hazırlık panelinin "Git"i ile
 * aynıdır (`ReportEditor.goToReady` / `readinessTarget`): bölüm (ve konu) açılır, hedef çizilince odaklanılır.
 *
 * Test kancaları: `te-progress` (+ `data-state`), `te-progress-text`, `te-progress-pct`, `te-next-empty` (+ `data-count`),
 * `te-field-search`, `te-field-search-input`, `te-field-search-option` (+ `data-kind`, `data-key`), `te-field-search-more`.
 */
import { memo, useRef, useState } from 'react'
import { ArrowDownToLine, Search } from 'lucide-react'
import { useT } from '../../../i18n/index.jsx'
import { useToast } from '../../ui/Toast.jsx'
import { Button } from '@/components/shadcn/button'
import { Badge } from '@/components/shadcn/badge'
import { Progress } from '@/components/shadcn/progress'
import { Popover, PopoverContent, PopoverTrigger } from '@/components/shadcn/popover'
import { Command, CommandInput, CommandItem, CommandList } from '@/components/shadcn/command'
import { useLatestCallback } from '../../../hooks/useLatestCallback.js'
import { cn } from '@/lib/utils'
import { FIELD_SEARCH_LIMIT, emptyNavItems, nextEmptyItem, readyItemKey, searchFields } from './progressModel.js'

/** Doluluk metni (durum → anahtar). */
function progressText(t, state, filled, total) {
  switch (state) {
    case 'partial': return t('te.prog.text', filled, total)
    case 'full': return t('te.prog.full', filled, total)
    case 'ready': return total > 0 ? t('te.prog.ready', filled, total) : t('te.prog.readyEmpty')
    case 'empty': return t('te.prog.empty')
    default: return t('te.prog.unknown')
  }
}

/**
 * Başlıktaki ince doluluk çubuğu. Yeşil YALNIZ rapor hazırken (`state === 'ready'`); ölçü bilinmezse yüzde ve çubuk yok,
 * nötr cümle.
 */
function ReportProgressImpl({ state, percent, filled, total }) {
  const t = useT()
  const bar = percent != null && Number.isFinite(total) && total > 0
  return (
    <div data-slot="te-progress" data-state={state} className="flex flex-col gap-1.5">
      <div className="flex flex-wrap items-baseline justify-between gap-x-3 gap-y-0.5">
        <p className="m-0 text-sm font-medium [overflow-wrap:anywhere]" data-slot="te-progress-text">
          {progressText(t, state, filled, total)}
        </p>
        {bar && (
          <span className="text-xs text-muted-foreground tabular-nums" data-slot="te-progress-pct">{t('te.prog.pct', percent)}</span>
        )}
      </div>
      {bar && (
        <Progress value={percent} max={100} aria-label={t('te.prog.aria')} className="h-1.5 bg-muted"
          indicatorClassName={state === 'ready' ? 'bg-success' : 'bg-primary'} />
      )}
    </div>
  )
}
export const ReportProgress = memo(ReportProgressImpl)

/** "Sıradaki boş alan" düğmesi: boş kalem sayısını gösterir; sayı 0 iken de basılabilir (ne olduğunu söyler). */
function NextEmptyButtonImpl({ count, onNext }) {
  const t = useT()
  return (
    <Button type="button" variant="outline" size="sm" onClick={onNext} data-slot="te-next-empty" data-count={count}
      aria-keyshortcuts="Alt+N" title={t('te.next.title')}
      className="h-auto min-h-8 whitespace-normal py-1.5 text-left pointer-coarse:min-h-10">
      <ArrowDownToLine aria-hidden="true" />
      <span className="[overflow-wrap:anywhere]">{t('te.next.button')}</span>
      {count > 0 && (
        <>
          <Badge variant="secondary" className="rounded-md overflow-visible tabular-nums" aria-hidden="true">{count}</Badge>
          <span className="sr-only">{t('te.next.countAria', count)}</span>
        </>
      )}
    </Button>
  )
}
export const NextEmptyButton = memo(NextEmptyButtonImpl)

/**
 * "Sıradaki boş alana git" davranışı: imleç (son gidilen kalem) bileşen ömrü boyunca tutulur; sonda başa döner. Boş kalem
 * yoksa ne olduğu söylenir — hazırlık bilinmiyorsa "denetlenemedi", asla "hazır" denmez.
 *   readinessRef: güncel `reportReadiness` sonucu (ref — her tuşta yeni işlev üretmesin)
 *   onGo(item):   hedefe git (düzenleyicinin `goToReady`'si)
 */
export function useNextEmpty({ readinessRef, onGo }) {
  const t = useT()
  const toast = useToast()
  const cursor = useRef(null)
  return useLatestCallback(() => {
    const r = readinessRef.current
    const items = emptyNavItems(r)
    const { item, index } = nextEmptyItem(items, cursor.current)
    if (!item) {
      cursor.current = null
      if (!r || r.known === false) toast.info(t('te.next.unknown'))
      else if (r.warnings > 0) toast.info(t(r.warnings === 1 ? 'te.next.noneChecks.one' : 'te.next.noneChecks', r.warnings))
      else toast.success(t('te.next.none'))
      return
    }
    cursor.current = { key: readyItemKey(item), index }
    onGo(item)
  })
}

const KIND_KEY = { section: 'te.fsearch.kind.section', field: 'te.fsearch.kind.field', slot: 'te.fsearch.kind.slot', topic: 'te.fsearch.kind.topic' }

/**
 * Alan araması (shadcn Combobox: Popover + Command). Bölüm / alan / görsel yuvası / konu adlarında Türkçe katlanmış arar;
 * seçilen hedefe gidilir (`onPick(target, kind)`). Aranacak liste pencere açılırken bir kez alınır (`getEntries`, kararlı
 * işlev) — yazarken düzenleyici yeniden hesaplamaz. Sonuçlar en çok `FIELD_SEARCH_LIMIT`; fazlası söylenir.
 */
function FieldSearchImpl({ getEntries, onPick }) {
  const t = useT()
  const [open, setOpen] = useState(false)
  const [q, setQ] = useState('')
  const [entries, setEntries] = useState([])
  const picked = useRef(false)

  const onOpenChange = (next) => {
    setOpen(next)
    if (next) {
      picked.current = false
      let list = []
      try { list = getEntries() || [] } catch { list = [] }
      setEntries(list)
    } else setQ('')
  }
  const { items, total } = searchFields(entries, q, FIELD_SEARCH_LIMIT)
  const query = q.trim()

  const pick = (e) => {
    picked.current = true
    setOpen(false)
    setQ('')
    onPick(e.target, e.kind)
  }

  return (
    <Popover open={open} onOpenChange={onOpenChange}>
      <PopoverTrigger asChild>
        <Button type="button" variant="outline" size="sm" data-slot="te-field-search" aria-haspopup="listbox"
          className="h-auto min-h-8 whitespace-normal py-1.5 text-left pointer-coarse:min-h-10">
          <Search aria-hidden="true" />
          <span className="[overflow-wrap:anywhere]">{t('te.fsearch.button')}</span>
        </Button>
      </PopoverTrigger>
      <PopoverContent align="end" className="z-(--z-menu) w-96 max-w-[calc(100vw-2rem)] p-0"
        onCloseAutoFocus={(e) => { if (picked.current) e.preventDefault() }}>
        <Command shouldFilter={false} loop label={t('te.fsearch.label')}>
          <CommandInput value={q} onValueChange={setQ} maxLength={120} placeholder={t('te.fsearch.ph')}
            aria-label={t('te.fsearch.label')} data-slot="te-field-search-input" className="text-base md:text-sm" />
          <CommandList className="max-h-[min(60vh,22rem)]">
            {!query && <p className="m-0 px-3 py-4 text-sm text-muted-foreground" data-slot="te-field-search-hint">{t('te.fsearch.hint')}</p>}
            {query && items.length === 0 && (
              <p className="m-0 px-3 py-4 text-sm text-muted-foreground" data-slot="te-field-search-none">{t('te.fsearch.none')}</p>
            )}
            {items.map((e) => (
              <CommandItem key={e.key} value={e.key} onSelect={() => pick(e)} data-slot="te-field-search-option"
                data-kind={e.kind} data-key={e.key} className="items-start gap-2 pointer-coarse:min-h-10">
                <Badge variant="outline" className="mt-0.5 shrink-0 rounded-md overflow-visible">{t(KIND_KEY[e.kind] || KIND_KEY.field)}</Badge>
                <span className="flex min-w-0 flex-col">
                  <span className={cn('font-medium [overflow-wrap:anywhere]', !e.label && 'italic text-muted-foreground')}>
                    {e.label || t('te.fsearch.untitled')}
                  </span>
                  {e.section && <span className="text-xs text-muted-foreground [overflow-wrap:anywhere]">{e.section}</span>}
                </span>
              </CommandItem>
            ))}
            {total > items.length && (
              <p className="m-0 border-t px-3 py-2 text-xs text-muted-foreground" data-slot="te-field-search-more">
                {t('te.fsearch.more', total - items.length)}
              </p>
            )}
          </CommandList>
        </Command>
      </PopoverContent>
    </Popover>
  )
}
export const FieldSearch = memo(FieldSearchImpl)
