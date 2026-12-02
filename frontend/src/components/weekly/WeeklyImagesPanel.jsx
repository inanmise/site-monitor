import { useEffect, useMemo, useRef, useState } from 'react'
import { ChevronDown, Images, RotateCcw, Trash2 } from 'lucide-react'
import { api } from '../../api/client'
import { useT } from '../../i18n/index.jsx'
import { useDialog } from '../ui/Dialog.jsx'
import { useToast } from '../ui/Toast.jsx'
import AlertBanner from '../ui/AlertBanner.jsx'
import { formatFileSize } from '../../utils/formatBytes.js'
import { errorInfoOf } from '../../utils/errorMessages.js'
import { isUnsureResult } from '../../utils/unsureResult.js'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import { Card } from '@/components/shadcn/card'
import { Collapsible, CollapsibleContent, CollapsibleTrigger } from '@/components/shadcn/collapsible'
import { cn } from '@/lib/utils'
import { deleteRefusal, imageUsageFromIds, installPrintEagerImages, referencedImageIds, weeklyReportHref } from './weeklyImages.js'

/** L4: canlı içerik bu kadar durulduktan sonra taranır (her tuş vuruşunda tüm içerik metne çevrilmesin). */
export const USAGE_SETTLE_MS = 300

/** Değer `ms` boyunca değişmeden kalınca döner; ilk değer hemen. */
function useSettled(value, ms) {
  const [settled, setSettled] = useState(value)
  useEffect(() => {
    if (Object.is(settled, value)) return undefined
    const id = setTimeout(() => setSettled(value), ms)
    return () => clearTimeout(id)
  }, [value, ms]) // eslint-disable-line react-hooks/exhaustive-deps
  return settled
}

/**
 * Rapor görselleri paneli (2026-11-26, P10): rapora yüklenen görsellerin listesi (meta `GET /{id}` ile zaten gelir).
 * Metinde (kaydedilmemiş değişiklik dahil) ya da sunucudaki kayıtlı içerikte geçen görsel "Kullanılıyor" — silinemez;
 * ikisinde de geçmeyen "Kullanılmıyor" işaretlenir ve (düzenlenebilirken) silinebilir (`DELETE /images/{id}`).
 * Görsel yoksa çizilmez. Test kancaları: `wr-images` (+ `data-unused`), `wr-image` (+ `data-used`), `wr-image-delete`.
 * Kullanım (L4) yazma durulunca hesaplanır; silmeden önce EN SON içerikle yeniden denetlenir (az önce metne eklenen
 * görsel silinmez).
 * Silme reddi (M2, 2026-12-02): sunucu görseli silmezse (başka raporda kullanılıyor / denetlenemedi / geçici hata) görsel
 * listede KALIR ve satırın altında nedeni yazılır (`wr-image-refusal` + `data-kind`); kullanıldığı haftalar bağlantıdır
 * (`onOpenReport(id)` — sayfanın kaydedilmemiş-değişiklik yolu; Ctrl / orta tık yeni sekme), geçici hatada "Tekrar dene".
 */
export default function WeeklyImagesPanel({ images, content, savedJson, editable, onDeleted, onOpenReport, onRecheck }) {
  const t = useT()
  const { showConfirm } = useDialog()
  const toast = useToast()
  const [open, setOpen] = useState(false)
  const [busyId, setBusyId] = useState(null)
  /** Görsel kimliği → son silme reddi (M2); görsel kimlikleri tekil olduğundan rapor değişse de karışmaz. */
  const [refusals, setRefusals] = useState({})
  useEffect(() => { installPrintEagerImages() }, [])
  const contentRef = useRef(content)
  contentRef.current = content
  const settled = useSettled(content, USAGE_SETTLE_MS)
  const savedIds = useMemo(() => (savedJson == null ? null : referencedImageIds(savedJson)), [savedJson])
  const liveIds = useMemo(() => referencedImageIds(settled), [settled])
  const rows = useMemo(() => imageUsageFromIds(images, liveIds, savedIds), [images, liveIds, savedIds])
  if (!rows.length) return null
  const unused = rows.filter((r) => r.deletable).length

  /** Görsel şu an (durulmayı beklemeden) metinde ya da kayıtlı içerikte geçiyor mu? */
  const usedNowOrSaved = (id) => referencedImageIds(contentRef.current).has(id) || savedIds == null || savedIds.has(id)

  const setRefusal = (id, value) => setRefusals((p) => {
    if (value == null && !(id in p)) return p
    const next = { ...p }
    if (value == null) delete next[id]
    else next[id] = value
    return next
  })

  /** `confirmed`: "Tekrar dene" (geçici hatadan sonra) onayı yeniden sormaz — kullanıcı az önce onayladı. */
  async function remove(img, { confirmed = false } = {}) {
    if (busyId != null) return
    if (usedNowOrSaved(img.id)) { toast.info(t('wr.img.nowUsed')); return }
    if (!confirmed) {
      const ok = await showConfirm({
        title: t('wr.img.deleteTitle'),
        message: t('wr.img.deleteMsg', img.caption || t('wr.img.untitled', img.id)),
        variant: 'danger',
        confirmText: t('wr.img.delete'),
        cancelText: t('wr.cancel'),
      })
      if (!ok) return
      // Onay penceresi açıkken metne eklenmiş olabilir
      if (usedNowOrSaved(img.id)) { toast.info(t('wr.img.nowUsed')); return }
    }
    setBusyId(img.id)
    try {
      const res = await api.weeklyReports.deleteImage(img.id)
      if (res?.success) {
        setRefusal(img.id, null)
        toast.success(t('wr.img.deleted'))
        onDeleted?.(img.id)
        return
      }
      const refusal = deleteRefusal(res, errorInfoOf(res))
      if (refusal) setRefusal(img.id, refusal)
      else if (isUnsureResult(res)) await settleUnsure(img)
      else toast.error(res?.error || t('wr.img.deleteFailedText'))
    } catch {
      // İstek atıldı ama yanıt yok — silinmiş olabilir
      await settleUnsure(img)
    } finally {
      setBusyId(null)
    }
  }

  /**
   * Silme isteğinin sonucu bilinmiyor (zaman aşımı, ağ kopması, kodsuz 502 / 503 / 504): körlemesine yeniden denenmez,
   * raporun görsel listesi YENİDEN OKUNUR (`onRecheck` → güncel liste ya da okunamadıysa null) ve sonuç açıkça söylenir.
   */
  async function settleUnsure(img) {
    let fresh = null
    try { fresh = onRecheck ? await onRecheck() : null } catch { fresh = null }
    if (!Array.isArray(fresh)) { toast.error(t('wr.img.deleteUnsureUnread')); return }
    if (fresh.some((x) => x?.id === img.id)) { toast.error(t('wr.img.deleteUnsureKept')); return }
    setRefusal(img.id, null)
    toast.success(t('wr.img.deleteUnsureDone'))
  }

  function openReport(e, id) {
    if (!onOpenReport || e.button !== 0 || e.metaKey || e.ctrlKey || e.shiftKey || e.altKey) return
    e.preventDefault()
    onOpenReport(id)
  }

  function refusalNotice(img) {
    const r = refusals[img.id]
    if (!r) return null
    const title = t(r.kind === 'in_use' ? 'wr.img.inUseTitle' : r.kind === 'unknown' ? 'wr.img.useUnknownTitle' : 'wr.img.unavailableTitle')
    const fallback = t(r.kind === 'in_use' ? 'wr.img.inUseText' : r.kind === 'unknown' ? 'wr.img.useUnknownText' : 'wr.img.unavailableText')
    const retry = r.kind === 'unavailable' && editable && img.deletable
    return (
      <div data-slot="wr-image-refusal" data-kind={r.kind} className="min-w-0">
        <AlertBanner tone={r.kind === 'unavailable' ? 'danger' : 'warning'} title={title} className="mb-0"
          actions={retry ? (
            <Button type="button" variant="outline" size="sm" data-slot="wr-image-retry" disabled={busyId != null}
              className="pointer-coarse:h-10" onClick={() => remove(img, { confirmed: true })}>
              <RotateCcw aria-hidden="true" />{t('wr.img.retryDelete')}
            </Button>
          ) : undefined}>
          <p className="m-0">{r.text || fallback}</p>
          {r.kind === 'in_use' && r.usedBy.length > 0 && (
            <div className="mt-0.5 min-w-0">
              <p className="m-0 font-medium">{t('wr.img.usedIn')}</p>
              <ul data-slot="wr-image-used-by" className="m-0 mt-1 flex list-none flex-wrap gap-x-4 gap-y-1 p-0">
                {r.usedBy.map((u) => (
                  <li key={u.reportId} className="min-w-0">
                    <a href={weeklyReportHref(u.reportId)} data-slot="wr-image-used-by-link" data-report={u.reportId}
                      onClick={(e) => openReport(e, u.reportId)}
                      className="inline-flex items-center font-medium text-primary underline underline-offset-4 [overflow-wrap:anywhere] pointer-coarse:min-h-10">
                      {u.label}
                    </a>
                  </li>
                ))}
                {r.usedMore && <li data-slot="wr-image-used-more" className="inline-flex items-center pointer-coarse:min-h-10">{t('wr.img.usedInMore')}</li>}
              </ul>
            </div>
          )}
        </AlertBanner>
      </div>
    )
  }

  return (
    <Card data-slot="wr-images" data-unused={unused || undefined} className="gap-0 py-0 shadow-xs">
      <Collapsible open={open} onOpenChange={setOpen}>
        <CollapsibleTrigger asChild>
          <Button type="button" variant="ghost" data-slot="wr-images-toggle"
            className="h-auto min-h-12 w-full justify-between gap-2 rounded-none px-4 py-3 text-left font-semibold whitespace-normal">
            <span className="flex min-w-0 flex-wrap items-center gap-2">
              <Images aria-hidden="true" className="size-4 shrink-0 text-muted-foreground" />
              <span className="text-sm">{t('wr.img.title', rows.length)}</span>
              {unused > 0 && (
                <Badge variant="outline" className="rounded-full border-amber-500/50 text-amber-700 dark:text-amber-400">{t('wr.img.unusedCount', unused)}</Badge>
              )}
            </span>
            <ChevronDown aria-hidden="true" className={cn('size-4 shrink-0 text-muted-foreground transition-transform motion-reduce:transition-none', open && 'rotate-180')} />
          </Button>
        </CollapsibleTrigger>
        <CollapsibleContent>
          <div className="flex flex-col gap-2 border-t px-4 py-3">
            <p className="text-xs text-muted-foreground">{editable ? t('wr.img.hintEdit') : t('wr.img.hintRead')}</p>
            <ul className="m-0 flex list-none flex-col gap-2 p-0">
              {rows.map((img) => (
                <li key={img.id} data-slot="wr-image" data-used={img.used || undefined}
                  data-refused={refusals[img.id]?.kind}
                  className="flex min-w-0 flex-col gap-2 rounded-lg border p-2">
                  <div className="flex min-w-0 items-start gap-3">
                    <img src={`/api/weekly-reports/images/${img.id}`} alt={img.caption || t('wr.img.untitled', img.id)} loading="lazy"
                      data-wr-print-eager=""
                      className="size-14 shrink-0 rounded-md border bg-muted object-cover" />
                    <div className="flex min-w-0 flex-1 flex-col gap-1">
                      <span className="text-sm font-medium [overflow-wrap:anywhere]">{img.caption || t('wr.img.untitled', img.id)}</span>
                      <span className="flex flex-wrap items-center gap-1.5 text-xs text-muted-foreground">
                        {img.size_bytes != null && <span className="tabular-nums">{formatFileSize(img.size_bytes)}</span>}
                        {img.used ? (
                          <Badge variant="outline" className="rounded-full border-success/40 text-success">
                            {img.usedNow ? t('wr.img.used') : t('wr.img.usedSaved')}
                          </Badge>
                        ) : refusals[img.id]?.kind === 'in_use' ? (
                          <Badge variant="outline" data-slot="wr-image-used-elsewhere" className="rounded-md overflow-visible whitespace-normal">{t('wr.img.usedElsewhere')}</Badge>
                        ) : (
                          <Badge variant="outline" className="rounded-full border-amber-500/50 text-amber-700 dark:text-amber-400">{t('wr.img.unused')}</Badge>
                        )}
                      </span>
                    </div>
                    {editable && img.deletable && (
                      <Button type="button" variant="ghost" size="icon" data-slot="wr-image-delete" disabled={busyId != null}
                        aria-label={t('wr.img.deleteFor', img.caption || t('wr.img.untitled', img.id))} title={t('wr.img.delete')}
                        className="shrink-0 text-destructive pointer-coarse:size-10" onClick={() => remove(img)}>
                        <Trash2 aria-hidden="true" />
                      </Button>
                    )}
                  </div>
                  {refusalNotice(img)}
                </li>
              ))}
            </ul>
          </div>
        </CollapsibleContent>
      </Collapsible>
    </Card>
  )
}
