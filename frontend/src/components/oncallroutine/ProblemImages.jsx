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
import { useToast } from '../ui/Toast.jsx'
import { ImagePrepError, prepareImage } from '../techerror/imagePrep.js'
import { ImageLightbox } from '../techerror/ImageLightbox.jsx'
import { UNDO_MS, registerUndo, snapshotImage } from '../techerror/imageUndo.js'
import { imageFromDataTransfer } from '../techerror/capture/captureModel.js'
import { ClipboardImageError, renameClipboardFile } from '../techerror/capture/clipboardImage.js'
import { isFileDrag } from '../techerror/capture/useFileDropGuard.js'
import { MAIN_ACTION_GRID, SLOT_ACTION_CLASS, SLOT_ACTIONS_WRAP, useSlotCapture } from '../techerror/capture/SlotCapture.jsx'
import { MAX_IMAGES_PER_PROBLEM, codeOf, errorKey } from './routineModel.js'
import { useRoutineFillZone } from './RoutineImageFill.jsx'

/**
 * Nöbet rutini SORUN GÖRSELLERİ (2026-11-26) — kayıtlı bir sorunun görselleri (küçük resim ızgarası → büyük görünüm) ve
 * görsel ekleme / silme. Ayrıca sorun yazma kutusunun (ProblemComposer) da kullandığı ortak yardımcılar burada:
 * görsel hazırlama (`techerror/imagePrep.js` — PNG / JPEG'e çevirir, sunucu sınırına indirir; dosya tarayıcıdan çıkmadan),
 * yapıştırılan içerikten görsel alma, yükleme hatası metni. Sunucu: PNG / JPEG, ≤ 5 MB, sorun başına en çok 4 görsel.
 *
 * <p>2026-12-03 (kullanıcı isteği: "Teknik Hata Raporları görsele nasıl yaklaşıyorsa nöbet rutinleri de benzer"): görsel alanı
 * kanal raporu yuvasının AYNI üç eşit düğmesini aynı sırada çizer — Görsel yükle · Ekrandan al · Panodan yapıştır
 * (`techerror/capture/SlotCapture` — aynı sınıflar, aynı ızgara, aynı ekran paylaşımı oturumu ve kırpma penceresi). Alan
 * odaklanabilir (Ctrl/⌘+V), silinen görsel ~10 sn "Geri al" ile aynı baytlarla geri yüklenir, "Sıralı doldur" açıkken
 * pencere düzeyindeki yapıştırma bu alana gelebilir. Hepsi aynı yükleme yolundan (`uploadProblemImage`) geçer.
 */

/** Tarayıcının açıp PNG / JPEG'e çevirebildiği türler (imagePrep çevirir). */
export const IMAGE_ACCEPT = 'image/png,image/jpeg,image/webp,image/gif,image/bmp,image/avif'
/** Pano / sürükle-bırak / ekran görüntüsü ile gelen görselin dosya adı öneki (`sorun-pano-<zaman>.png`, `sorun-ekran-…`). */
export const PROBLEM_CAPTURE_ID = 'sorun'
const BYTE_PARAMS = new Set(['te.img.errTooBig', 'te.img.errStillLarge'])
/** Alan adındaki not kesiti (iki genel sorunun alanı ekran okuyucuda / bildirimde karışmasın). */
const LABEL_SNIPPET = 48

/** Bayt → "182 KB" / "1,4 MB" (dilin ondalık ayırıcısıyla). */
export function formatBytes(n, lang = 'tr') {
  const v = Number(n)
  if (!Number.isFinite(v) || v < 0) return '—'
  const fmt = (x) => new Intl.NumberFormat(lang === 'en' ? 'en-GB' : 'tr-TR', { maximumFractionDigits: 1 }).format(x)
  if (v < 1024 * 1024) return `${fmt(Math.max(1, Math.round(v / 1024)))} KB`
  return `${fmt(Math.round((v / 1048576) * 10) / 10)} MB`
}

/** Yapıştırma kısayolu (Ctrl+V / ⌘V). */
export function pasteKey() {
  return isMacPlatform() ? '⌘V' : 'Ctrl+V'
}

/**
 * Sorunun kısa adı (görsel alanı, geri alma bildirimi, Sıralı doldur hedefi): görevin adı ya da "Genel sorun", ardından
 * notun ilk satırından kısa bir kesit — iki genel sorun birbirine karışmasın.
 */
export function problemShortLabel(problem, t) {
  const head = String(problem?.task_title || '').trim() || t('or.prob.generalLabel')
  const first = String(problem?.note ?? '').split('\n').map((s) => s.trim()).find(Boolean) || ''
  if (!first) return head
  const cut = first.length > LABEL_SNIPPET ? `${first.slice(0, LABEL_SNIPPET).trimEnd()}…` : first
  return `${head} — ${cut}`
}

/**
 * Bir dosyayı yüklemeye hazırlar. `{ ok: true, file, info }` ya da `{ ok: false, message }` — ileti kullanıcıya hazır
 * (dosyanın türünü / ölçüsünü ve ne yapılacağını söyler). Hiçbir zaman atmaz.
 */
export async function prepareForUpload(file, t, lang) {
  try {
    const r = await prepareImage(file)
    return { ok: true, file: r.file, info: r.info }
  } catch (e) {
    if (e instanceof ImagePrepError) {
      const params = BYTE_PARAMS.has(e.key) ? (e.params || []).map((n) => formatBytes(n, lang)) : (e.params || [])
      return { ok: false, message: t(e.key, ...params) }
    }
    return { ok: false, message: t('te.img.errBrowser') }
  }
}

/**
 * Yapıştırılan içerikten yüklenecek dosya: görsel (okunur adla) ya da yalnız dosya (PDF… — hazırlama türünü söyleyen
 * metni yazar). Metin yapıştırması (ya da metin + görsel olmayan dosya) `null` — tarayıcının kendi yapıştırması sürer.
 */
export function fileFromPaste(clipboardData) {
  const { file, image } = imageFromDataTransfer(clipboardData)
  if (!file) return null
  if (image) return renameClipboardFile(file, PROBLEM_CAPTURE_ID)
  const types = Array.from(clipboardData?.types || []).map(String)
  return types.some((x) => x.startsWith('text/')) ? null : file
}

/** Sunucunun hata metni; yoksa kodun çevirisi; o da yoksa yedek anahtar. */
export function serverText(res, t, fallbackKey) {
  if (typeof res?.error === 'string' && res.error.trim()) return res.error
  const key = errorKey(codeOf(res))
  return key ? t(key) : t(fallbackKey)
}

/** Görsel yükleme reddinin kullanıcı metni. */
export function uploadFailureText(res, t) {
  if (codeOf(res) !== 'PROBLEM_IMAGE_LIMIT' && isUnsureResult(res)) return t('or.prob.imgUnsure')
  return serverText(res, t, 'te.img.uploadError')
}

/** Aynı dosyayla yeniden denemek anlamlı mı (geçici ret)? Sınır / doğrulama reddi aynı sonucu verir. */
export function uploadRetryable(res) {
  const code = codeOf(res)
  if (code === 'PROBLEM_IMAGE_LIMIT' || code === 'PROBLEM_NOT_FOUND') return false
  const status = Number(errorInfoOf(res)?.status ?? res?.status)
  return isUnsureResult(res) || code === 'RATE_LIMITED' || (Number.isFinite(status) && status >= 500)
}

/** Panodan görsel okuma hatasının metni (izin yok / panoda görsel yok / desteklenmiyor). */
export function clipboardProblemText(e, t) {
  const kind = e instanceof ClipboardImageError ? e.kind : 'failed'
  if (kind === 'empty') return t('or.prob.clipEmpty', pasteKey())
  if (kind === 'denied') return t('or.prob.clipDenied', pasteKey())
  return t('or.prob.clipUnreadable', pasteKey())
}

/** Yükleme yanıtından görsel künyesi (`{id, width, height, size_bytes, content_type}`) — yoksa null. */
export function imageMetaOf(res) {
  const d = res?.data?.image ?? res?.data
  return d && typeof d === 'object' && d.id != null ? d : null
}

/** Kayıtlı bir sorunun görsel adresi (oturum çerezi ile aynı köken). */
export function problemImageSrc(problemId, imageId) {
  return api.oncallRoutines.problemImageUrl(problemId, imageId)
}

/** Listeye görsel künyesi ekler; aynı kimlik zaten varsa (eşitleme okuması önce getirdi) liste aynen döner. */
export function withImage(images, meta) {
  const list = Array.isArray(images) ? images : []
  if (!meta || list.some((x) => x?.id === meta.id)) return list
  return [...list, meta]
}

/**
 * Sorun görsel alanının (kayıtlı sorun ve yazma kutusu) "yuva" demeyen metinleri — kanal raporu yuvasının metinleri yerine
 * (`useSlotCapture` `texts`). Her biri `(t, kısayollar, etiket)`.
 */
export function problemCaptureTexts(full = () => false) {
  return {
    zoneLabel: (t, keys, label) => t('or.cap.zoneLabel', label, keys.paste),
    pasteBusy: (t) => (full() ? t('or.prob.imgLimit', MAX_IMAGES_PER_PROBLEM) : t('or.cap.pasteBusy')),
    clipEmpty: (t, keys) => t('or.prob.clipEmpty', keys.paste),
    clipDenied: (t, keys) => t('or.prob.clipDenied', keys.paste),
    clipFailed: (t, keys) => t('or.prob.clipUnreadable', keys.paste),
    snipUnsupported: (t, keys) => t('or.cap.snipUnsupported', keys.snip, keys.paste),
    pasteInline: (t, keys) => t('or.cap.pasteInline', keys.paste),
  }
}

/** Sorun görsel alanının `data-slot` adları (testler / e2e bu adlarla bulur). */
export const PROBLEM_CAPTURE_SLOTS = Object.freeze({
  paste: 'or-problem-image-paste', snip: 'or-problem-image-snip', note: 'or-problem-capture-note', hint: 'or-problem-image-paste-hint',
})

/**
 * Kayıtlı sorunun görselleri. Props: `{ problem, canWork, onChange, inPanel }` — `onChange(problem)` görsel eklenince /
 * silinince güncellenmiş sorunla çağrılır. `canWork` yoksa yalnız görüntüleme (küçük resim → büyük görünüm).
 * Ekleme: Görsel yükle (dosya seçici) · Ekrandan al (masaüstü, destekleyen tarayıcı) · Panodan yapıştır (destekleyen
 * tarayıcı); bu alandayken Ctrl/⌘+V; sürükle-bırak. Bir anda tek yükleme; geçici retlerde hazırlanmış görsel bekletilir
 * ("Yeniden dene"). Silinen görsel ~10 sn "Geri al" ile geri yüklenir (≤ 5 MB ve okunabildiyse).
 */
export default function ProblemImages({ problem, canWork = false, onChange = () => {}, inPanel = false }) {
  const t = useT()
  const { lang } = useLanguage()
  const toast = useToast()
  const { showConfirm } = useDialog()
  const images = Array.isArray(problem?.images) ? problem.images : []
  const editable = !!canWork && problem?.can_edit !== false
  const room = MAX_IMAGES_PER_PROBLEM - images.length
  const [busy, setBusy] = useState(null)              // null | { phase: 'prep' | 'upload', pct }
  const [problemText, setProblemText] = useState(null)
  const [kept, setKept] = useState(null)              // geçici retten sonra bekletilen hazır dosya
  const [deletingId, setDeletingId] = useState(null)
  const [drag, setDrag] = useState(false)
  // Büyük görünüm: kapanırken pencere kapanış animasyonunu oynatsın ve odak tıklanan küçük resme dönsün diye görsel kalır
  const [zoom, setZoom] = useState({ open: false, image: null, index: 0 })
  const inputRef = useRef(null)
  const busyRef = useRef(false)
  const zoomReturn = useRef(null)
  const alive = useRef(true)
  // Son sorun (yükleme bitince eklenecek liste güncel olsun — yükleme sürerken başka değişiklik gelebilir)
  const problemRef = useRef(problem)
  problemRef.current = problem
  const onChangeRef = useRef(onChange)
  onChangeRef.current = onChange
  const editableRef = useRef(editable)
  editableRef.current = editable
  const keptRef = useRef(kept)
  keptRef.current = kept
  const label = problem ? problemShortLabel(problem, t) : ''
  const labelRef = useRef(label)
  labelRef.current = label
  const toastRef = useRef(toast)
  toastRef.current = toast

  useEffect(() => {
    alive.current = true
    return () => { alive.current = false }
  }, [])

  const imagesNow = () => (Array.isArray(problemRef.current?.images) ? problemRef.current.images : [])
  // Kayıt işleyicisi sonradan tanımlanan yükleme yolunu / alan öğesini bu ref'lerden okur (çağrı her zaman çizimden sonra)
  const addFileRef = useRef(null)
  const capRef = useRef(null)

  // "Sıralı doldur" kaydı (sağlayıcı yoksa etkisiz): pencere düzeyindeki yapıştırma bu alana yükleyebilir
  const zoneKey = problem?.id != null ? `problem:${problem.id}` : null
  const fill = useRoutineFillZone(zoneKey, {
    kind: 'problem',
    label: () => labelRef.current,
    room: () => MAX_IMAGES_PER_PROBLEM - imagesNow().length,
    isBusy: () => busyRef.current,
    isReadOnly: () => !editableRef.current,
    hasKept: () => !!keptRef.current,
    upload: (file) => addFileRef.current(file),
    focus: () => {
      const z = capRef.current?.zoneRef?.current
      if (!z) return false
      try { z.focus() } catch { return false }
      return document.activeElement === z
    },
    ownsFocus: (el) => {
      const z = capRef.current?.zoneRef?.current
      const card = z?.closest?.('[data-slot="or-problem"],[data-slot="or-panel-problem"]') || z
      return !!card?.contains?.(el)
    },
  }, `${images.length}:${editable ? 1 : 0}`)
  const fillUploaded = fill.uploaded

  /** Hazırlanmış dosyayı gönderir: `{ status: 'done' | 'failed' }`. */
  const send = useCallback(async (prepared) => {
    const p = problemRef.current
    if (!p?.id) return { status: 'skipped', reason: 'gone' }
    setBusy({ phase: 'upload', pct: 0 })
    let res
    try {
      res = await api.oncallRoutines.uploadProblemImage(p.id, prepared, {
        onProgress: (e) => {
          if (!alive.current || !e?.total) return
          setBusy({ phase: 'upload', pct: Math.min(100, Math.round((e.loaded / e.total) * 100)) })
        },
      })
    } catch {
      res = { success: false, status: 0, code: 'NETWORK_ERROR' }
    }
    if (res === null) return { status: 'failed' }                       // oturum bitti (401 yolu uygulamada)
    // Alan söküldü (sorun çözüldü / listeden düştü, kart kapandı): geç yanıt üst bileşeni GÜNCELLEMEZ — elindeki sorun eski
    // olabilir (çözülmüş sorunu açık listeye geri koyardı); görsel sunucuda kayıtlı, sonraki okuma getirir
    if (!alive.current) return { status: res?.success ? 'done' : 'failed' }
    if (res?.success) {
      const meta = imageMetaOf(res)
      if (meta) {
        const cur = problemRef.current || p
        const next = { ...cur, images: withImage(cur.images, meta) }
        // Üst bileşen yeniden çizmeden önce de güncel liste okunsun (kalan yer — "Sıralı doldur" iletisi, art arda yükleme)
        problemRef.current = next
        onChangeRef.current(next)
      }
      if (alive.current) setKept(null)
      return { status: 'done' }
    }
    if (!alive.current) return { status: 'failed' }
    setProblemText(uploadFailureText(res, t))
    setKept(uploadRetryable(res) ? prepared : null)
    return { status: 'failed', reason: codeOf(res) === 'PROBLEM_IMAGE_LIMIT' ? 'full' : undefined }
  }, [t])

  /** Yükleme (dosya seçici, yapıştırma, ekran görüntüsü, sürükle-bırak, Sıralı doldur, geri alma): tek yol. */
  const addFile = useCallback(async (file) => {
    if (!editableRef.current || !file) return { status: 'skipped', reason: 'readOnly' }
    if (busyRef.current) { setProblemText(t('or.prob.imgBusy')); return { status: 'skipped', reason: 'busy' } }
    if (imagesNow().length >= MAX_IMAGES_PER_PROBLEM) {
      setProblemText(t('or.prob.imgLimit', MAX_IMAGES_PER_PROBLEM))
      return { status: 'skipped', reason: 'full' }
    }
    busyRef.current = true
    setProblemText(null)
    setKept(null)
    setBusy({ phase: 'prep', pct: 0 })
    let result = { status: 'failed' }
    try {
      const r = await prepareForUpload(file, t, lang)
      if (!alive.current) return { status: 'failed' }
      if (!r.ok) { setProblemText(r.message); return { status: 'failed' } }
      result = await send(r.file)
    } finally {
      busyRef.current = false
      if (alive.current) {
        setBusy(null)
        if (inputRef.current) inputRef.current.value = ''
      }
    }
    if (result.status === 'done') fillUploaded()
    return result
  }, [lang, send, t, fillUploaded]) // eslint-disable-line react-hooks/exhaustive-deps
  addFileRef.current = addFile

  async function retryKept() {
    if (!kept || busyRef.current) return
    busyRef.current = true
    setProblemText(null)
    let result = null
    try {
      result = await send(kept)
    } finally {
      busyRef.current = false
      if (alive.current) setBusy(null)
    }
    if (result?.status === 'done') fillUploaded()
  }

  // ── Geri al (silinen görsel): görsel başına en çok bir bildirim; kapanınca / alan sökülünce / çıkışta baytlar bırakılır ──
  const undos = useRef(new Map())                     // görsel kimliği → { id, file, unregister }
  const dropUndo = useCallback((imageId) => {
    const keys = imageId === undefined ? [...undos.current.keys()] : [imageId]
    for (const k of keys) {
      const u = undos.current.get(k)
      if (!u) continue
      undos.current.delete(k)
      u.file = null
      u.unregister?.()
      const tt = toastRef.current
      if (u.id != null && typeof tt?.dismiss === 'function') tt.dismiss(u.id)
    }
  }, [])
  useEffect(() => () => dropUndo(), [dropUndo])
  // Alan salt okunur olunca (rutin silindi, yetki kalktı) açık "Geri al" kapanır: salt okunur soruna görsel geri yüklenmez
  useEffect(() => { if (!editable) dropUndo() }, [editable, dropUndo])

  // Geri alma için görsel okumaları: alan sökülünce kesilir; okuma hiç atmaz (kesilince null)
  const snapAborts = useRef(new Set())
  const startSnapshot = useCallback((img) => {
    const p = problemRef.current
    if (!p?.id) return Promise.resolve(null)
    const ctl = new AbortController()
    snapAborts.current.add(ctl)
    return snapshotImage(img, problemImageSrc(p.id, img.id), { signal: ctl.signal })
      .finally(() => { snapAborts.current.delete(ctl) })
  }, [])
  useEffect(() => () => {
    for (const ctl of [...snapAborts.current]) ctl.abort()
    snapAborts.current.clear()
  }, [])

  function offerUndo(imageId, file, waiting = false) {
    if (!file || !editableRef.current || !alive.current || typeof toast.action !== 'function') return
    dropUndo(imageId)
    const entry = { id: null, file, unregister: null }
    const msg = waiting ? t('or.imgUndo.busy', labelRef.current) : t('or.imgUndo.removed', labelRef.current)
    const id = toast.action(msg, {
      label: t('te.undo.action'), duration: UNDO_MS,
      onAction: () => { undoImage(imageId, entry) },
      onClose: () => {
        entry.file = null                 // baytlar bırakılır
        entry.unregister?.()
        if (undos.current.get(imageId) === entry) undos.current.delete(imageId)
      },
    })
    entry.id = id
    entry.unregister = registerUndo(() => { if (typeof toast.dismiss === 'function') toast.dismiss(id) })
    undos.current.set(imageId, entry)
  }

  /** "Geri al": eski baytlar NORMAL yükleme yolundan geri yüklenir (hazırlama, doğrulama, sınır, eşitleme). */
  async function undoImage(imageId, entry) {
    const file = entry?.file
    if (!file || !alive.current || !editableRef.current) return
    // Bu alanda başka bir yükleme sürüyor: bildirim kapanır ama geri alma KAYBOLMAZ — aynı baytlarla yeniden sunulur
    if (busyRef.current) { offerUndo(imageId, file, true); return }
    await addFile(file)
  }

  async function removeImage(img, index) {
    if (deletingId != null || !problem?.id) return
    const yes = await showConfirm({
      title: t('or.prob.imgDeleteTitle'), message: t('or.prob.imgDeleteBody', index + 1),
      confirmText: t('or.prob.imgDeleteConfirm'), cancelText: t('or.prob.cancel'), variant: 'danger',
    })
    if (!yes || !alive.current) return
    setDeletingId(img.id)
    setProblemText(null)
    let res
    let file = null
    try {
      // Geri alma için baytlar onaydan SONRA, silmeden ÖNCE okunur (Vazgeç'te istek gitmez; alan sökülünce kesilir). Süre
      // sınırlı; görsel ETag + özel önbellekle çoğunlukla tarayıcıdan anında gelir. Okunamazsa / büyükse geri alma yok,
      // silme yine olur
      file = await startSnapshot(img)
      if (!alive.current) return
      res = await api.oncallRoutines.deleteProblemImage(problem.id, img.id)
    } catch {
      res = { success: false, status: 0, code: 'NETWORK_ERROR' }
    } finally {
      if (alive.current) setDeletingId(null)
    }
    if (!alive.current) return
    if (res === null) return
    // Silindi ya da zaten yoktu (404): listeden düşer — geri alma yalnız GERÇEKTEN silinen görsel için
    if (res?.success || codeOf(res) === 'IMAGE_NOT_FOUND') {
      const cur = problemRef.current || problem
      const next = { ...cur, images: (Array.isArray(cur.images) ? cur.images : []).filter((x) => x.id !== img.id) }
      problemRef.current = next
      onChangeRef.current(next)
      if (res?.success && file) offerUndo(img.id, file)
      return
    }
    setProblemText(isUnsureResult(res) ? t('or.prob.imgDeleteUnsure') : serverText(res, t, 'or.prob.imgDeleteRefused'))
  }

  // Yapıştırma (Ctrl/⌘+V, "Panodan yapıştır") ve "Ekrandan al" aynı yükleme yoluna varır (kanal raporu yuvasının kodu)
  const fullRef = useRef(false)
  fullRef.current = room <= 0
  const [texts] = useState(() => problemCaptureTexts(() => fullRef.current))
  const cap = useSlotCapture({
    slotId: PROBLEM_CAPTURE_ID, label, busy: !!busy, readOnly: !editable, inPanel, onFile: addFile,
    slotNames: PROBLEM_CAPTURE_SLOTS, texts,
  })
  capRef.current = cap

  if (!problem || (!images.length && !editable)) return null
  const imgLabel = (i) => t('or.prob.imageLabel', i + 1)
  const mainCount = 1 + (cap.snipButton ? 1 : 0) + (cap.pasteButton ? 1 : 0)

  return (
    <>
      <div data-slot="or-problem-images" data-count={images.length} {...cap.zoneProps}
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
          <ul className="grid grid-cols-[repeat(auto-fill,minmax(5.5rem,1fr))] gap-2" data-slot="or-problem-image-list">
            {images.map((img, i) => (
              <li key={img.id} className="relative min-w-0" data-slot="or-problem-image" data-image-id={img.id}>
                <Button type="button" variant="ghost" aria-label={t('or.prob.imageZoom', i + 1)}
                  className="block h-auto w-full overflow-hidden rounded-md border bg-muted/30 p-0 hover:bg-muted/50"
                  onClick={(e) => { zoomReturn.current = e.currentTarget; setZoom({ open: true, image: img, index: i }) }}>
                  <img src={problemImageSrc(problem.id, img.id)} alt={imgLabel(i)} loading="lazy" decoding="async"
                    width={img.width || undefined} height={img.height || undefined}
                    className="block aspect-[4/3] h-auto w-full object-cover" />
                </Button>
                {/* Dokunmatik vuruş alanı 40 px: ::after kenarlığın İÇİNDEKİ dolgu kutusuna göre konumlanır (28 − 2 + 2 × 7) */}
                {editable && (
                  <Button type="button" variant="outline" size="icon" aria-label={t('or.prob.imgDelete', i + 1)}
                    data-slot="or-problem-image-delete" disabled={deletingId != null}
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
            {/* Kanal raporu yuvasının AYNI üç eşit düğmesi, aynı sırada: Görsel yükle · Ekrandan al · Panodan yapıştır */}
            <div className={SLOT_ACTIONS_WRAP} data-slot="or-problem-image-actions" data-count={mainCount}>
              <Input ref={inputRef} type="file" accept={IMAGE_ACCEPT} hidden tabIndex={-1} aria-hidden="true"
                onChange={(e) => { const f = e.target.files?.[0]; if (f) addFile(f) }} />
              <div className={cn('grid gap-2', MAIN_ACTION_GRID[mainCount])} data-slot="or-problem-image-main-actions">
                <Button type="button" size="sm" variant={images.length ? 'outline' : 'default'} disabled={!!busy}
                  className={SLOT_ACTION_CLASS} data-slot="or-problem-image-add" onClick={() => inputRef.current?.click()}>
                  {busy ? <RefreshCw aria-hidden="true" className="animate-spin motion-reduce:animate-none" /> : <Upload aria-hidden="true" />}
                  {busy ? (busy.phase === 'prep' ? t('or.prob.imgPreparing') : t('or.prob.imgUploadingPct', busy.pct)) : t('or.prob.imgAdd')}
                  <span className="sr-only">{`: ${label}`}</span>
                </Button>
                {cap.snipButton}
                {cap.pasteButton}
              </div>
            </div>
            <span className="text-xs text-muted-foreground [overflow-wrap:anywhere]" data-slot="or-problem-image-hint">
              {t('or.prob.imgHint', pasteKey(), room)}
            </span>
          </div>
        )}
        {cap.notes}
        {problemText && (
          <div className="flex min-w-0 flex-col gap-2" data-slot="or-problem-image-problem">
            <p className="text-sm text-destructive [overflow-wrap:anywhere]" role="alert">{problemText}</p>
            {kept && !busy && (
              <div className="flex flex-wrap items-center gap-2">
                <Button type="button" size="sm" variant="outline" className="pointer-coarse:min-h-10" onClick={retryKept}
                  data-slot="or-problem-image-retry">
                  <RefreshCw aria-hidden="true" />{t('or.prob.imgRetry')}
                </Button>
                <Button type="button" size="sm" variant="ghost" className="pointer-coarse:min-h-10"
                  onClick={() => { setKept(null); setProblemText(null) }} data-slot="or-problem-image-drop">
                  {t('or.prob.imgDrop')}
                </Button>
              </div>
            )}
          </div>
        )}
      </div>
      {cap.dialog}
      {zoom.image && (
        <ImageLightbox open={zoom.open} onOpenChange={(o) => setZoom((z) => ({ ...z, open: o }))} returnFocusRef={zoomReturn}
          src={problemImageSrc(problem.id, zoom.image.id)} label={imgLabel(zoom.index)}
          width={zoom.image.width} height={zoom.image.height} />
      )}
    </>
  )
}
