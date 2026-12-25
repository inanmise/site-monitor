import { lazy, useCallback, useState } from 'react'
import { PanelRight } from 'lucide-react'
import { useT } from '../../../i18n/index.jsx'
import { cn } from '@/lib/utils'
import { Switch } from '@/components/shadcn/switch'
import LazySection from '../../ui/LazySection.jsx'
import { useElementWidth } from '../../../hooks/useElementWidth.js'
import { previewAvailable, readPreviewPref, writePreviewPref } from './previewModel.js'

const LivePreviewPane = lazy(() => import('./LivePreviewPane.jsx'))

/**
 * Canlı önizleme düzeni (B, 2026-12-25). Düzenleyicinin bölümlerini (children) sarar; kap yeterince genişse
 * (`PREVIEW_MIN_PX`) üstte bir anahtar gösterir, açıkken bölümlerin sağına yaklaşık önizleme bölmesi koyar. Ağaç her
 * durumda AYNI yapıdadır (anahtar ve bölme yokken yer tutucu `false`): açıp kapatmak, genişlik değişmesi bölümleri yeniden
 * kurmaz (odak, yazılmakta olan metin, açık konular korunur). Bölme ayrı yığında yüklenir; kapalıyken hiçbir kod koşmaz.
 * Tercih kişiseldir (`sm.te.preview`, varsayılan kapalı).
 */
export default function PreviewLayout({ values, template, previous, images, channelName, year, month, resolve, resolveText,
  title, children }) {
  const t = useT()
  const [ref, width] = useElementWidth()
  const [on, setOn] = useState(readPreviewPref)
  const available = previewAvailable(width)
  const shown = on && available
  const toggle = useCallback((next) => {
    setOn(next)
    writePreviewPref(next)
  }, [])
  return (
    <div ref={ref} className="flex flex-col gap-3" data-slot="te-preview-layout" data-preview={shown ? 'on' : 'off'}>
      {available ? (
        <div className="flex flex-wrap items-center justify-end gap-3" data-slot="te-preview-bar">
          <label className="flex cursor-pointer items-center gap-2 text-sm" htmlFor="te-preview-toggle">
            <PanelRight className="size-4 text-muted-foreground" aria-hidden="true" />
            <span>{t('te.live.toggle')}</span>
          </label>
          <Switch id="te-preview-toggle" checked={on} onCheckedChange={toggle} data-slot="te-preview-toggle"
            aria-describedby="te-preview-toggle-hint" />
          <span id="te-preview-toggle-hint" className="sr-only">{t('te.live.toggleHint')}</span>
        </div>
      ) : false}
      <div className={cn(shown && 'grid grid-cols-[minmax(0,1fr)_minmax(0,26rem)] items-start gap-6')}>
        <div className="min-w-0">{children}</div>
        {shown ? (
          <aside className="sticky top-4 flex max-h-[calc(100vh-2rem)] min-w-0 flex-col overflow-hidden rounded-xl border bg-card"
            aria-label={t('te.live.title')} data-slot="te-preview-pane">
            <LazySection sectionKey="te-live-preview" fallback={false}>
              <LivePreviewPane values={values} template={template} previous={previous} images={images}
                channelName={channelName} year={year} month={month} resolve={resolve} resolveText={resolveText} title={title} />
            </LazySection>
          </aside>
        ) : false}
      </div>
    </div>
  )
}
