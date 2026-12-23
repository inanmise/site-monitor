import { useCallback, useEffect, useRef, useState } from 'react'
import { RefreshCw, Upload, X } from 'lucide-react'
import { api } from '../../api/client'
import { useLanguage, useT } from '../../i18n/index.jsx'
import { errorInfoOf } from '../../utils/errorMessages.js'
import { isUnsureResult } from '../../utils/unsureResult.js'
import { isMacPlatform } from '../../utils/keyboardShortcuts.js'
import { Button } from '@/components/shadcn/button'
import { Input } from '@/components/shadcn/input'
import { Spinner } from '@/components/shadcn/spinner'
import { cn } from '@/lib/utils'
import { useDialog } from '../ui/Dialog.jsx'
import { ImagePrepError, prepareImage } from '../techerror/imagePrep.js'
import { ImageLightbox } from '../techerror/ImageLightbox.jsx'
import { isFileDrag } from '../techerror/capture/useFileDropGuard.js'
import { MAIN_ACTION_GRID, SLOT_ACTION_CLASS, SLOT_ACTIONS_WRAP, useSlotCapture } from '../techerror/capture/SlotCapture.jsx'
import { codeOf } from './reminderModel.js'

/**
 * Hatırlatma GÖRSELLERİ (2026-12-11) — kayıtlı bir hatırlatmanın görselleri (küçük resim → büyük görünüm) ve ekleme / silme.
 * Nöbet rutini sorun görsellerinin AYNI deseni: Görsel yükle · Ekrandan al · Panodan yapıştır (eşit üç düğme, aynı sırada,
 * `techerror/capture/SlotCapture`), alan odaklıyken Ctrl/⌘+V, sürükle-bırak. Görsel tarayıcıda hazırlanır
 * (`techerror/imagePrep.js` — PNG / JPEG, sunucu sınırına indirir; dosya tarayıcıdan çıkmadan). Sunucu: PNG / JPEG, ≤ 5 MB,
 * hatırlatma başına `max_images`. Yeni (kaydedilmemiş) hatırlatmaya görsel eklenmez — önce kaydedilir.
 */

export const IMAGE_ACCEPT = 'image/png,image/jpeg,image/webp,image/gif,image/bmp,image/avif'
export const REMINDER_CAPTURE_ID = 'hatirlatma'
const BYTE_PARAMS = new Set(['te.img.errTooBig', 'te.img.errStillLarge'])

export const REMINDER_CAPTURE_SLOTS = Object.freeze({
  paste: 'rm-image-paste', snip: 'rm-image-snip', note: 'rm-capture-note', hint: 'rm-image-paste-hint',
})

/** Yapıştırma kısayolu (Ctrl+V / ⌘V). */
export function pasteKey() {
  return isMacPlatform() ? '⌘V' : 'Ctrl+V'
}

function formatBytes(n, lang) {
  const v = Number(n)
  if (!Number.isFinite(v) || v < 0) return '—'
  const fmt = (x) => new Intl.NumberFormat(lang === 'en' ? 'en-GB' : 'tr-TR', { maximumFractionDigits: 1 }).format(x)
  if (v < 1024 * 1024) return `${fmt(Math.max(1, Math.round(v / 1024)))} KB`
  return `${fmt(Math.round((v / 1048576) * 10) / 10)} MB`
}

/** Bir dosyayı yüklemeye hazırlar: `{ ok, file }` ya da `{ ok: false, message }`. Hiçbir zaman atmaz. */
export async function prepareForUpload(file, t, lang) {
  try {
    const r = await prepareImage(file)
    return { ok: true, file: r.file }
  } catch (e) {
    if (e instanceof ImagePrepError) {
      const params = BYTE_PARAMS.has(e.key) ? (e.params || []).map((n) => formatBytes(n, lang)) : (e.params || [])
      return { ok: false, message: t(e.key, ...params) }
    }
    return { ok: false, message: t('te.img.errBrowser') }
  }
}

const IMAGE_CODES = { REMINDER_IMAGE_LIMIT: 'rm.img.errLimit', REMINDER_IMAGE_TOTAL_LIMIT: 'rm.img.errTotal', RATE_LIMITED: 'rm.img.errRate' }

/** Yükleme reddi metni: sınır kodu → kendi metni; belirsiz sonuç → "sonuç bilinmiyor"; sunucu metni; yedek. */
export function uploadFailureText(res, t, max) {
  const code = codeOf(res)
  if (IMAGE_CODES[code]) return t(IMAGE_CODES[code], max)
  if (isUnsureResult(res)) return t('rm.img.unsure')
  if (typeof res?.error === 'string' && res.error.trim()) return res.error
  return t('te.img.uploadError')
}

/** Geçici ret mi (aynı dosyayla yeniden denemek anlamlı)? Sınır / doğrulama reddi aynı sonucu verir. */
export function uploadRetryable(res) {
  const code = codeOf(res)
  if (code === 'REMINDER_IMAGE_LIMIT' || code === 'REMINDER_IMAGE_TOTAL_LIMIT' || code === 'NOT_FOUND') return false
  const status = Number(errorInfoOf(res)?.status ?? res?.status)
  return isUnsureResult(res) || code === 'RATE_LIMITED' || (Number.isFinite(status) && status >= 500)
}

/** Sunucunun sakladığı dosya adı (`ReminderService.cleanFileName` kuralı): tek satır, yolsuz, ≤ 200; boş → null. */
export function storedImageName(raw) {
  if (raw == null) return null
  let s = String(raw).replace(/[\r\n\t]/g, ' ').trim()
  const slash = Math.max(s.lastIndexOf('/'), s.lastIndexOf('\\'))
  if (slash >= 0) s = s.slice(slash + 1)
  return s ? s.slice(0, 200) : null
}

/**
 * Sonucu bilinmeyen yüklemenin görseli sunucuda kaydolmuş mu? `server` = yeniden okunan görsel listesi, `known` = yükleme
 * BAŞLARKEN bilinen görsel kimlikleri, `file` = gönderilen (hazırlanmış) dosya. Yeni (bilinmeyen) bir görsel aynı dosya adı
 * ve boyutu taşıyorsa o yüklemenin kendisidir (tech-error `isOwnUpload` deseni). Bulunamazsa null.
 */
export function findOwnUpload(server, known, file) {
  if (!Array.isArray(server) || !file) return null
  const name = storedImageName(file.name)
  const size = Number(file.size)
  const seen = new Set((Array.isArray(known) ? known : []).map((x) => String(x)))
  return server.find((img) => img && img.id != null && !seen.has(String(img.id))
    && (img.file_name ?? null) === name && Number(img.size_bytes) === size) || null
}

function reminderCaptureTexts(full) {
  return {
    zoneLabel: (t, keys, label) => t('rm.cap.zoneLabel', label, keys.paste),
    pasteBusy: (t) => (full() ? t('rm.img.full') : t('rm.cap.pasteBusy')),
    clipEmpty: (t, keys) => t('or.prob.clipEmpty', keys.paste),
    clipDenied: (t, keys) => t('or.prob.clipDenied', keys.paste),
    clipFailed: (t, keys) => t('or.prob.clipUnreadable', keys.paste),
    snipUnsupported: (t, keys) => t('rm.cap.snipUnsupported', keys.snip, keys.paste),
    pasteInline: (t, keys) => t('or.cap.pasteInline', keys.paste),
  }
}

export const reminderImageSrc = (imageId) => api.reminders.imageUrl(imageId)

/**
 * Props: `{ reminder, editable, maxImages, onChange(images) }` — `onChange` eklenen / silinen görselle güncel listeyi verir.
 */
export default function ReminderImages({ reminder, editable = false, maxImages = 8, onChange = () => {} }) {
  const t = useT()
  const { lang } = useLanguage()
  const { showConfirm } = useDialog()
  const images = Array.isArray(reminder?.images) ? reminder.images : []
  const room = maxImages - images.length
  const [busy, setBusy] = useState(null)              // null | { phase: 'prep' | 'check' | 'upload', pct }
  const [problemText, setProblemText] = useState(null)
  const [infoText, setInfoText] = useState(null)
  const [kept, setKept] = useState(null)
  const [deletingId, setDeletingId] = useState(null)
  const [drag, setDrag] = useState(false)
  const [zoom, setZoom] = useState({ open: false, image: null, index: 0 })
  const inputRef = useRef(null)
  const busyRef = useRef(false)
  const zoomReturn = useRef(null)
  const alive = useRef(true)
  const imagesRef = useRef(images)
  imagesRef.current = images
  const onChangeRef = useRef(onChange)
  onChangeRef.current = onChange
  const editableRef = useRef(editable)
  editableRef.current = editable
  const label = reminder?.title || t('rm.untitled')

  useEffect(() => {
    alive.current = true
    return () => { alive.current = false }
  }, [])

  const send = useCallback(async (prepared, known = imagesRef.current.map((x) => x.id)) => {
    const id = reminder?.id
    if (id == null) return false
    setBusy({ phase: 'upload', pct: 0 })
    let res
    try {
      res = await api.reminders.uploadImage(id, prepared, {
        onProgress: (e) => {
          if (!alive.current || !e?.total) return
          setBusy({ phase: 'upload', pct: Math.min(100, Math.round((e.loaded / e.total) * 100)) })
        },
      })
    } catch {
      res = { success: false, status: 0, code: 'NETWORK_ERROR' }
    }
    if (res === null || !alive.current) return false
    if (res?.success) {
      const meta = res?.data?.image ?? res?.data
      if (meta && typeof meta === 'object' && meta.id != null && !imagesRef.current.some((x) => x.id === meta.id)) {
        const next = [...imagesRef.current, meta]
        imagesRef.current = next
        onChangeRef.current(next)
      }
      setKept(null)
      return true
    }
    setProblemText(uploadFailureText(res, t, maxImages))
    // Tutulan dosya ilk denemenin bildiği görsel kimlikleriyle saklanır: yeniden denemeden önce sunucu listesi bununla
    // karşılaştırılır (belirsiz yükleme kaydolduysa ikinci kez yüklenmez)
    setKept(uploadRetryable(res) ? { file: prepared, known, unsure: isUnsureResult(res) } : null)
    return false
  }, [reminder?.id, t, maxImages])

  const addFile = useCallback(async (file) => {
    if (!editableRef.current || !file) return
    if (busyRef.current) { setProblemText(t('rm.img.busy')); return }
    if (imagesRef.current.length >= maxImages) { setProblemText(t('rm.img.errLimit', maxImages)); return }
    busyRef.current = true
    setProblemText(null)
    setInfoText(null)
    setKept(null)
    setBusy({ phase: 'prep', pct: 0 })
    try {
      const r = await prepareForUpload(file, t, lang)
      if (!alive.current) return
      if (!r.ok) { setProblemText(r.message); return }
      await send(r.file)
    } finally {
      busyRef.current = false
      if (alive.current) {
        setBusy(null)
        if (inputRef.current) inputRef.current.value = ''
      }
    }
  }, [lang, send, t, maxImages])

  /**
   * "Yeniden dene" (2026-12-24): önceki deneme sonucu bilinmiyorsa (zaman aşımı / ağ / 502–504) önce kayıt YENİDEN OKUNUR —
   * görsel aslında kaydolmuşsa (aynı ad + boyutta yeni görsel) listeye alınır, ikinci kez yüklenmez. Okuma başarısızsa
   * yükleme denenir (sunucu çift görseli reddetmez; kullanıcı fazlasını silebilir).
   */
  async function retryKept() {
    if (!kept || busyRef.current) return
    busyRef.current = true
    setProblemText(null)
    setInfoText(null)
    try {
      if (kept.unsure && reminder?.id != null) {
        setBusy({ phase: 'check', pct: 0 })
        let chk
        try { chk = await api.reminders.get(reminder.id) } catch { chk = null }
        if (!alive.current) return
        const own = chk?.success ? findOwnUpload(chk.data?.images, kept.known, kept.file) : null
        if (own) {
          if (!imagesRef.current.some((x) => x.id === own.id)) {
            const next = [...imagesRef.current, own]
            imagesRef.current = next
            onChangeRef.current(next)
          }
          setKept(null)
          setInfoText(t('rm.img.retryLanded'))
          return
        }
      }
      await send(kept.file, kept.known)
    } finally {
      busyRef.current = false
      if (alive.current) setBusy(null)
    }
  }

  async function removeImage(img, index) {
    if (deletingId != null || reminder?.id == null) return
    const yes = await showConfirm({
      title: t('rm.img.deleteTitle'), message: t('rm.img.deleteBody', index + 1),
      confirmText: t('rm.img.deleteConfirm'), cancelText: t('rm.cancel'), variant: 'danger',
    })
    if (!yes || !alive.current) return
    setDeletingId(img.id)
    setProblemText(null)
    let res
    try {
      res = await api.reminders.deleteImage(reminder.id, img.id)
    } catch {
      res = { success: false, status: 0, code: 'NETWORK_ERROR' }
    } finally {
      if (alive.current) setDeletingId(null)
    }
    if (!alive.current || res === null) return
    if (res?.success || codeOf(res) === 'NOT_FOUND') {
      const next = imagesRef.current.filter((x) => x.id !== img.id)
      imagesRef.current = next
      onChangeRef.current(next)
      return
    }
    setProblemText(isUnsureResult(res) ? t('rm.img.deleteUnsure')
      : (typeof res?.error === 'string' && res.error.trim() ? res.error : t('rm.img.deleteRefused')))
  }

  const fullRef = useRef(false)
  fullRef.current = room <= 0
  const [texts] = useState(() => reminderCaptureTexts(() => fullRef.current))
  const cap = useSlotCapture({
    slotId: REMINDER_CAPTURE_ID, label, busy: !!busy, readOnly: !editable, inPanel: false, onFile: addFile,
    slotNames: REMINDER_CAPTURE_SLOTS, texts,
  })

  if (!reminder || (!images.length && !editable)) return null
  const imgLabel = (i) => t('rm.img.label', i + 1)
  const mainCount = 1 + (cap.snipButton ? 1 : 0) + (cap.pasteButton ? 1 : 0)

  return (
    <>
      <div data-slot="rm-images" data-count={images.length} {...cap.zoneProps}
        className={cn('flex min-w-0 flex-col gap-2 rounded-md', cap.zoneClassName, drag && 'ring-2 ring-primary/40')}
        aria-busy={busy ? 'true' : undefined}
        onDragOver={editable ? (e) => { if (isFileDrag(e)) { e.preventDefault(); setDrag(true) } } : undefined}
        onDragLeave={editable ? () => setDrag(false) : undefined}
        onDrop={editable ? (e) => {
          if (!isFileDrag(e)) return
          e.preventDefault()
          setDrag(false)
          const f = e.dataTransfer?.files?.[0]
          if (f) addFile(f)
        } : undefined}>
        {images.length > 0 && (
          <ul className="grid grid-cols-[repeat(auto-fill,minmax(5.5rem,1fr))] gap-2" data-slot="rm-image-list">
            {images.map((img, i) => (
              <li key={img.id} className="relative min-w-0" data-slot="rm-image" data-image-id={img.id}>
                <Button type="button" variant="ghost" aria-label={t('rm.img.zoom', i + 1)}
                  className="block h-auto w-full overflow-hidden rounded-md border bg-muted/30 p-0 hover:bg-muted/50"
                  onClick={(e) => { zoomReturn.current = e.currentTarget; setZoom({ open: true, image: img, index: i }) }}>
                  <img src={reminderImageSrc(img.id)} alt={imgLabel(i)} loading="lazy" decoding="async"
                    width={img.width || undefined} height={img.height || undefined}
                    className="block aspect-[4/3] h-auto w-full object-cover" />
                </Button>
                {editable && (
                  <Button type="button" variant="outline" size="icon" aria-label={t('rm.img.delete', i + 1)}
                    data-slot="rm-image-delete" disabled={deletingId != null}
                    onClick={() => removeImage(img, i)}
                    className="absolute top-1 right-1 size-7 rounded-full bg-background/90 shadow-sm pointer-coarse:after:absolute pointer-coarse:after:-inset-[7px] pointer-coarse:after:content-['']">
                    {deletingId === img.id ? <Spinner className="size-3.5" /> : <X aria-hidden="true" />}
                  </Button>
                )}
              </li>
            ))}
          </ul>
        )}
        {editable && room > 0 && (
          <div className="flex min-w-0 flex-col gap-1.5">
            <div className={SLOT_ACTIONS_WRAP} data-slot="rm-image-actions" data-count={mainCount}>
              <Input ref={inputRef} type="file" accept={IMAGE_ACCEPT} hidden tabIndex={-1} aria-hidden="true"
                data-slot="rm-image-input"
                onChange={(e) => { const f = e.target.files?.[0]; if (f) addFile(f) }} />
              <div className={cn('grid gap-2', MAIN_ACTION_GRID[mainCount])} data-slot="rm-image-main-actions">
                <Button type="button" size="sm" variant={images.length ? 'outline' : 'default'} disabled={!!busy}
                  className={SLOT_ACTION_CLASS} data-slot="rm-image-add" onClick={() => inputRef.current?.click()}>
                  {busy ? <RefreshCw aria-hidden="true" className="animate-spin motion-reduce:animate-none" /> : <Upload aria-hidden="true" />}
                  {busy ? (busy.phase === 'prep' ? t('rm.img.preparing') : busy.phase === 'check' ? t('rm.img.checking') : t('rm.img.uploadingPct', busy.pct)) : t('rm.img.add')}
                </Button>
                {cap.snipButton}
                {cap.pasteButton}
              </div>
            </div>
            <span className="text-xs text-muted-foreground [overflow-wrap:anywhere]" data-slot="rm-image-hint">
              {t('rm.img.hint', pasteKey(), room)}
            </span>
          </div>
        )}
        {editable && room <= 0 && (
          <p className="text-xs text-muted-foreground" data-slot="rm-image-full">{t('rm.img.full')}</p>
        )}
        {cap.notes}
        {infoText && !problemText && (
          <p className="text-sm text-muted-foreground [overflow-wrap:anywhere]" role="status" data-slot="rm-image-info">{infoText}</p>
        )}
        {problemText && (
          <div className="flex min-w-0 flex-col gap-2" data-slot="rm-image-problem">
            <p className="text-sm text-destructive [overflow-wrap:anywhere]" role="alert">{problemText}</p>
            {kept && !busy && (
              <div className="flex flex-wrap items-center gap-2">
                <Button type="button" size="sm" variant="outline" className="pointer-coarse:min-h-10" onClick={retryKept}
                  data-slot="rm-image-retry">
                  <RefreshCw aria-hidden="true" />{t('rm.img.retry')}
                </Button>
                <Button type="button" size="sm" variant="ghost" className="pointer-coarse:min-h-10"
                  onClick={() => { setKept(null); setProblemText(null) }} data-slot="rm-image-drop">
                  {t('rm.img.drop')}
                </Button>
              </div>
            )}
          </div>
        )}
      </div>
      {cap.dialog}
      {zoom.image && (
        <ImageLightbox open={zoom.open} onOpenChange={(o) => setZoom((z) => ({ ...z, open: o }))} returnFocusRef={zoomReturn}
          src={reminderImageSrc(zoom.image.id)} label={imgLabel(zoom.index)}
          width={zoom.image.width} height={zoom.image.height} />
      )}
    </>
  )
}
