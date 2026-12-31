import { useCallback, useEffect, useState } from 'react'
import { useT } from '../../i18n/index.jsx'
import { importWithDeadline, isImportTimeout } from '../../utils/importWithDeadline.js'
import { Button } from '@/components/shadcn/button'
import { Skeleton } from '@/components/shadcn/skeleton'
import { Dialog, DialogContent, DialogDescription, DialogHeader, DialogTitle } from '@/components/shadcn/dialog'
import AlertBanner from '../ui/AlertBanner.jsx'

/**
 * ŞABLON DÜZENLEYİCİSİNİN TEMBEL PENCERELERİ (2026-12-25, paket D): "Form önizlemesi" (rapor düzenleyicisinin bloklarını
 * taşır) ve "Başka kanaldan bölüm al" YALNIZ ilk açılışta, süre sınırlı `importWithDeadline` ile yüklenir — düzenleyici
 * onları ön-yükleme grafiğinde taşımaz (kapı: lazyChunks.test.js). Parça inemezse düzenleyici ÇÖKMEZ: pencere yerinde
 * "yüklenemedi" + "Tekrar dene" gösterir; taslak kaybolmaz. Başarısız yükleme önbelleğe alınmaz.
 */
const LOADERS = {
  formPreview: () => importWithDeadline(() => import('./TemplateFormPreview.jsx')),
  sectionImport: () => importWithDeadline(() => import('./TemplateSectionImport.jsx')),
}
const TITLES = { formPreview: 'te.tplx.prev.title', sectionImport: 'te.tplx.imp.title' }
const SLOTS = { formPreview: 'te-tplx-form-preview', sectionImport: 'te-tplx-section-import' }
const loaded = new Map()
const inflight = new Map()

export function loadTemplateDialog(kind) {
  if (loaded.has(kind)) return Promise.resolve(loaded.get(kind))
  if (!inflight.has(kind)) {
    const p = LOADERS[kind]().then((m) => {
      const Comp = m?.default
      if (!Comp) throw new Error('template dialog has no default export')
      loaded.set(kind, Comp)
      return Comp
    }).finally(() => { inflight.delete(kind) })
    inflight.set(kind, p)
  }
  return inflight.get(kind)
}

function useTemplateDialog(kind, enabled) {
  const [state, setState] = useState({ failed: false, timedOut: false, attempt: 0, tick: 0 })
  const Comp = loaded.get(kind) || null
  const { attempt } = state
  useEffect(() => {
    if (!enabled || loaded.has(kind)) return undefined
    let alive = true
    loadTemplateDialog(kind).then(
      () => { if (alive) setState((s) => ({ ...s, failed: false, timedOut: false, tick: s.tick + 1 })) },
      (e) => { if (alive) setState((s) => ({ ...s, failed: true, timedOut: isImportTimeout(e) })) },
    )
    return () => { alive = false }
  }, [kind, enabled, attempt])
  const retry = useCallback(() => setState((s) => ({ ...s, failed: false, timedOut: false, attempt: s.attempt + 1 })), [])
  return { Comp, failed: state.failed && !Comp, timedOut: state.timedOut, retry }
}

/**
 * Tembel pencere: `kind` = `formPreview` | `sectionImport`. İlk `open`'da yüklenir; yüklendikten sonra hep bağlı kalır
 * (kapanış animasyonu ve odak dönüşü pencerenin kendisinde). Diğer prop'lar pencereye aynen geçer.
 */
export default function LazyTemplateDialog({ kind, open, onClose, ...props }) {
  const [wanted, setWanted] = useState(open)
  if (open && !wanted) setWanted(true)
  const part = useTemplateDialog(kind, wanted)
  const t = useT()
  if (part.Comp) {
    const Comp = part.Comp
    return <Comp open={open} onClose={onClose} {...props} />
  }
  if (!open) return null
  return (
    <Dialog open onOpenChange={(o) => { if (!o) onClose() }}>
      <DialogContent className="w-[calc(100vw-1.5rem)] sm:max-w-md" data-slot={`${SLOTS[kind]}-part`}>
        <DialogHeader className="text-left">
          <DialogTitle className="[overflow-wrap:anywhere]">{t(TITLES[kind])}</DialogTitle>
          <DialogDescription className="sr-only">{t('te.loading')}</DialogDescription>
        </DialogHeader>
        {part.failed ? (
          <div data-slot={`${SLOTS[kind]}-part-failed`}>
            <AlertBanner tone="danger" title={t('te.tplx.partTitle')}
              actions={<Button type="button" size="sm" variant="outline" className="pointer-coarse:min-h-10" onClick={part.retry}>{t('te.retry')}</Button>}>
              {part.timedOut ? t('te.tplx.partSlow') : t('te.pageUpdated')}
            </AlertBanner>
          </div>
        ) : (
          <div role="status" aria-live="polite" className="flex flex-col gap-2" data-slot={`${SLOTS[kind]}-part-loading`}>
            <span className="sr-only">{t('te.loading')}</span>
            <Skeleton aria-hidden="true" className="h-4 w-3/4 max-w-full motion-reduce:animate-none" />
            <Skeleton aria-hidden="true" className="h-4 w-1/2 max-w-full motion-reduce:animate-none" />
          </div>
        )}
      </DialogContent>
    </Dialog>
  )
}
