import { createContext, useCallback, useContext, useLayoutEffect, useMemo, useRef, useState } from 'react'
import {
  ChevronRight, ChevronsDownUp, ChevronsUpDown, FileText, Gauge, Images, NotebookText, ScrollText, Table2, TrendingUp, TriangleAlert,
} from 'lucide-react'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import { Card, CardContent, CardHeader } from '@/components/shadcn/card'
import { Collapsible, CollapsibleContent, CollapsibleTrigger } from '@/components/shadcn/collapsible'
import { cn } from '@/lib/utils'
import { useT } from '../../i18n/index.jsx'
import { CopyTextButton } from './TechErrorParts.jsx'
import SectionReviewSlot, { SectionReviewBadge } from './review/SectionReviewNotes.jsx'
import { ReviewNotesContext } from './review/reviewContext.js'
import {
  OPEN_STATE_MAX_IDS, OPEN_TOPICS_MAX_IDS, isSectionOpen, parseOpenState, pruneOpenState, singleOpenPerGroup, topicSectionOf,
  withSectionOpen, withSectionsClosed, withSectionsOpened, withSingleOpen, withSingleOpenMany,
} from './techErrorModel.js'

/**
 * KATLANIR BÖLÜMLER (2026-10-16, kullanıcı kararı): rapor ve şablon düzenleyicisinin bölümleri kapalı başlar; açılan
 * bölümler aynı rapor / şablon için bu tarayıcıda hatırlanır (`sm.te.open.r.<rapor>` / `sm.te.open.t.<kanal>`, kişisel
 * kayıt — çıkışta silinir). Hatalı alanı olan bölüm kendiliğinden açılır; kapalıyken başlıkta hatalı alan sayısı görünür.
 *
 * <p>İçerik HER ZAMAN kurulu kalır (yarım yazılmış geçersiz metin, odak, tablo düzeni kaybolmaz); kapalıyken gizlenir.
 * Tarayıcı destekliyorsa `hidden="until-found"`: sayfada bul (Ctrl+F) kapalı bölümdeki metni de bulur ve bölümü açar.
 * Sağlayıcı (`SectionOpenContext`) yoksa kart eskisi gibi hep açık çizilir.
 */
export const SectionOpenContext = createContext(null)

/**
 * KATLANIR ANOMALİ KONULARI (2026-10-18, kullanıcı isteği): bölümlerinkiyle AYNI yapı (`useSectionOpenState` +
 * `useSectionOpenValue`), ayrı kayıt (`sm.te.open.ri.<rapor>`, kimlik `<bölüm>:<konu>` — techErrorModel.topicOpenId).
 * Sağlayıcı yoksa konular eskisi gibi hep açık çizilir.
 */
export const TopicOpenContext = createContext(null)

/**
 * Konuların açık kümesinin seçenekleri (inceleme 2026-10-19): tavan = bir raporda olabilecek en çok konu, her yazımda raporda
 * olmayan konular düşer — 65. konuyu açmak en eski açık konuyu sessizce kapatmaz. `single` (2026-12-25, kullanıcı isteği):
 * bir anomali bölümünde aynı anda tek konu açık — grup = konunun bölümü (techErrorModel.withSingleOpen).
 */
export const TOPIC_OPEN_OPTS = Object.freeze({ max: OPEN_TOPICS_MAX_IDS, prune: true, single: topicSectionOf })

/** Kişisel kayıt anahtarı: `r` rapor, `t` şablon (kanal). */
export const sectionOpenKey = (kind, id) => `sm.te.open.${kind}.${id}`

function readOpenState(key, max) {
  try { return parseOpenState(globalThis.localStorage?.getItem(key), max) } catch { return parseOpenState(null, max) }
}

function writeOpenState(key, state) {
  try { globalThis.localStorage?.setItem(key, JSON.stringify(state.all ? { all: true } : { ids: state.ids })) } catch { /* depolama yok / dolu */ }
}

/** Testler ve "tümünü aç" için: bir raporun / şablonun açık bölümlerini yazar (`'all'` ya da kimlik listesi). */
export function rememberSectionsOpen(kind, id, value) {
  writeOpenState(sectionOpenKey(kind, id), value === 'all' ? { all: true, ids: [] } : { all: false, ids: [...(value || [])] })
}

/**
 * Açık bölüm durumu (anahtar değişince — başka rapor — yeniden okunur). `ids`: o anki bölüm kimlikleri ("hepsi açık"
 * iken bir bölüm kapatılınca geri kalanlar açık kalsın diye).
 *
 * <p>`opts.max`: hatırlanan kimlik tavanı (varsayılan 64 — bölümler; konular {@link OPEN_TOPICS_MAX_IDS}). `opts.prune`
 * (konular, inceleme 2026-10-19): her yazımdan ÖNCE küme `ids`'te artık olmayan kimliklerden arındırılır (Vazgeç / "son şablonu
 * uygula" ile kalkan konular tavanı doldurmasın); işlemin kendisi sonra uygulanır — aynı çizimde eklenen yeni konunun (henüz
 * `ids`'te yok) açılması arınmaya takılmaz. `opts.keep` (konular, inceleme 2026-10-19): arınmada `ids`'e EK olarak korunan
 * kimlikler — kayıtlı raporun konuları; daha az konulu bir yedek taslak gösterilirken yapılan yazım, kayıtlı konuların açık
 * kaydını silmesin (Vazgeç'ten sonra kapalı görünüyorlardı). "Hepsi açık" iken kapatma yalnız `ids`'e bakar (`keep` değil).
 * `opts.single` (konular, 2026-12-25): kimlik → grup işlevi; verilirse bir grupta tek açık kimlik (açmak grubun ötekilerini
 * kapatır, `openMany` her gruptan listedeki İLKİNİ açar). Eski kaydın bir grupta birden çok kimliği GÖSTERİMDE ve ilk
 * yazımda birine iner ({@link singleOpenPerGroup}: `ids` ∪ `keep`'te duranların en sondaki — okuma anında değil, o an kimlik
 * listesi henüz boş olabilir).
 */
export function useSectionOpenState(storageKey, ids, { max = OPEN_STATE_MAX_IDS, prune = false, keep = null, single = null } = {}) {
  const [st, setSt] = useState(() => ({ key: storageKey, state: readOpenState(storageKey, max) }))
  let current = st
  if (st.key !== storageKey) {
    current = { key: storageKey, state: readOpenState(storageKey, max) }
    setSt(current)
  }
  const idsRef = useRef(ids)
  idsRef.current = ids
  const optsRef = useRef({ max, prune, keep, single })
  optsRef.current = { max, prune, keep, single }
  const update = useCallback((fn) => setSt((cur) => {
    const { prune: doPrune, keep: kept, single: g } = optsRef.current
    const known = doPrune && kept?.length ? [...(idsRef.current || []), ...kept] : idsRef.current
    const pruned = doPrune ? pruneOpenState(cur.state, known) : cur.state
    // Tek açık: eski kaydın çoklu grubu gösterimdeki kuralla aynı kimliğe iner (ilk yazımda kalıcı olur)
    const base = g ? singleOpenPerGroup(pruned, g, new Set([...(idsRef.current || []), ...(kept || [])])) : pruned
    const next = fn(base)
    if (next === cur.state) return cur
    writeOpenState(cur.key, next)
    return { key: cur.key, state: next }
  }), [])
  const setOpen = useCallback((id, open) => update((s) => {
    const { max: m, single: g } = optsRef.current
    return g ? withSingleOpen(s, id, open, idsRef.current, g, m) : withSectionOpen(s, id, open, idsRef.current, m)
  }), [update])
  const openMany = useCallback((list) => update((s) => {
    const { max: m, single: g } = optsRef.current
    return g ? withSingleOpenMany(s, list, idsRef.current, g, m) : withSectionsOpened(s, list, m)
  }), [update])
  // Yalnız verilenleri kapatır (bir anomali bölümünün "Tüm konuları kapat"ı — öteki bölümün konuları açık kalır)
  const closeMany = useCallback((list) => update((s) => withSectionsClosed(s, list, idsRef.current)), [update])
  const setAll = useCallback((open) => update(() => (open ? { all: true, ids: [] } : { all: false, ids: [] })), [update])
  // Gösterilen durum: tek açık kuralında eski kaydın çoklu grubu birine iner (raporda duran konular öncelikli). Kimlik
  // listesi her çizimde yeni dizi — anahtar metniyle bellekte tutulur, aynı kaydı her çizimde yeni nesneye çevirmez
  const knownKey = single ? [...(ids || []), ...(keep || [])].join('\n') : ''
  const shown = useMemo(() => (single
    ? singleOpenPerGroup(current.state, single, new Set(knownKey ? knownKey.split('\n') : []))
    : current.state), [current.state, single, knownKey])
  return { state: shown, setOpen, openMany, closeMany, setAll }
}

/**
 * Sağlayıcı değeri: açık mı, aç / kapat, kapalı başlıkta gösterilecek hatalı alan sayısı. `invalidCounts` (Map) yalnız
 * hata kümesi değişince yeni nesne olmalı — her tuşta değil (görsel bölümleri yeniden çizilmesin).
 */
export function useSectionOpenValue(open, invalidCounts, readyCounts = null, numbers = null) {
  const { state, setOpen, openMany, closeMany } = open
  return useMemo(() => ({
    isOpen: (id) => isSectionOpen(state, id),
    setOpen,
    openMany,
    closeMany,
    invalidCount: (id) => invalidCounts?.get(id) || 0,
    // Hazırlık rehberi (2026-11-20, B1): bölümdeki eksik / uyarı sayısı — kapalı başlıkta küçük rozet. `readyCounts` de
    // yalnız sayılar değişince yeni Map olmalı (her tuşta değil)
    // Değer sayı (eski çağıran) ya da `{ n, check }` (readinessCounts): `check` = o bölümdeki UYARI sayısı (B2 onayı, 2026-12-25)
    readyCount: (id) => {
      const x = readyCounts?.get(id)
      return typeof x === 'number' ? x : (x?.n || 0)
    },
    readyCheck: (id) => {
      const x = readyCounts?.get(id)
      return typeof x === 'number' ? 0 : (x?.check || 0)
    },
    // Bölüm numarası (2026-12-25, başlık bandı): kartların ekrandaki sırası (1, 2, 3…); Map'te olmayan kartın numarası yok
    // (gömülü bölüm, kanal notları). `numbers` de yalnız bölüm listesi değişince yeni Map olmalı
    sectionNo: (id) => numbers?.get(id) ?? null,
  }), [state, setOpen, openMany, closeMany, invalidCounts, readyCounts, numbers])
}

/**
 * Bölüm türünün başlık bandındaki simgesi (2026-12-25) — rapor ve şablon düzenleyicisi AYNI simgeyi kullanır (şablonun
 * "Bölüm ekle" menüsü de). `notes` = kanal notları kartı.
 */
export const SECTION_KIND_ICONS = Object.freeze({
  summary: ScrollText, metrics: Gauge, issues: TriangleAlert, text: FileText, table: Table2, images: Images,
  trend: TrendingUp, notes: NotebookText,
})

/** Kartın türü verilmediyse `data-slot`'undan (her bölüm bileşeni kendi kalıcı slot'unu taşır). */
const SLOT_KIND = Object.freeze({
  'te-summary': 'summary', 'te-metrics': 'metrics', 'te-issues': 'issues', 'te-text': 'text', 'te-table': 'table',
  'te-images': 'images', 'te-trend': 'trend', 'te-panel-issue-images': 'issues', 'te-notes-card': 'notes',
})

let untilFound = null
export function supportsUntilFound() {
  if (untilFound == null) {
    try { untilFound = !!globalThis.document?.body && 'onbeforematch' in globalThis.document.body } catch { untilFound = false }
  }
  return untilFound
}

/**
 * Kapalı içerik KURULU kalır ve gizlenir: destekleyen tarayıcıda `hidden="until-found"` (sayfada bul kapalı içerikteki metni
 * de bulur ve `onFound` ile açar), yoksa çağıranın CSS sınıfı (`data-[state=closed]:hidden`). Yerleşim etkisi: kapalı içerik
 * ilk çizimde bir kare bile görünmesin. `onFound` yoksa (sağlayıcısız, hep açık) hiçbir şey yapılmaz. Bölüm kartı ve anomali
 * konusu kartı aynı kancayı kullanır.
 */
export function useUntilFound(contentRef, open, onFound) {
  useLayoutEffect(() => {
    const el = contentRef.current
    if (!el || !onFound || !supportsUntilFound()) return undefined
    if (open) {
      el.removeAttribute('hidden')
      return undefined
    }
    el.setAttribute('hidden', 'until-found')
    el.addEventListener('beforematch', onFound)
    return () => el.removeEventListener('beforematch', onFound)
  }, [contentRef, open, onFound])
}

/*
 * GÖRÜNÜM (2026-10-17, kullanıcı geri bildirimi: "açılan bölümün etrafını çevreleyen çizgi kötü görüntü veriyor"):
 * bölüm başına TEK sakin çerçeve — `rounded-xl border-border bg-card`. Başlık satırı baştan sona aç / kapat hedefidir
 * (düğme h3'ün İÇİNDE kalır — WAI akordeon deseni; ok önde, metin sarar), vurgu ve odak halkası metin kutusunu değil satırı
 * çevreler; kopyalama ikonu ile taşı / sil düğmeleri satırın sağında, düğmenin DIŞINDA. Açık bölümde başlık ile gövde
 * arasında yalnız bir ayraç çizgisi (`border-t` gövdede); gövde kartın yüzeyinde durur.
 *
 * NUMARALI BAŞLIK BANDI (2026-12-25, kullanıcı isteği: "bölümler arası geçişler aynı gibi gözüküyor, ayrıştırma göz ile
 * zor"): başlık (rozet / ipucu satırı dahil) sakin bir bant — `bg-muted/60` (sekiz temada metin ≥ 4,5:1, themeContrast) —;
 * bandın başında bölümün NUMARASI (`bg-primary` küçük kutu, ekrandaki kart sırası; gömülü bölüm ve kanal notları
 * numarasız) ve bölüm TÜRÜNÜN simgesi. Açık kart çerçevesi belirginleşir (`border-foreground/20` + hafif gölge); kartlar
 * arası boşluk düzenleyicide büyür (gap-6). Renkli SOL ŞERİT YOK (proje kuralı). Yalnız jeton renkleri (`dark:` yok).
 */
const CARD = 'gap-0 border-border py-0 shadow-none data-[open=true]:border-foreground/20 data-[open=true]:shadow-sm'
// `items-stretch`: shadcn CardHeader taşıdığı `items-start` flex-col'da satırı İÇERİĞE büzüyordu (inceleme 2026-10-17:
// kısa başlıkta düğme, vurgu ve taşı / sil düğmeleri metnin yanında kalıyordu) — satır kartın tam genişliği.
// Bant kartın içinde: kartın 1 px çerçevesi kadar küçük köşe yarıçapı (Card `overflow-hidden` taşımaz)
const HEADER = 'flex flex-col items-stretch gap-0 px-0 bg-muted/60 rounded-t-[calc(var(--radius-xl)-1px)]'
/** Kapalı kartta bant kartın tamamı — alt köşeler de yuvarlak. */
const HEADER_CLOSED = 'rounded-b-[calc(var(--radius-xl)-1px)]'
const CONTENT = 'border-t px-4 pb-4 pt-4'
/** Başlık satırının iç boşluğu (6 px): düğmenin vurgu dikdörtgeni ve odak halkası kartın kenarından içeride kalır. */
const ROW = 'flex items-start gap-1 p-1.5'
/**
 * Bölüm numarası kutusu: 22 px (başlık satırının yüksekliği — çok satırlı başlıkta İLK satırla hizalı). Ekran okuyucuya
 * okunmaz (`aria-hidden`): düğmenin erişilebilir adı başlıkla aynı kalır. Rakam `data-section-no`'dan CSS ile çizilir
 * (`::before`), DOM metni değildir: düğmenin metni (textContent — kopyalama, sayfada bul, testler) yalnız başlıktır.
 */
const NUMBER = 'inline-flex size-[1.375rem] shrink-0 items-center justify-center rounded-md bg-primary text-xs font-semibold'
  + ' leading-none tabular-nums text-primary-foreground before:content-[attr(data-section-no)]'
/** Tür simgesi: okla aynı hizada (dekoratif). */
const KIND_ICON = 'mt-[3px] size-4 shrink-0 text-muted-foreground'
/** Aç / kapat düğmesi: satırın tamamı; `px-2.5` + satır boşluğu = 16 px → ok gövdenin sol kenarıyla (`px-4`) hizalı. */
const TOGGLE = 'h-auto min-h-0 w-full items-start justify-start gap-2 whitespace-normal rounded-lg px-2.5 py-2.5 text-left'
  + ' text-base font-semibold leading-snug text-foreground has-[>svg]:px-2.5 pointer-coarse:min-h-10'
/**
 * Tek satırlı başlığın yüksekliği: `py-2.5` × 2 + `leading-snug` satırı (16 × 1,375 = 22 px) = 42 px. Sağdaki kopyala /
 * taşı / sil düğmeleri bu kutuda ortalanır → çok satıra saran başlıkta İLK satırla hizalı kalırlar (dokunmatikte de).
 */
const SIDE = 'flex min-h-[2.625rem] shrink-0 items-center'
/** Başlığın altındaki rozet / ipucu: ok (16 px) + aralık (8 px) kadar içeride → başlık METNİYLE hizalı (`ps-10`). */
const SUB = 'flex flex-col gap-1.5 pb-3 pe-4'

/** Bandın başındaki numara + tür simgesi. Çağıran `icon` verdiyse (ör. kanal notları) tür simgesinin yerine o çizilir. */
function BandLead({ number, kind, icon }) {
  const Icon = icon ? null : SECTION_KIND_ICONS[kind]
  return (
    <>
      {number != null && <span aria-hidden="true" className={NUMBER} data-section-no={number} />}
      {icon ?? (Icon ? <Icon aria-hidden="true" className={KIND_ICON} data-slot="te-section-kind-icon" /> : null)}
    </>
  )
}

/**
 * Kapalı bölüm başlığındaki hazırlık rozetinin metni: eksik (boş alan / yuva / konu cevabı) ile uyarı (B2 sorusu, eksik
 * cümle…) ayrı söylenir — yalnız uyarısı kalan bölüm "eksik" demez (B2 onayı, 2026-12-25).
 */
export function sectionReadyText(t, missing, check) {
  if (missing > 0 && check > 0) return t('te.ready.sectionBadgeBoth', missing, check)
  if (check > 0) return t(check === 1 ? 'te.ready.sectionBadgeCheck.one' : 'te.ready.sectionBadgeCheck', check)
  return t(missing === 1 ? 'te.ready.sectionBadge.one' : 'te.ready.sectionBadge', missing)
}

/**
 * Bölüm kartı. Başlık bir `h3` içindeki aç / kapat düğmesidir (WAI akordeon deseni); kopyalama ikonu başlığın kardeşi,
 * satırın sağında. `hint`: yalnız açıkken. `icon`: başlığın solunda (dekoratif, okun ardında). `headerEnd`: başlık
 * satırının sağı (ör. taşı / sil düğmeleri — kapalıyken de kullanılır). `toggleLabel`: düğmede başlık yerine gösterilecek
 * içerik. `titleId` (2026-11-20, A7): başlık metninin kimliği — bölümün içindeki tablo / liste adını buradan alır
 * (`aria-labelledby`). `meta` (2026-11-20, B1): başlığın altında her zaman görünen küçük içerik (rozet) — kapalıyken de.
 * Hazırlık rehberinin bölüm rozeti bağlamdan (`readyCount`) gelir: bölümde eksik / uyarı varsa kapalı başlıkta "N eksik".
 * `number` / `kind` (2026-12-25, başlık bandı): bölüm numarası (verilmezse bağlamdan — `sectionNo`) ve türü (verilmezse
 * `slot`'tan); kart `data-section-kind`, numara kutusu `data-section-no` taşır.
 */
export function CollapsibleCard({
  sectionId, slot, title, copyText, toggleLabel, icon = null, hint = null, headerEnd = null, headerClassName,
  contentClassName, children, cardProps, titleId, meta = null, number, kind, wrapHeaderEnd = false,
}) {
  const ctx = useContext(SectionOpenContext)
  const t = useT()
  const contentRef = useRef(null)
  const open = ctx ? ctx.isOpen(sectionId) : true
  const invalid = ctx && !open ? ctx.invalidCount(sectionId) : 0
  const ready = ctx && !open && typeof ctx.readyCount === 'function' ? ctx.readyCount(sectionId) : 0
  // Gözden geçirme (B): kapalı bölümün başlığında açık PO notu sayısı (bağlam yoksa 0 — şablon düzenleyicisi, kanal notları)
  const reviewCtx = useContext(ReviewNotesContext)
  const reviewOpen = ctx && !open && sectionId != null ? (reviewCtx?.bySection?.get(sectionId)?.open?.length || 0) : 0
  const readyCheck = ready > 0 && typeof ctx.readyCheck === 'function' ? Math.min(ready, ctx.readyCheck(sectionId)) : 0
  const setOpen = ctx?.setOpen
  const copy = copyText === undefined ? title : copyText
  // `data-slot={undefined}` Card'ın kendi data-slot'unu siler (proje sıfırlaması `[data-slot] { border: 0 }`)
  const slotAttr = slot ? { 'data-slot': slot } : {}
  const no = number !== undefined ? number : (typeof ctx?.sectionNo === 'function' ? ctx.sectionNo(sectionId) : null)
  const sectionKind = kind || SLOT_KIND[slot] || null
  const kindAttr = sectionKind ? { 'data-section-kind': sectionKind } : {}

  // Yerleşim etkisi: kapalı bölüm ilk çizimde bir kare bile görünmesin (desteklenen tarayıcıda CSS sınıfı kullanılmıyor)
  const onFound = useMemo(() => (setOpen ? () => setOpen(sectionId, true) : null), [setOpen, sectionId])
  useUntilFound(contentRef, open, onFound)

  // Başlık satırı: h3 (satırın kalanı) + kopyalama ikonu aynı `te-copy-row` kabında (ikon başlığın KARDEŞİ — başlığın
  // erişilebilir adı temiz kalır), sağda `headerEnd`. Kopyala ve taşı / sil düğmeleri ilk satır yüksekliğinde ortalanır.
  // `wrapHeaderEnd` (2026-12-25, şablon düzenleyicisinin taşı / sürükle / sil sırası): dar kartta (telefon) başlık 12 rem'in
  // altına inecekse düğmeler İKİNCİ satıra, sağa iner — başlık ve rozetleri sıkışıp kırpılmaz; genişte tek satır.
  const titleRow = (heading) => (
    <div className={cn(ROW, wrapHeaderEnd && 'flex-wrap')}>
      <div data-slot="te-copy-row" className={cn('flex min-w-0 items-start', wrapHeaderEnd ? 'grow basis-48' : 'flex-1')}>
        {heading}
        <CopyTextButton text={copy} className={SIDE} />
      </div>
      {headerEnd && <div className={cn(SIDE, wrapHeaderEnd && 'ms-auto')} data-slot="te-section-header-end">{headerEnd}</div>}
    </div>
  )

  if (!ctx) {
    return (
      <Card className={CARD} {...slotAttr} data-section={sectionId} {...kindAttr} {...cardProps}>
        <CardHeader className={cn(HEADER, headerClassName)}>
          {titleRow(
            <h3 className="flex min-w-0 flex-1 items-start gap-2 px-2.5 py-2.5 text-base font-semibold leading-snug">
              <BandLead number={no} kind={sectionKind} icon={icon} />
              <span id={titleId} className="min-w-0 flex-1 [overflow-wrap:anywhere]">{toggleLabel ?? title}</span>
            </h3>,
          )}
          {(meta || hint) && <div className={cn(SUB, 'ps-4')}>{meta}{hint}</div>}
        </CardHeader>
        <CardContent className={cn(CONTENT, contentClassName)}>
          {sectionId != null && <SectionReviewSlot sectionId={sectionId} />}
          {children}
        </CardContent>
      </Card>
    )
  }

  return (
    <Collapsible open={open} onOpenChange={(o) => setOpen(sectionId, o)} asChild>
      <Card className={CARD} {...slotAttr} data-section={sectionId} data-open={open ? 'true' : 'false'} {...kindAttr} {...cardProps}>
        <CardHeader className={cn(HEADER, !open && HEADER_CLOSED, headerClassName)}>
          {titleRow(
            <h3 className="min-w-0 flex-1 text-base font-semibold leading-snug">
              <CollapsibleTrigger asChild>
                <Button type="button" variant="ghost" className={TOGGLE} data-slot="te-section-toggle">
                  <ChevronRight aria-hidden="true"
                    className={cn('mt-[3px] size-4 shrink-0 text-muted-foreground transition-transform motion-reduce:transition-none',
                      open && 'rotate-90')} />
                  <BandLead number={no} kind={sectionKind} icon={icon} />
                  <span id={titleId} className="min-w-0 flex-1 [overflow-wrap:anywhere]">{toggleLabel ?? title}</span>
                </Button>
              </CollapsibleTrigger>
            </h3>,
          )}
          {(invalid > 0 || ready > 0 || meta || (open && hint) || reviewOpen > 0) && (
            <div className={cn(SUB, 'ps-10')}>
              {(invalid > 0 || ready > 0 || reviewOpen > 0) && (
                <div className="flex flex-wrap items-center gap-1.5">
                  {reviewOpen > 0 && <SectionReviewBadge sectionId={sectionId} />}
                  {invalid > 0 && (
                    <Badge variant="destructive" className="w-fit rounded-md overflow-visible whitespace-normal" data-slot="te-section-invalid">
                      {t('te.sec.invalid', invalid)}
                    </Badge>
                  )}
                  {/* Hazırlık rehberi (B1): eksik / uyarı sayısı — engellemez, yalnız söyler */}
                  {ready > 0 && (
                    <Badge variant="outline" className="w-fit rounded-md overflow-visible whitespace-normal border-warning/60"
                      data-slot="te-section-ready" data-count={ready} data-check={readyCheck}>
                      {sectionReadyText(t, ready - readyCheck, readyCheck)}
                    </Badge>
                  )}
                </div>
              )}
              {meta}
              {open && hint}
            </div>
          )}
        </CardHeader>
        <CollapsibleContent forceMount ref={contentRef} data-slot="te-section-content"
          className={supportsUntilFound() ? undefined : 'data-[state=closed]:hidden'}>
          <CardContent className={cn(CONTENT, contentClassName)}>
            {/* Gözden geçirme (B): bölüm düzeyinde son değiştiren + açık PO notları; sağlayıcı yoksa hiçbir şey çizmez */}
            {sectionId != null && <SectionReviewSlot sectionId={sectionId} />}
            {children}
          </CardContent>
        </CollapsibleContent>
      </Card>
    </Collapsible>
  )
}

/**
 * "Tümünü aç / kapat": bölümlerden biri kapalıysa açar, hepsi açıksa kapatır. Anomali bölümünün "Tüm konuları aç / kapat"ı
 * da bu düğme (`slot`, `expandKey` / `collapseKey` ile).
 */
export function ExpandAllButton({ allOpen, onToggle, className, slot = 'te-sections-all', expandKey = 'te.sec.expandAll',
  collapseKey = 'te.sec.collapseAll' }) {
  const t = useT()
  const Icon = allOpen ? ChevronsDownUp : ChevronsUpDown
  return (
    <Button type="button" variant="outline" size="sm" className={cn('pointer-coarse:min-h-10', className)}
      data-slot={slot} data-all-open={allOpen ? 'true' : 'false'} onClick={() => onToggle(!allOpen)}>
      <Icon aria-hidden="true" /> {allOpen ? t(collapseKey) : t(expandKey)}
    </Button>
  )
}
