import { createContext, useCallback, useContext, useEffect, useId, useRef, useState } from 'react'
import ReactMarkdown from 'react-markdown'
import remarkGfm from 'remark-gfm'
import { ImagePlus } from 'lucide-react'
import { api } from '../../api/client'
import { useT, useLanguage } from '../../i18n/index.jsx'
import { useTheme } from '../../i18n/theme.jsx'
import { useToast } from '../ui/Toast.jsx'
import ModalShell from '../ui/ModalShell.jsx'
import Field from '../ui/Field.jsx'
import AlertBanner from '../ui/AlertBanner.jsx'
import { clipboardToMarkdownTable } from '../../utils/pasteTable'
import { downscaleImage } from '../../utils/imageDownscale'
import { formatFileSize } from '../../utils/formatBytes.js'
import { Button } from '@/components/shadcn/button'
import { Input } from '@/components/shadcn/input'
import { Textarea } from '@/components/shadcn/textarea'
import { Label } from '@/components/shadcn/label'
import { RadioGroup, RadioGroupItem } from '@/components/shadcn/radio-group'
import { cn } from '@/lib/utils'
// Editör (~1 MB) ilk düzenlenebilir çizimde yüklenir — haftalık rapor sayfası onu açılışta taşımaz (2026-10-09).
import LazyMdEditor from '../ui/mdEditor/LazyMdEditor.jsx'
import { ImageLightbox } from '../techerror/ImageLightbox.jsx'
import { insertMarkdown } from './weeklyCarry.js'
import {
  DEFAULT_IMAGE_QUALITY, IMAGE_QUALITY, IMAGE_TYPES, MAX_FILES_PER_DROP, imageFilesFrom, installPrintEagerImages, pastedImageName,
} from './weeklyImages.js'

/*
 * Haftalık rapor düzenleyicisinin alan parçaları (2026-09-27, WeeklyReportsPage'ten ayrıldı — davranış aynı):
 * Markdown alanı (Excel yapıştırma → tablo, açıklamalı görsel yükleme, kaynak/önizleme geçişi araç çubuğunda) ve
 * serbest sayı alanı. Yeni: alanın altında karakter sayacı.
 *
 * 2026-11-26 (haftalık rapor paket 2):
 *  - P8 görsel YAPIŞTIR / SÜRÜKLE-BIRAK → aynı açıklama penceresi. Excel tablosu ÖNCE denetlenir (Excel hücre kopyası
 *    panoya bir PNG de koyar — tablo kazanır); düz metin varken panodaki görsel yok sayılır (Word metni görsele dönmez).
 *    Birden çok dosya sırayla, en çok 10 (`MAX_FILES_PER_DROP`); her biri kendi açıklamasıyla.
 *  - P9 "E-posta dostu (varsayılan, ≤ 1000 px / ~70 KB)" / "Okunaklı (≤ 1600 px / ~250 KB)" seçimi — seçim değişince
 *    özgün dosya yeniden küçültülür. Okuma görünümünde görsele basınca büyük açılır (paylaşılan ImageLightbox).
 *  - P7 / P15 `insertRef`: çağıran `insertRef.current(md)` ile imleç konumuna (yoksa sona) Markdown ekler; dönüş
 *    `'caret' | 'end' | false` (nereye eklendiği — çağıran doğru iletiyi seçer).
 *  - P10 `onUploaded(meta)`: yüklenen görselin meta'sı rapor görselleri paneline düşsün.
 *
 * İnceleme düzeltmeleri (2026-11-26, wr-fe-inceleme-bulgulari.md):
 *  - H1: imleç kaydı, yapıştırma ve bırakma YALNIZ bu alanın kendi DOM ağacındaki olayları alır. Görsel açıklama penceresi
 *    portal (DOM'da başka yerde) ama React olayları React ağacında kabarır — açıklamaya yazmak / tıklamak imleci açıklama
 *    alanının konumuna çekiyor, görsel notun başına (açıklama uzunluğu kadar içeri) ekleniyordu; açıklamaya yapıştırılan
 *    Excel tablosu notun ortasına giriyordu.
 *  - M1: dışarıdan ekleme (Sistemden ekle, geçen haftanın notu) ve görsel SEÇİMİ DEĞİŞTİRMEZ — seçimin arkasına eklenir.
 *    Değer dışarıdan değişince (başka rapor, "son hâli yükle", yedekten geri yükleme) eski imleç unutulur.
 */

/** Araç çubuğundaki özel "görsel yükle" komutu ikonu (varsayılan image komutu yalnız şablon metni ekler). */
const IMAGE_UPLOAD_ICON = (
  <svg width="13" height="13" viewBox="0 0 20 20">
    <path fill="currentColor"
      d="M15 9c1.1 0 2-.9 2-2s-.9-2-2-2-2 .9-2 2 .9 2 2 2zm4-7H1c-.55 0-1 .45-1 1v14c0 .55.45 1 1 1h18c.55 0 1-.45 1-1V3c0-.55-.45-1-1-1zm-1 13l-6-5-2 2-4-5-4 8V4h16v11z" />
  </svg>
)

const INDENT_ICON = (
  <svg width="13" height="13" viewBox="0 0 24 24" fill="currentColor">
    <path d="M3 4h18v2H3V4zm8 5h10v2H11V9zm0 5h10v2H11v-2zm-8 5h18v2H3v-2zM3 9l4 3-4 3V9z" />
  </svg>
)

const OUTDENT_ICON = (
  <svg width="13" height="13" viewBox="0 0 24 24" fill="currentColor">
    <path d="M3 4h18v2H3V4zm8 5h10v2H11V9zm0 5h10v2H11v-2zm-8 5h18v2H3v-2zM7 9l-4 3 4 3V9z" />
  </svg>
)

/** Bayt → okunur boyut (≥1MB ise MB, aksi KB). Ortak kaynak utils/formatBytes.formatFileSize (öneri 29); ad korunur. */
export const fmtFileSize = formatFileSize

/** Seçimi tam satırlara genişletip her satıra fn uygular (girinti komutları). */
function transformSelectedLines(state, editorApi, fn) {
  const text = state.text ?? ''
  const start = text.lastIndexOf('\n', Math.max(0, state.selection.start - 1)) + 1
  let end = text.indexOf('\n', state.selection.end)
  if (end === -1) end = text.length
  const next = text.slice(start, end).split('\n').map(fn).join('\n')
  editorApi.setSelectionRange({ start, end })
  editorApi.replaceSelection(next)
  // Blok seçili kalsın — arka arkaya girintileme akıcı olsun
  editorApi.setSelectionRange({ start, end: start + next.length })
}

/**
 * Markdown alanı: geniş tek yazma alanı (sağ üst ikonlarla kaynak/önizleme geçişi), Excel yapıştırma
 * (TSV/HTML→markdown tablo) ve araç çubuğu üzerinden açıklamalı görsel yükleme. highlightEnable kapalı — şeffaf
 * textarea + arkadaki vurgu katmanı kayma/hayalet-metin sorunları üretiyordu.
 */
export function MdField({ value, onChange, editable, reportId, height = 220, label, insertRef, onUploaded }) {
  const t = useT()
  const { lang } = useLanguage()
  const { isDark } = useTheme()
  const toast = useToast()
  const uid = useId()
  const fileRef = useRef(null)
  const caretRef = useRef(null) // kullanıcı textarea'da imleç hareket ettirince dolar; görsel buraya eklenir
  // { original, file, name, originalSize, processedSize, processing } → açıklama modalı (kuyruğun başı)
  const [pendingFile, setPendingFile] = useState(null)
  const [queue, setQueue] = useState([])        // P8: sırada bekleyen özgün dosyalar (baştaki pendingFile'da)
  const [quality, setQuality] = useState(DEFAULT_IMAGE_QUALITY)   // P9: 'mail' | 'legible'
  const [caption, setCaption] = useState('')
  const [uploading, setUploading] = useState(false)
  const [dragOver, setDragOver] = useState(false)
  const procSeq = useRef(0)                     // geç biten küçültme eski dosyanın sonucunu yazmasın
  const valueRef = useRef(value)
  valueRef.current = value
  const chars = String(value ?? '').length
  // H1: bu alanın kök öğesi — olay gerçekten alanın içinden mi (portal'daki açıklama penceresi DEĞİL)?
  const rootRef = useRef(null)
  const ownEvent = (e) => {
    const root = rootRef.current
    const target = e?.target
    return !!root && !!target && typeof target === 'object' && 'nodeType' in target && root.contains(target)
  }
  // M1: bu alanın kendisinin yazdığı son değer — değer başka yerden değişince (rapor değişimi, son hâli yükle, yedekten
  // geri yükleme) kayıtlı imleç başka bir metnin konumudur, unutulur.
  const emittedRef = useRef(String(value ?? ''))
  const emit = (next) => {
    emittedRef.current = String(next ?? '')
    onChange(next)
  }
  useEffect(() => {
    if (String(value ?? '') !== emittedRef.current) {
      caretRef.current = null
      emittedRef.current = String(value ?? '')
    }
  }, [value])
  // Rapor değişti (◀ / ▶, listeden başka rapor — alan aynı örnekle yeniden kullanılır): imleç başka metnin konumu, sırada
  // bekleyen görseller de ÖNCEKİ rapor için seçildi — ikisi de bırakılır (yeni rapora sessizce yüklenmesin)
  const prevRidRef = useRef(reportId)
  useEffect(() => {
    caretRef.current = null
    if (prevRidRef.current === reportId) return
    prevRidRef.current = reportId
    procSeq.current++
    queueRef.current = []
    setQueue([])
    setBatchTotal(0)
    setPendingFile(null)
    setCaption('')
  }, [reportId])
  // Yükleme sürerken alan söküldüyse / rapor değiştiyse geç gelen yanıt başka bir metne yazmasın
  const aliveRef = useRef(true)
  useEffect(() => { aliveRef.current = true; return () => { aliveRef.current = false } }, [])
  const reportIdRef = useRef(reportId)
  reportIdRef.current = reportId

  /** Kayıtlı imleç → ekleme konumu: seçim varsa SONU (seçili metin silinmez), yoksa null (sona). */
  const insertionPoint = () => {
    const c = caretRef.current
    if (!c || !Number.isInteger(c.start)) return null
    const at = Number.isInteger(c.end) && c.end >= c.start ? c.end : c.start
    return { start: at, end: at }
  }

  // P7 / P15: dışarıdan imleç konumuna (yoksa sona) Markdown ekleme — güncel değeri ve onChange'i ref'ten okur.
  // Kararlı işlev etkide bağlanır; söküm yalnız KENDİ işleviyse boşaltır (açık panel değişince yeni alanın bağı kalır).
  // Dönüş: 'caret' (imleç konumuna) | 'end' (sona) | false (eklenecek bir şey yok).
  const insertImpl = useRef(null)
  insertImpl.current = (md) => {
    const r = insertMarkdown(valueRef.current, md, insertionPoint())
    if (r.value === String(valueRef.current ?? '')) return false
    valueRef.current = r.value
    emit(r.value)
    caretRef.current = r.caret
    return r.at === 'caret' ? 'caret' : 'end'
  }
  const stableInsert = useCallback((md) => insertImpl.current?.(md) ?? false, [])
  useEffect(() => {
    if (!insertRef || !editable) return undefined
    insertRef.current = stableInsert
    return () => { if (insertRef.current === stableInsert) insertRef.current = null }
  }, [insertRef, editable, stableInsert])

  // Komut KURUCUSU: kütüphane tembel yüklenir, createMdEditor kurucuyu yüklendikten sonra çağırır (kimlik [t]'ye bağlı).
  const editorCommands = useCallback((mdCommands) => {
    const tt = (key) => ({ 'aria-label': t(key), title: t(key) })
    return [
      // Word "Stiller" benzeri başlık menüsü (H1 rapor içinde fazla büyük)
      mdCommands.group([mdCommands.title2, mdCommands.title3, mdCommands.title4], {
        name: 'title', groupName: 'title', buttonProps: tt('wr.cmdTitle'),
      }),
      mdCommands.divider,
      mdCommands.bold, mdCommands.italic, mdCommands.strikethrough,
      mdCommands.divider,
      mdCommands.link, mdCommands.quote,
      mdCommands.divider,
      { ...mdCommands.unorderedListCommand, buttonProps: tt('wr.cmdUl') },
      { ...mdCommands.orderedListCommand, buttonProps: tt('wr.cmdOl') },
      { ...mdCommands.checkedListCommand, buttonProps: tt('wr.cmdTaskList') },
      {
        name: 'indent',
        keyCommand: 'indent',
        buttonProps: tt('wr.cmdIndent'),
        icon: INDENT_ICON,
        execute: (state, editorApi) => transformSelectedLines(state, editorApi, (l) => '    ' + l),
      },
      {
        name: 'outdent',
        keyCommand: 'outdent',
        buttonProps: tt('wr.cmdOutdent'),
        icon: OUTDENT_ICON,
        execute: (state, editorApi) => transformSelectedLines(state, editorApi, (l) => l.replace(/^ {1,4}/, '')),
      },
      mdCommands.divider,
      { ...mdCommands.table, buttonProps: tt('wr.cmdTable') },
      { ...mdCommands.hr, buttonProps: tt('wr.cmdHr') },
      mdCommands.divider,
      {
        name: 'image-upload',
        keyCommand: 'image-upload',
        buttonProps: { 'aria-label': t('wr.uploadImage'), title: t('wr.uploadImage') },
        icon: IMAGE_UPLOAD_ICON,
        execute: () => fileRef.current?.click(),
      },
    ]
  }, [t])

  // Kullanıcının editördeki imleç konumunu izle — görsel buraya eklenecek. YALNIZ alanın kendi metin kutusu (H1: açıklama
  // penceresindeki metin kutusunun keyup / mouseup olayları da React ağacında buraya kabarıyordu).
  function recordCaret(e) {
    if (!ownEvent(e) || e.target?.tagName !== 'TEXTAREA') return
    caretRef.current = { start: e.target.selectionStart, end: e.target.selectionEnd }
  }

  // P8: sıra (kuyruk) — eşzamanlı okumak için ref'te de tutulur; baştaki dosya `pendingFile`'dadır.
  const queueRef = useRef([])
  const pendingRef = useRef(null)
  pendingRef.current = pendingFile
  const [batchTotal, setBatchTotal] = useState(0)
  const setQ = (next) => { queueRef.current = next; setQueue(next) }

  /** Bir dosyayı seçili kaliteyle küçültüp açıklama penceresine koyar (geç biten eski küçültme yazmaz). */
  async function processFile(original, q) {
    const seq = ++procSeq.current
    setPendingFile({ original, processing: true, name: original.name, originalSize: original.size })
    let processed
    try { processed = await downscaleImage(original, IMAGE_QUALITY[q] || IMAGE_QUALITY[DEFAULT_IMAGE_QUALITY]) } catch { processed = original }
    if (seq !== procSeq.current) return
    const file = processed || original
    setPendingFile({ original, file, name: original.name, originalSize: original.size, processedSize: file.size })
  }

  /** Dosyaları sıraya alır: pencere kapalıysa ilki hemen açılır, açıksa arkaya eklenir (toplam en çok 10). */
  function enqueue(files) {
    if (!files.length) return
    if (pendingRef.current) {
      const room = Math.max(0, MAX_FILES_PER_DROP - (queueRef.current.length + 1))
      const take = files.slice(0, room)
      if (files.length > take.length) toast.info(t('wr.img.tooMany', MAX_FILES_PER_DROP, files.length - take.length))
      if (!take.length) return
      setQ([...queueRef.current, ...take])
      setBatchTotal((n) => n + take.length)
      return
    }
    const [first, ...rest] = files
    setQ(rest)
    setBatchTotal(files.length)
    setCaption('')
    processFile(first, quality)
  }

  /** Sıradakine geç (yükleme bitti ya da "Bunu atla"); sıra boşsa pencere kapanır. */
  function advance() {
    const [next, ...rest] = queueRef.current
    setCaption('')
    if (!next) {
      procSeq.current++
      setPendingFile(null)
      setBatchTotal(0)
      return
    }
    setQ(rest)
    processFile(next, quality)
  }

  /** "Vazgeç": bekleyen dosyaların hepsi bırakılır. */
  function cancelAll() {
    if (uploading) return
    procSeq.current++
    setQ([])
    setBatchTotal(0)
    setPendingFile(null)
    setCaption('')
  }

  /** P9: kalite değişince özgün dosya yeniden küçültülür. */
  function changeQuality(v) {
    if (!IMAGE_QUALITY[v] || v === quality) return
    setQuality(v)
    const cur = pendingRef.current
    if (cur?.original) processFile(cur.original, v)
  }

  const renamed = (files) => files.map((f) => {
    const name = pastedImageName(f)
    return name === f.name ? f : new File([f], name, { type: f.type, lastModified: f.lastModified })
  })

  function handlePasteCapture(e) {
    // H1: açıklama penceresine yapıştırılan tablo / görsel notun alanına girmez (pencere portal, olay React'te kabarır)
    if (!ownEvent(e) || e.target?.tagName !== 'TEXTAREA') return
    const md = clipboardToMarkdownTable(e.clipboardData)
    if (md) {
      e.preventDefault()
      e.stopPropagation()
      const ta = e.target
      const start = ta.selectionStart ?? (value?.length ?? 0)
      const end = ta.selectionEnd ?? start
      emit((value ?? '').slice(0, start) + md + (value ?? '').slice(end))
      toast.success(t('wr.pasteTableDone'))
      return
    }
    // P8: düz metin varsa (Word / web sayfası) editörün kendi yapıştırması — panodaki görsel yok sayılır.
    const plain = e.clipboardData?.getData?.('text/plain') || ''
    if (plain.trim()) return
    const { files, dropped } = imageFilesFrom(e.clipboardData)
    if (!files.length) return
    e.preventDefault()
    e.stopPropagation()
    recordCaret(e)
    if (dropped) toast.info(t('wr.img.tooMany', MAX_FILES_PER_DROP, dropped))
    enqueue(renamed(files))
  }

  const hasFiles = (e) => {
    const types = e.dataTransfer?.types
    if (!types) return false
    for (let i = 0; i < types.length && i < 50; i++) if (types[i] === 'Files') return true
    return false
  }
  function handleDragOver(e) {
    // Metin sürüklemesi editörün kendi işi; açıklama penceresinin (portal) üstü bu alan değil — sayfanın korumasına kalır
    if (!ownEvent(e) || !hasFiles(e)) return
    e.preventDefault()
    if (e.dataTransfer) e.dataTransfer.dropEffect = 'copy'
    if (!dragOver) setDragOver(true)
  }
  function handleDragLeave(e) {
    if (e.currentTarget.contains(e.relatedTarget)) return
    setDragOver(false)
  }
  function handleDrop(e) {
    if (!ownEvent(e) || !hasFiles(e)) return
    e.preventDefault()
    e.stopPropagation()
    setDragOver(false)
    if (e.target?.tagName === 'TEXTAREA') recordCaret(e)
    const { files, dropped } = imageFilesFrom(e.dataTransfer)
    if (!files.length) { toast.info(t('wr.img.dropNoImage')); return }
    if (dropped) toast.info(t('wr.img.tooMany', MAX_FILES_PER_DROP, dropped))
    enqueue(renamed(files))
  }

  // Görsel seçilince HEMEN optimize et (mail için agresif küçültme) — modalda orijinal→optimize boyutu gösterilir.
  // 10'dan fazla dosya seçilirse fazlası alınmaz ve SÖYLENİR (yapıştır / bırak yollarıyla aynı ileti — L3).
  function handleFileChosen(e) {
    const list = e.target.files
    const total = list ? list.length : 0
    const files = []
    for (let i = 0; list && i < total && i < MAX_FILES_PER_DROP; i++) files.push(list[i])
    e.target.value = ''
    if (!files.length) return
    if (total > files.length) toast.info(t('wr.img.tooMany', MAX_FILES_PER_DROP, total - files.length))
    enqueue(files)
  }

  async function doUpload() {
    if (!pendingFile || pendingFile.processing || !pendingFile.file) return
    const rid = reportId
    setUploading(true)
    try {
      const cap = caption.trim()
      const res = await api.weeklyReports.uploadImage(rid, pendingFile.file, cap || null)
      // Yükleme sürerken alan söküldü ya da başka rapor açıldı: görsel YALNIZ yüklendiği raporun paneline düşer,
      // başka raporun metnine yazılmaz (sunucu başka raporun görselini o raporun postasına koymaz)
      if (!aliveRef.current || reportIdRef.current !== rid) return
      if (res?.success) {
        const alt = cap || pendingFile.file.name
        const captionLine = cap ? `\n**${cap}**\n` : '\n'
        const insert = `${captionLine}\n![${alt}](/api/weekly-reports/images/${res.data.id})\n`
        const v = valueRef.current ?? ''
        const c = insertionPoint()     // seçim varsa ARKASINA (seçili metin silinmez — M1)
        let next
        if (c && c.start <= v.length) {
          next = v.slice(0, c.start) + insert + v.slice(c.start) // imleç konumuna
          // Sıradaki görsel bunun ARKASINA gelsin (aynı konuma değil)
          caretRef.current = queueRef.current.length ? { start: c.start + insert.length, end: c.start + insert.length } : null
        } else {
          next = v + insert // imleç belirtilmemiş → sona
          caretRef.current = null
        }
        valueRef.current = next
        emit(next)
        if (res.data && typeof res.data === 'object') {
          onUploaded?.({ caption: cap || null, content_type: pendingFile.file.type, size_bytes: pendingFile.file.size, ...res.data })
        }
        if (pendingFile.processedSize < pendingFile.originalSize) {
          toast.success(t('wr.imageOptimized', fmtFileSize(pendingFile.originalSize), fmtFileSize(pendingFile.processedSize)))
        }
        advance()
      } else {
        toast.error(res?.error || t('wr.uploadFailed'))
      }
    } catch {
      toast.error(t('wr.uploadFailed'))
    } finally {
      setUploading(false)
    }
  }

  if (!editable) {
    return <MarkdownView value={value} className="rounded-md border bg-muted/20 px-3 py-2" />
  }

  const waiting = queue.length
  const position = batchTotal > 1 ? batchTotal - waiting : 0
  return (
    <div ref={rootRef} className="min-w-0" onPasteCapture={handlePasteCapture} onKeyUp={recordCaret} onMouseUp={recordCaret}
      onDragOverCapture={handleDragOver} onDragLeave={handleDragLeave} onDropCapture={handleDrop}>
      <div data-color-mode={isDark ? 'dark' : 'light'} data-slot="wr-md-drop" data-drag={dragOver || undefined}
        className={cn('rounded-md', dragOver && 'outline-2 outline-offset-2 outline-dashed outline-primary')}>
        <LazyMdEditor
          value={value ?? ''}
          onChange={(v) => emit(v ?? '')}
          preview="edit"
          height={height}
          visibleDragbar={true}
          highlightEnable={false}
          commands={editorCommands}
          extraCommands={(mdCommands) => [mdCommands.codeEdit, mdCommands.codePreview,
            mdCommands.divider, mdCommands.fullscreen]}
          textareaProps={label ? { 'aria-label': label } : undefined}
        />
      </div>
      <div className="mt-1 flex flex-wrap items-center justify-between gap-x-3 gap-y-0.5 text-xs text-muted-foreground">
        <span>{t('wr.pasteHint')}</span>
        <span data-slot="wr-char-count" className="tabular-nums">{t('wr.ed.chars', chars.toLocaleString(lang === 'en' ? 'en-GB' : 'tr-TR'))}</span>
      </div>
      {/* Görsel seçici — gizli shadcn Input (dosya); araç çubuğundaki "görsel yükle" komutu açar */}
      <Input ref={fileRef} type="file" multiple accept={IMAGE_TYPES.join(',')}
        className="hidden" tabIndex={-1} aria-hidden="true" onChange={handleFileChosen} />

      {/* Görsel yükleme — ui/ModalShell (shadcn Dialog); yüklenirken kapatılamaz */}
      <ModalShell open={!!pendingFile} onClose={cancelAll} busy={uploading}
        title={t('wr.uploadImage')} icon={ImagePlus} size="sm"
        footer={<>
          <Button variant="secondary" disabled={uploading} onClick={cancelAll}>{t('wr.cancel')}</Button>
          {waiting > 0 && (
            <Button variant="outline" data-slot="wr-img-skip" disabled={uploading} onClick={advance}>{t('wr.img.skip')}</Button>
          )}
          <Button disabled={uploading || !pendingFile || pendingFile.processing} onClick={doUpload}>
            {uploading ? t('wr.uploading') : t('wr.insertImage')}
          </Button>
        </>}>
        {pendingFile && (
          <div className="flex flex-col gap-2.5" data-slot="wr-img-upload" data-quality={quality}>
            {position > 0 && (
              <p data-slot="wr-img-queue" className="text-xs font-semibold text-muted-foreground">{t('wr.img.queuePos', position, batchTotal)}</p>
            )}
            <p className="text-[.8em] text-muted-foreground">{t('wr.imageFormats')}</p>
            <AlertBanner tone="info" className="mb-0 text-[.85em]">{t('wr.imageLimitNote')}</AlertBanner>
            <p className="text-[.85em] [overflow-wrap:anywhere]">
              <strong>{pendingFile.name}</strong>{' · '}
              {pendingFile.processing ? (
                <span className="text-muted-foreground">{t('wr.imageProcessing')}</span>
              ) : (
                <span data-slot="wr-img-size">
                  {t('wr.imageOriginal')}: {fmtFileSize(pendingFile.originalSize)}
                  {pendingFile.processedSize < pendingFile.originalSize && (
                    <> {' → '}<strong className="text-success">
                      {t('wr.imageOptimizedLabel')}: {fmtFileSize(pendingFile.processedSize)}
                    </strong></>
                  )}
                </span>
              )}
            </p>
            {/* P9: küçültme düzeyi — e-posta dostu (varsayılan) / okunaklı */}
            <fieldset className="m-0 flex min-w-0 flex-col gap-1.5 border-0 p-0">
              <legend className="mb-1 text-[.85em] font-semibold">{t('wr.img.quality')}</legend>
              <RadioGroup value={quality} onValueChange={changeQuality} disabled={uploading} data-slot="wr-img-quality"
                className="gap-1.5">
                {Object.keys(IMAGE_QUALITY).map((q) => (
                  <Label key={q} htmlFor={`${uid}-q-${q}`}
                    className="flex min-h-10 cursor-pointer items-start gap-2.5 rounded-md border px-3 py-2 font-normal leading-snug has-[[data-state=checked]]:border-primary">
                    <RadioGroupItem id={`${uid}-q-${q}`} value={q} className="mt-0.5" />
                    <span className="flex min-w-0 flex-col gap-0.5">
                      <span className="text-sm font-medium">{t(`wr.img.quality.${q}`)}</span>
                      <span className="text-xs text-muted-foreground">{t(`wr.img.quality.${q}Hint`)}</span>
                    </span>
                  </Label>
                ))}
              </RadioGroup>
            </fieldset>
            <Field label={t('wr.imageCaption')} className="mb-0">
              {({ id }) => (
                <Textarea id={id} autoFocus rows={3}
                  value={caption} placeholder={t('wr.imageCaptionPlaceholder')}
                  onChange={(e) => setCaption(e.target.value)} />
              )}
            </Field>
          </div>
        )}
      </ModalShell>
    </div>
  )
}

/** Görsel bir Markdown bağlantısının içinde mi (`[![x](görsel)](https://…)`)? — içindeyse düğme DEĞİL düz görsel (L10). */
const InLinkContext = createContext(false)

/** Tembel yüklenen görsel; yazdırmadan hemen önce hepsi yüklenir (V1 — `installPrintEagerImages`). */
function MdImage({ src, alt, className }) {
  useEffect(() => { installPrintEagerImages() }, [])
  return <img src={src} alt={alt || ''} loading="lazy" data-wr-print-eager="" className={className} />
}

/**
 * Okuma görünümündeki görsel (P9): basınca büyük açılır (paylaşılan ImageLightbox — sığdır / %100 / %200, × ile
 * kapanır, odak görsele döner). Görsel bir düğmenin içinde: klavyeyle de açılır; ad = açıklama (alt) ya da "Görsel".
 */
function ZoomableImage({ src, alt }) {
  const t = useT()
  const inLink = useContext(InLinkContext)
  const [open, setOpen] = useState(false)
  const btnRef = useRef(null)
  if (!src) return null
  // Bağlantının içinde: <a><button> geçersiz iç içe etkileşimli öğe olurdu (tıklama hem büyütür hem bağlantıya gider)
  if (inLink) return <MdImage src={src} alt={alt} className="inline-block h-auto max-w-full rounded-md align-top" />
  const label = String(alt || '').trim() || t('wr.img.zoomUntitled')
  return (
    <>
      <Button ref={btnRef} type="button" variant="ghost" data-slot="wr-md-image" onClick={() => setOpen(true)}
        aria-label={t('wr.img.zoomOpen', label)} title={t('wr.img.zoomOpen', label)}
        className="inline-flex h-auto max-w-full cursor-zoom-in rounded-md p-0 align-top hover:bg-transparent">
        <MdImage src={src} alt={alt} className="block h-auto max-w-full rounded-md" />
      </Button>
      {open && (
        <ImageLightbox open onOpenChange={(o) => { if (!o) setOpen(false) }} src={src} label={label} returnFocusRef={btnRef} />
      )}
    </>
  )
}

/** react-markdown'ın bağlantısı: aynı öznitelikler; içindeki görsel düz kalsın diye bağlam işareti (L10). */
function MdLink(props) {
  const { node, children, ...rest } = props
  void node   // react-markdown'ın hast düğümü DOM'a yazılmaz
  return <InLinkContext.Provider value><a {...rest}>{children}</a></InLinkContext.Provider>
}

const MD_COMPONENTS = { img: ({ src, alt }) => <ZoomableImage src={src} alt={alt} />, a: MdLink }

/** Salt okunur Markdown gövdesi (`show-markdown` tipografisi); boşsa `empty` metni ya da "Not yok". */
export function MarkdownView({ value, className, empty }) {
  const t = useT()
  const { isDark } = useTheme()
  return (
    <div className={cn('show-markdown min-w-0', className)} data-color-mode={isDark ? 'dark' : 'light'}>
      {String(value ?? '').trim()
        ? <ReactMarkdown remarkPlugins={[remarkGfm]} components={MD_COMPONENTS}>{value}</ReactMarkdown>
        : <p className="text-sm text-muted-foreground">{empty ?? t('wr.ed.noNotes')}</p>}
    </div>
  )
}

/** Önem noktası (Madde 1 sayı alanları) — renk + metin (etiket) birlikte; renk tek başına bilgi taşımaz. */
const DOT = {
  urgent: 'bg-red-600 dark:bg-red-400', high: 'bg-orange-500 dark:bg-orange-400',
  medium: 'bg-amber-400 dark:bg-amber-300', low: 'bg-sky-500 dark:bg-sky-400',
  // Madde 1 durum dağılımı (2026-09-27)
  working: 'bg-blue-600 dark:bg-blue-400', planned: 'bg-violet-500 dark:bg-violet-400',
  on_hold: 'bg-zinc-400 dark:bg-zinc-500', done: 'bg-green-600 dark:bg-green-400',
}

/**
 * Serbest elle yazılabilen sayı alanı — yazarken boş bırakılabilir, yalnız rakam kabul eder; state'e anlık sayı yazılır.
 * `tone` önem noktası, `extra` etiket satırının sağında (ör. geçen haftaya göre fark rozeti).
 */
export function NumInput({ label, value, onChange, editable, tone, extra, below, readOnlyHint }) {
  const id = useId()
  const [text, setText] = useState(value != null ? String(value) : '0')

  useEffect(() => {
    const parsed = text === '' ? 0 : parseInt(text, 10)
    if (value !== parsed) setText(value != null ? String(value) : '')
  }, [value]) // eslint-disable-line react-hooks/exhaustive-deps

  function handleChange(e) {
    const cleaned = e.target.value.replace(/[^0-9]/g, '')
    setText(cleaned)
    onChange(cleaned === '' ? 0 : parseInt(cleaned, 10))
  }

  return (
    <div className="flex min-w-0 flex-col gap-1.5">
      {/* Etiket satırı en az 24 px: fark rozeti olan/olmayan alanların kutuları tek satırlık etikette aynı hizada kalır.
          Etiket KESİLMEZ, dar sütunda sarar (2026-11-15, yayın öncesi e2e B — 768 tablette "In progress" kırpılıyordu). */}
      <div className="flex min-h-6 min-w-0 items-center justify-between gap-1">
        <Label htmlFor={id} className="min-w-0 gap-1.5 text-[.82em] leading-tight font-semibold [overflow-wrap:anywhere] text-muted-foreground">
          {tone && <span aria-hidden="true" className={cn('size-2 shrink-0 rounded-full', DOT[tone])} />}
          {label}
        </Label>
        {extra}
      </div>
      <Input id={id} type="text" inputMode="numeric" pattern="[0-9]*" value={text} disabled={!editable}
        title={readOnlyHint} className="tabular-nums" onChange={handleChange}
        onBlur={() => { if (text === '') setText('0') }} />
      {below}
    </div>
  )
}
