import { Fragment, createContext, useContext, useEffect, useRef, useState, memo } from 'react'
import { Activity, Check, ChevronDown, CircleCheck, CircleDashed, Minus, PenLine, Target, TrendingDown, TrendingUp, TriangleAlert, Wand2, X } from 'lucide-react'
import { useT } from '../../i18n/index.jsx'
import { useDialog } from '../ui/Dialog.jsx'
import { useElementWidth } from '../../hooks/useElementWidth.js'
import { Button } from '@/components/shadcn/button'
import { Badge } from '@/components/shadcn/badge'
import { Input } from '@/components/shadcn/input'
import { Table, TableBody, TableCaption, TableCell, TableHead, TableHeader, TableRow } from '@/components/shadcn/table'
import { Collapsible, CollapsibleContent, CollapsibleTrigger } from '@/components/shadcn/collapsible'
import { ToggleGroup, ToggleGroupItem } from '@/components/shadcn/toggle-group'
import { cn } from '@/lib/utils'
import AlertBanner from '../ui/AlertBanner.jsx'
import {
  CALC_MANUAL, OUTAGE_FIELD, allFields, summaryRefs, LIMITS, MAX_RESOLVED_TEXT, changePercent, derivedRates, fieldExempt, formatNumber, formatPercent, formatValue,
  abbreviable, abbreviationExp, formatAbbreviated, hasAbbreviation, isAmbiguousB, isIncompleteNumber, tableUnitKey, zeroOk,
  parseNumber, summaryAutoText, summaryBlocks, summaryLinePreview, summaryLineStatus,
  summaryTiles, effectiveTarget, effectiveBetter, calcNumber,
  resolveTextPlaceholders, richBlank, scaleOkValue, tableCellKey, tableMinWidth,
} from './techErrorModel.js'
import { RichText, RichTextarea } from './RichText.jsx'
import { periodLabel, CopyTextButton } from './TechErrorParts.jsx'
import { CollapsibleCard } from './SectionCollapse.jsx'
import FieldAuthorLine from './review/FieldAuthorLine.jsx'
import { scaleConfirmed, scaleWarning } from './readinessModel.js'
import { PASTE_MAX_CHARS, isGridText, parseGrid, planTablePaste } from './tablePasteModel.js'

/**
 * Sayı alanının ekrandaki metni: kayıtlı sayı arayüz dilinin biçiminde (çözümleyici aynı biçimi geri okur). Yüzde
 * GRUPLAMASIZ yazılır: yüzde alanında tek ayraç ondalıktır, "%1.000" geri okununca 1 olurdu (2. inceleme turu).
 */
function numberText(v, lang, percent = false, unit = null) {
  if (v == null || v === '') return ''
  const n = Number(v)
  if (!Number.isFinite(n)) return String(v)
  // Kısaltmayla girilmiş sayı kısaltmasıyla geri gelir (2026-10-18: "4,4G"); GRUPLAMASIZ — "4.400M" geri okununca 4,4 milyon
  // olurdu (sonekten önceki tek ayraç ondalıktır). 6 ondalığa sığmayan değer tam sayıyla (inceleme 2026-10-18)
  if (!percent && unit && abbreviable(n, unit)) return formatAbbreviated(n, unit, lang)
  return new Intl.NumberFormat(lang === 'en' ? 'en-US' : 'tr-TR', { maximumFractionDigits: 6, useGrouping: !percent }).format(n)
}

/**
 * Sıfır adet işareti (2026-10-18, kullanıcı isteği: "0 adet gibi olursa 0 yanına yeşil yuvarlak tik"): başarı jetonunda
 * `CircleCheck`; simge `aria-hidden`, anlamı ekran okuyucuya metinle (`id` verilirse girişin aria-describedby'ı bunu okur).
 */
export function ZeroOkMark({ id, className }) {
  const t = useT()
  return (
    <span className={cn('inline-flex shrink-0 items-center text-success', className)} data-slot="te-zero-ok" title={t('te.zero.ok')}>
      <CircleCheck aria-hidden="true" className="size-full" />
      <span id={id} className="sr-only">{t('te.zero.ok')}</span>
    </span>
  )
}

/**
 * Yazımın SAKLANACAK kısaltma üssü: soneki tanınan ve değeri o üsle 6 ondalığa sığan yazım (inceleme 2026-10-18 —
 * "4,123456789G" kısaltmasıyla saklanmaz, rapor tam sayıyı gösterir; sunucu da düşürür).
 */
function storedExp(raw, n) {
  const exp = abbreviationExp(raw)
  return exp != null && abbreviable(n, exp) ? exp : null
}

/**
 * Sayı / yüzde girişi: kullanıcı yazarken metin olduğu gibi kalır; geçerliyse sayı üst duruma yazılır, geçersizse
 * alanın altında hata ("1.250.000", "0,42" ve "%3,5" kabul). Dış değer başka yerden değişirse (ör. sunucudan gelen
 * kayıt) metin yenilenir. Sayı alanında KISALTMA (2026-10-16, kullanıcı kararı): "7,42G", "130,1M", "681,6k" yazıldığı
 * gibi kalır, altında anlaşılan tam sayı ("= 7.420.000.000") — yanlış okunan kısaltma her an görülür; tek başına "B"
 * reddedilir (bin mi milyar mı belli değil).
 */
/**
 * Yarım yazım bildirimi (2026-10-16, otomatik kayıt incelemesi): "7,42mi", "1.250.0", "-" gibi tamamlanmamış metin taslağa
 * girmez (son geçerli değer kalır). Düzenleyici bunu bilmezse otomatik kayıt eski ara değeri kaydedip "tümü kaydedildi"
 * derdi. `pendingKey` verilen giriş durumunu buraya söyler; söküldüğünde (yeniden kurulum, satır silme) temizler.
 */
export const PendingInputContext = createContext(null)

/*
 * `pasteRaw` (2026-11-20, C5 — Excel'den tabloya yapıştırma): `{ text, seq }` — `seq` değişince metin YAZILMIŞ GİBİ işlenir
 * (aynı çözümleyici, kısaltma, hata iletisi, yarım yazım bildirimi). Kurulumda var olan değer yeniden uygulanmaz (görünüm
 * değişince geçersiz yapıştırma geri gelmesin).
 */
export function NumberInput({ id, value, lang, percent = false, negative = false, onChange, onError, describedBy, invalid, disabled, ariaLabel,
  compact = false, pendingKey, unit, zero = false, pasteRaw = null }) {
  const t = useT()
  const [text, setText] = useState(() => numberText(value, lang, percent, unit))
  const reportPending = useContext(PendingInputContext)
  const pendingRef = useRef({ report: reportPending, key: pendingKey })
  pendingRef.current = { report: reportPending, key: pendingKey }
  const setPending = (p) => { if (pendingKey) reportPending?.(pendingKey, p) }
  useEffect(() => () => {
    const { report, key } = pendingRef.current
    if (key) report?.(key, false)
  }, [])
  const notNumber = percent ? 'te.err.notNumber' : 'te.err.notNumberAbbrev'
  const expanded = !percent && hasAbbreviation(text) ? parseNumber(text, lang) : null
  const expandedId = id ? `${id}-expanded` : undefined
  const showExpanded = Number.isFinite(expanded) && Math.abs(expanded) <= LIMITS.maxNumber
  // Sıfır işareti yalnız ŞU ANKİ metin tam 0'a çözülüyorsa ve alan geçersiz / yarım değilse (inceleme 2026-10-18: "0x"
  // yazılınca eski 0 değeriyle işaret hatanın yanında kalıyordu)
  const showZero = zero && !invalid && !isIncompleteNumber(text) && parseNumber(text, lang, { percent }) === 0
  const zeroId = showZero && id ? `${id}-zero` : undefined
  useEffect(() => {
    if (isIncompleteNumber(text)) return     // yazılmakta olan metin (ör. "-") dış değerle ezilmez
    const parsed = parseNumber(text, lang, { percent })
    // Kısaltma da metnin parçası (2026-10-18): üssü izleyen girişte (`unit` verilmiş — undefined değil) aynı sayı başka
    // üsle geldiyse (vazgeç, sunucu üssü düşürdü) metin yenilenir; izlemeyen girişte (şablon hedefi) eski davranış. Saklanmayacak
    // kısaltma ("4,123456789G") üssüz sayılır: yazarken metin ezilmez
    const exp = percent || !Number.isFinite(parsed) ? null : storedExp(text, parsed)
    const sameValue = parsed === value || (parsed == null && value == null)
    // Kayıtlı üs de yalnız değer o üsle yazılabiliyorsa geçerli (sunucu ve kanonik belge aynı süzgeç)
    const shownUnit = unit != null && value != null && abbreviable(value, unit) ? unit : null
    if (!sameValue || (unit !== undefined && value != null && exp !== shownUnit)) setText(numberText(value, lang, percent, unit))
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [value, lang, unit])
  /** Yazılan (ya da yapıştırılan) metni işler: yazım olduğu gibi kalır; geçerliyse sayı üst duruma, değilse alanın hatası. */
  const applyRaw = (raw) => {
    setText(raw)
    setPending(isIncompleteNumber(raw))
    const n = parseNumber(raw, lang, { percent })
    if (n == null) { onError(null); onChange(null); return }
    if (Number.isNaN(n) && isIncompleteNumber(raw)) { onError(null); return }
    if (Number.isNaN(n)) { onError(!percent && isAmbiguousB(raw) ? 'te.err.abbrevB' : notNumber); return }
    if (!negative && n < 0) { onError('te.err.negative'); return }
    if (!percent && Math.abs(n) > LIMITS.maxNumber) { onError('te.err.tooLarge'); return }
    onError(null)
    // Kısaltmayla yazıldıysa üssü de (2026-10-18): rapor "4,4G" diye gösterir; tam yazılan sayı tam kalır; 6 ondalığa
    // sığmayan kısaltma üssüz gider (rapor tam sayıyı gösterir — yuvarlanmış kısaltma değeri değiştirirdi)
    onChange(n, percent ? null : storedExp(raw, n))
  }
  const pasteSeen = useRef(pasteRaw?.seq ?? null)
  useEffect(() => {
    if (!pasteRaw || pasteRaw.seq == null || pasteRaw.seq === pasteSeen.current) return
    pasteSeen.current = pasteRaw.seq
    applyRaw(String(pasteRaw.text ?? ''))
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [pasteRaw?.seq])
  return (
    <div className="relative">
      {percent && lang !== 'en' && (
        <span aria-hidden="true" className={cn('pointer-events-none absolute top-1/2 -translate-y-1/2 text-sm text-muted-foreground', compact ? 'left-2' : 'left-3')}>%</span>
      )}
      <Input id={id} inputMode={percent ? 'decimal' : 'text'} value={text} disabled={disabled} aria-invalid={invalid}
        aria-describedby={[describedBy, zeroId, showExpanded ? expandedId : null].filter(Boolean).join(' ') || undefined}
        aria-label={ariaLabel}
        // compact: tablo hücresi — dar sütunda rakama yer kalsın (inceleme 2026-10-14: "125.000.000" kırpılıyordu)
        className={cn(compact && 'px-1.5 text-[13px] md:text-[13px]', percent && lang !== 'en' && (compact ? 'pl-6' : 'pl-7'), percent && lang === 'en' && (compact ? 'pr-6' : 'pr-7'),
          showZero && 'pr-9', 'tabular-nums pointer-coarse:h-10')}
        onBlur={() => {
          // Yarım kalan yazım alan bırakılınca hata olur (kayıt öncesi düğmeye basmak alanı bırakır)
          if (isIncompleteNumber(text)) onError(!percent && isAmbiguousB(text) ? 'te.err.abbrevB' : notNumber)
        }}
        onChange={(e) => applyRaw(e.target.value)} />
      {showZero && (
        // Kutunun içinde, sağda (giriş yüksekliğinin ortası — alttaki "= tam sayı" satırına kaymaz); genişlik değişmez
        <ZeroOkMark id={zeroId} className="pointer-events-none absolute right-2.5 top-[18px] size-5 -translate-y-1/2 pointer-coarse:top-5" />
      )}
      {percent && lang === 'en' && (
        <span aria-hidden="true" className={cn('pointer-events-none absolute top-1/2 -translate-y-1/2 text-sm text-muted-foreground', compact ? 'right-2' : 'right-3')}>%</span>
      )}
      {showExpanded && (
        <p id={expandedId} data-slot="te-number-expanded"
          className={cn('mt-1 tabular-nums text-muted-foreground [overflow-wrap:anywhere]', compact ? 'text-[11px] leading-tight' : 'text-xs')}>
          <span className="sr-only">{t('te.num.expanded')} </span><span aria-hidden="true">= </span>{numberText(expanded, lang)}
        </p>
      )}
    </div>
  )
}

/** Bölüm kartı — katlanır (2026-10-16): düzenleyici `SectionOpenContext` verir; ipucu yalnız açıkken. */
function SectionShell({ title, children, slot, sectionId, hint, titleId }) {
  return (
    <CollapsibleCard sectionId={sectionId} slot={slot} title={title} titleId={titleId} contentClassName="flex flex-col gap-4"
      hint={hint ? <p className="text-sm text-muted-foreground">{hint}</p> : null}>
      {children}
    </CollapsibleCard>
  )
}

/**
 * Otomatik hesaplanan alanın ÇIKTISI (2026-10-16): kullanıcı girmez, adetlerden hesaplanır. `<output>` etikete bağlıdır
 * (ekran okuyucu alan adını okur); sonuç yoksa "—" ve altında nedeni.
 */
function CalcOutput({ id, field, res, uiLang, describedBy, zero = false, t }) {
  // Adet alanı (anomali konularından toplam, 2026-12-25) sayı olarak, diğerleri yüzde / evet-hayır
  const shown = res.status !== 'OK' ? '—'
    : field.type === 'yesno' ? (res.value ? t('te.yes') : t('te.no'))
      : field.type === 'number' ? formatNumber(res.value, uiLang) : formatPercent(res.value, uiLang)
  const zeroId = zero ? `${id}-z` : undefined
  return (
    <div className="flex min-h-9 min-w-0 flex-wrap items-center gap-2 rounded-md border border-dashed bg-muted/40 px-3 py-1.5 pointer-coarse:min-h-10"
      data-slot="te-calc" data-status={res.status}>
      <output id={id} aria-describedby={[describedBy, zeroId].filter(Boolean).join(' ') || undefined}
        className="text-base font-semibold tabular-nums">{shown}</output>
      {zero && <ZeroOkMark id={zeroId} className="size-4" />}
      <Badge variant="secondary" className="rounded-md overflow-visible">{t('te.calc.auto')}</Badge>
    </div>
  )
}

/** Anomali konularından toplamın notu: kaç konu toplandı, hangi konunun adedi eksik, neden elle girilir. */
function issueSumNoteText(res, t) {
  switch (res.status) {
    case 'OK': return t(res.count === 1 ? 'te.calc.issueSum.one' : 'te.calc.issueSum', res.count)
    case 'MISSING': {
      const names = (res.missingTopics || []).map((x) => x.title || t('te.iss.topicN', x.index))
      return t('te.calc.issueSumMissing', names.length ? names.join(', ') : (res.missing || []).join(', '))
    }
    case 'RANGE': return t('te.calc.range')
    default: return t(res.reason === 'no_question' ? 'te.calc.issueSumNoQuestion' : 'te.calc.issueSumManual')
  }
}

/** Hesabın açıklaması (formül) ya da neden boş / elle olduğu — alan adları raporun şablon diliyle çözülür. */
function calcNoteText(field, res, label, previous, t, compare = null) {
  const c = field.calc
  if (c?.kind === 'issue_sum') return issueSumNoteText(res, t)
  const period = periodLabel(previous, t)
  switch (res.status) {
    case 'OK':
      if (c.kind === 'ratio') {
        return c.minus ? t('te.calc.formulaMinus', label(c.num), label(c.minus), label(c.den)) : t('te.calc.formula', label(c.num), label(c.den))
      }
      // Hedef karşılaştırması (2026-10-17, 4b): hedef ve yön — hedefe eşit tutturuldu sayılır (kullanıcı kararı)
      if (c.kind === 'compare') {
        return t('te.calc.formulaCompare', label(c.of), compare?.target ?? '—', t(compare?.lower ? 'te.calc.compareLower' : 'te.calc.compareHigher'))
      }
      return t('te.calc.formulaChange', label(c.of), period)
    case 'MISSING': return t('te.calc.missing', res.missing.map(label).join(', '))
    case 'ZERO': return c.kind === 'ratio' ? t('te.calc.zero', label(c.den)) : t('te.calc.zeroPrev', label(c.of), period)
    case 'NEGATIVE': return t('te.calc.negative', label(c.minus), label(c.num))
    case 'EQUAL': return t('te.calc.equal', label(c.of))
    case 'RANGE': return t('te.calc.range')
    case 'MANUAL': return t('te.calc.manual', label(c.of))
    default: return c.kind === 'compare' ? t('te.calc.noTarget', label(c.of)) : t('te.calc.badRef')
  }
}

/** Önceki ayın değeri + değişim ipucu (gösterim — alanı doldurmaz). */
function PreviousHint({ field, prev, cur, previous, uiLang, t }) {
  if (prev == null) return null
  const yesNo = (b) => (b ? t('te.yes') : t('te.no'))
  // Geçen ayın değeri geçen ayın KENDİ yazımıyla (2026-10-18: o ay "4,4G" girildiyse "4,4G")
  const shown = formatValue(field, prev, uiLang, yesNo, previous?.units?.[field.id] ?? null)
  let delta = null
  if (field.type === 'number' && cur != null) {
    const c = changePercent(prev, cur)
    if (c != null) delta = t('te.prev.changePct', `${c > 0 ? '+' : ''}${formatPercent(Math.round(c * 100) / 100, uiLang)}`)
  } else if (field.type === 'percent' && cur != null) {
    const d = Math.round((Number(cur) - Number(prev)) * 10000) / 10000
    delta = t('te.prev.changePts', `${d > 0 ? '+' : ''}${formatNumber(d, uiLang)}`)
  }
  return (
    <p className="text-xs text-muted-foreground [overflow-wrap:anywhere]" data-slot="te-prev">
      {t('te.prev.value', periodLabel(previous, t), shown)}{delta ? ` · ${delta}` : ''}
    </p>
  )
}

/**
 * B2 (2026-11-20) — birim / büyüklük sorusu: bu ayın değeri geçen ayınkinin ≥ 10 katı ya da ≤ 1/10'u (ikisi de sıfırdan
 * farklı). Soru biçiminde, kaydı engellemez; değerler kendi yazımlarıyla ("4,4M", "44M"). Hesaplanan alan sorulmaz.
 *
 * Onay (2026-12-25, kullanıcı isteği: "onaylanacak bir yer yok, eksik yer var gibi gösteriyor"): "Evet, doğru" soruyu
 * kapatır — taslağa `scale_ok[alan] = "<bu ay>|<geçen ay>"` yazılır, hazırlık bu soruyu artık saymaz; yerine sakin bir
 * "Onaylandı" satırı ve "Onayı geri al". Değer (ya da geçen ayın değeri) değişince onay tutmaz, soru geri gelir. Salt
 * okunur görünümde ve onay sürecinde kilitli raporda düğme yoktur (soru ya da onay satırı yalnız okunur). `id` yalnız
 * metne bağlıdır: girişin açıklaması soruyu / onayı okur, düğme adını değil.
 */
function ScaleHint({ id, field, cur, prev, curUnit, prevUnit, uiLang, t, label, scaleOk, readOnly, onScaleOk }) {
  const w = scaleWarning(field, cur, prev)
  if (!w) return null
  const yesNo = (b) => (b ? t('te.yes') : t('te.no'))
  const prevText = formatValue(field, prev, uiLang, yesNo, prevUnit)
  const curText = formatValue(field, cur, uiLang, yesNo, curUnit)
  const canAct = !readOnly && typeof onScaleOk === 'function'
  if (scaleConfirmed(field.id, cur, prev, scaleOk)) {
    return (
      <div className="flex min-w-0 flex-wrap items-center gap-x-2 gap-y-0.5" data-slot="te-scale" data-state="confirmed">
        <p id={id} className="m-0 flex min-w-0 items-start gap-1.5 text-xs text-muted-foreground [overflow-wrap:anywhere]"
          data-slot="te-scale-confirmed">
          <CircleCheck aria-hidden="true" className="mt-px size-3.5 shrink-0" />
          <span>{t('te.ready.scaleConfirmed', prevText, curText)}</span>
        </p>
        {canAct && (
          <Button type="button" variant="link" size="xs" data-slot="te-scale-unconfirm"
            className="h-auto min-h-6 whitespace-normal px-1 text-left text-xs pointer-coarse:min-h-10"
            onClick={() => onScaleOk(field.id, null)}>
            {t('te.ready.scaleUnconfirm')}
          </Button>
        )}
      </div>
    )
  }
  return (
    <div className="flex min-w-0 flex-col gap-1.5 rounded-md border border-warning/60 bg-warning/10 px-2 py-1.5" data-slot="te-scale"
      data-state="ask">
      <p id={id} className="m-0 flex items-start gap-1.5 text-xs [overflow-wrap:anywhere]" data-slot="te-scale-warn" data-dir={w.dir}>
        <TriangleAlert aria-hidden="true" className="mt-px size-3.5 shrink-0 text-warning" />
        <span>{t('te.ready.scale', prevText, curText)}</span>
      </p>
      {canAct && (
        <Button type="button" variant="outline" size="sm" data-slot="te-scale-confirm"
          aria-label={t('te.ready.scaleConfirmAria', label)}
          className="h-auto min-h-8 self-start whitespace-normal text-left pointer-coarse:min-h-10"
          onClick={() => onScaleOk(field.id, scaleOkValue(calcNumber(cur), calcNumber(prev)))}>
          <CircleCheck aria-hidden="true" />
          {t('te.ready.scaleConfirm')}
        </Button>
      )}
    </div>
  )
}

/**
 * Gösterge ALANI (2026-10-17: MetricsBlock'tan ayrıldı — özet kartına gömülü bölümler de aynı alanı çizer): etiket +
 * kopyalama, giriş (sayı / yüzde kısaltmalı, evet/hayır, kısa metin, biçimli uzun açıklama) ya da otomatik hesabın
 * çıktısı, hesap notu, bu adetten türeyen oranlar, ipucu, muafiyet notu, geçen ayın değeri ve alan hatası.
 * `templateFields`: şablonun bütün alanları (formül adları, türeyen oranlar, bağlı alan sayısı).
 */
/**
 * Kesinti cevabı konularla çelişiyor (2026-10-18 bütünleştirme incelemesi): "Dönemde kesinti oldu mu?" Hayır, ama `count` anomali
 * konusu kesinti kaynaklı işaretli — bilgi bandı (rapor ikisini de yazıldığı gibi basar; kayıt engellenmez). Kesinti
 * alanının yanında ve özet kartında.
 */
export function OutageConflictBanner({ count, label, where }) {
  const t = useT()
  if (!count) return null
  return (
    <div data-slot="te-outage-conflict" data-where={where} data-count={count} className="min-w-0">
      <AlertBanner tone="info" title={t('te.outageConflict.title')}>
        {t(count === 1 ? 'te.outageConflict.bodyOne' : 'te.outageConflict.body', label, count)}
      </AlertBanner>
    </div>
  )
}

export function MetricField({ field: f, values, resolve, uiLang, previous, readOnly, errors, onField, onFieldError, templateFields,
  calc = null, onTarget = null, outageConflict = 0, onScaleOk = null }) {
  const t = useT()
  const all = templateFields || []
  const labelOf = (fid) => resolve(all.find((x) => x.id === fid)?.label || fid)
  const exemptCount = f.type === 'yesno' && values.fields[f.id] === false ? all.filter((x) => x.skip_if_no === f.id).length : 0
  const id = `te-v-${f.id}`
  const err = errors[`values.${f.id}`]
  const hintId = f.hint ? `${id}-h` : undefined
  const errId = err ? `${id}-e` : undefined
  // Otomatik hesap (2026-10-16): formül kullanılabiliyorsa alan SORULMAZ, çıktısı gösterilir; kullanılamıyorsa (geçen
  // ayın raporu yok, formüldeki alan yok) elle girilir — ikisinde de altında açıklama
  const res = calc?.[f.id] || null
  const computed = !!res && !CALC_MANUAL.has(res.status)
  const noteId = res ? `${id}-c` : undefined
  const v = computed ? (res.status === 'OK' ? res.value : null) : values.fields[f.id]
  // Birim sorusu (B2) girişin açıklamasına bağlanır: ekran okuyucu alanda sorar (inceleme 2026-11-20)
  const scaleId = !computed && scaleWarning(f, v, previous?.fields?.[f.id]) ? `${id}-s` : undefined
  const describedBy = [hintId, noteId, scaleId, errId].filter(Boolean).join(' ') || undefined
  // Hedef karşılaştırması (2026-10-17, 4b): notta hedef ve yön; raporun o aya özel hedefi yalnız şablonda hedefi olan
  // yüzde alanında sorulur (boş = şablon hedefi; yazılan hedef geçmişte görünür)
  const cmpOf = f.calc?.kind === 'compare' ? all.find((x) => x.id === f.calc.of) || null : null
  const cmpTarget = cmpOf ? effectiveTarget(cmpOf, values.targets) : null
  const compareInfo = cmpOf ? { target: cmpTarget == null ? '—' : formatPercent(cmpTarget, uiLang), lower: effectiveBetter(cmpOf) === 'lower' } : null
  const hasTarget = f.type === 'percent' && calcNumber(f.target) != null
  const targetErr = errors[`targets.${f.id}`]
  let control
  if (computed) {
    control = <CalcOutput id={id} field={f} res={res} uiLang={uiLang} describedBy={describedBy} t={t}
      zero={res.status === 'OK' && zeroOk(f, res.value, all)} />
  } else if (f.type === 'number' || f.type === 'percent') {
    control = (
      <NumberInput id={id} value={v ?? null} lang={uiLang} percent={f.type === 'percent'} negative={f.type === 'percent'}
        disabled={readOnly} describedBy={describedBy} invalid={err ? true : undefined}
        unit={f.type === 'number' ? values.units?.[f.id] ?? null : null} zero={zeroOk(f, v, all)}
        onChange={(n, exp) => onField(f.id, n, exp)} onError={(k) => onFieldError(`values.${f.id}`, k ? t(k) : null)} pendingKey={`values.${f.id}`} />
    )
  } else if (f.type === 'yesno') {
    control = (
      <ToggleGroup id={id} type="single" variant="outline" disabled={readOnly} value={v === true ? 'yes' : v === false ? 'no' : ''}
        aria-describedby={describedBy} aria-label={resolve(f.label)}
        onValueChange={(x) => onField(f.id, x === 'yes' ? true : x === 'no' ? false : null)}>
        <ToggleGroupItem value="yes" className="px-4 pointer-coarse:min-h-10">{t('te.yes')}</ToggleGroupItem>
        <ToggleGroupItem value="no" className="px-4 pointer-coarse:min-h-10">{t('te.no')}</ToggleGroupItem>
      </ToggleGroup>
    )
  } else if (f.type === 'text') {
    control = (
      <Input id={id} className="pointer-coarse:h-10" value={v ?? ''} disabled={readOnly} maxLength={LIMITS.shortText} aria-describedby={describedBy}
        aria-invalid={err ? true : undefined}
        onChange={(e) => onField(f.id, e.target.value === '' ? null : e.target.value)} />
    )
  } else {
    control = (
      <RichTextarea id={id} value={v ?? ''} disabled={readOnly} rows={3} maxLength={LIMITS.longText} describedBy={describedBy}
        invalid={err ? true : undefined} label={resolve(f.label)} onChange={(x) => onField(f.id, x === '' ? null : x)} />
    )
  }
  return (
    <div className={cn('flex min-w-0 flex-col gap-1.5', f.type === 'textarea' && 'sm:col-span-2 lg:col-span-3')}
      data-field={`values.${f.id}`} data-slot="te-value">
      <div data-slot="te-copy-row" className="text-sm leading-snug [overflow-wrap:anywhere]">
        <label htmlFor={f.type === 'yesno' && !computed ? undefined : id} id={`${id}-l`} className="inline text-sm font-semibold leading-snug">
          {resolve(f.label)}
        </label>
        <CopyTextButton text={resolve(f.label)} />
      </div>
      {control}
      {f.id === OUTAGE_FIELD && f.type === 'yesno' && (
        <OutageConflictBanner count={outageConflict} label={resolve(f.label)} where="field" />
      )}
      {res && (
        <p id={noteId} className="text-xs text-muted-foreground [overflow-wrap:anywhere]" data-slot="te-calc-note" data-status={res.status}>
          {calcNoteText(f, res, labelOf, previous, t, compareInfo)}
        </p>
      )}
      {hasTarget && (
        <div className="flex min-w-0 flex-col gap-1 rounded-md border border-dashed p-2" data-slot="te-target" data-field={`targets.${f.id}`}>
          <label htmlFor={`${id}-t`} className="text-xs font-medium text-muted-foreground">{t('te.target.month')}</label>
          <NumberInput id={`${id}-t`} value={values.targets?.[f.id] ?? null} lang={uiLang} percent disabled={readOnly || !onTarget}
            describedBy={[`${id}-th`, targetErr ? `${id}-te` : null].filter(Boolean).join(' ')} invalid={targetErr ? true : undefined}
            pendingKey={`targets.${f.id}`}
            onChange={(n) => {
              // Sunucu kuralı alanın altında (inceleme 2026-10-17): %0–100 dışı hedef taslağa yazılmaz, hata hemen görünür
              if (n != null && n > 100) { onFieldError(`targets.${f.id}`, t('te.err.targetRange')); return }
              onFieldError(`targets.${f.id}`, null)
              onTarget?.(f.id, n)
            }}
            onError={(k) => onFieldError(`targets.${f.id}`, k ? t(k) : null)} />
          <p id={`${id}-th`} className="text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('te.target.hint', formatPercent(f.target, uiLang))}</p>
          {targetErr && <p id={`${id}-te`} className="text-sm text-destructive" role="alert">{targetErr}</p>}
        </div>
      )}
      {/* Bu adetten türeyen oranlar girişin hemen altında (2026-10-16, kullanıcı isteği: "kota / map yapılmamış hata adedi
          girişinde yüzde de görünsün") — canlı, oran bölümüyle aynı sonuç */}
      {f.type === 'number' && derivedRates(all, f.id)
        .filter((d) => !fieldExempt(d, values.fields) && calc?.[d.id] && !CALC_MANUAL.has(calc[d.id].status))
        .map((d) => {
          const r = calc[d.id]
          return (
            <p key={d.id} className="text-xs text-muted-foreground [overflow-wrap:anywhere]" data-slot="te-calc-derived" data-rate={d.id}>
              {resolve(d.label)}: <span className="font-semibold text-foreground tabular-nums">
                {r.status === 'OK' ? formatPercent(r.value, uiLang) : '—'}
              </span>
            </p>
          )
        })}
      {f.hint && <p id={hintId} className="text-xs text-muted-foreground [overflow-wrap:anywhere]">{resolve(f.hint)}</p>}
      {exemptCount > 0 && (
        <p className="text-xs text-muted-foreground [overflow-wrap:anywhere]" data-slot="te-exempt-note" role="status">
          {t('te.exemptNote', exemptCount)}
        </p>
      )}
      <PreviousHint field={f} prev={previous?.fields?.[f.id]} cur={v} previous={previous} uiLang={uiLang} t={t} />
      {/* Gözden geçirme (B): alanı son değiştiren — bağlamdan okur, bilinmiyorsa çizilmez (memo imzası değişmez) */}
      {!computed && <FieldAuthorLine k={`f:${f.id}`} />}
      {!computed && (
        <ScaleHint id={scaleId} field={f} cur={v} prev={previous?.fields?.[f.id]} curUnit={values.units?.[f.id] ?? null}
          prevUnit={previous?.units?.[f.id] ?? null} uiLang={uiLang} t={t} label={resolve(f.label)} scaleOk={values.scale_ok}
          readOnly={readOnly} onScaleOk={onScaleOk} />
      )}
      {err && <p id={errId} className="text-sm text-destructive" role="alert">{err}</p>}
    </div>
  )
}

/**
 * Alanın çizimini etkileyen DEĞERLER (2026-11-17 performans): kendi değeri / üssü / hedefi, karşılaştırma hedefi, hataları,
 * otomatik hesabı ve (adet alanında) türeyen oranlar. Bölüm her tuşta çizilir; yalnız bunları değişen alan yeniden çizilir.
 * Yeni bir `values` / `errors` / `calc` okuması MetricField'a eklenirse buraya da eklenmeli (kilit: TechErrorMetricFieldMemo.test.jsx).
 */
function metricFieldSig(p) {
  const f = p.field
  const id = f.id
  const v = p.values || {}
  const c = p.calc
  const cmp = f.calc?.kind === 'compare' ? f.calc.of : null
  const derived = f.type === 'number'
    ? derivedRates(p.templateFields || [], id).map((d) => [d.id, fieldExempt(d, v.fields), c?.[d.id] ?? null])
    : null
  return JSON.stringify([v.fields?.[id] ?? null, v.units?.[id] ?? null, v.targets?.[id] ?? null, cmp ? v.targets?.[cmp] ?? null : null,
    p.errors?.[`values.${id}`] ?? null, p.errors?.[`targets.${id}`] ?? null, c?.[id] ?? null, derived, v.scale_ok?.[id] ?? null])
}
const METRIC_FIELD_REF_PROPS = ['field', 'resolve', 'uiLang', 'previous', 'readOnly', 'onField', 'onFieldError', 'templateFields',
  'onTarget', 'outageConflict', 'onScaleOk']
export function sameMetricFieldProps(a, b) {
  for (const k of METRIC_FIELD_REF_PROPS) if (a[k] !== b[k]) return false
  return metricFieldSig(a) === metricFieldSig(b)
}
const MetricFieldMemo = memo(MetricField, sameMetricFieldProps)

/**
 * Bir gösterge bölümünün alanları: kısa alanlar ızgarada (telefonda tek, 640+ iki, 1024+ üç kolon), uzun açıklamalar tam
 * satır. "Hayır" cevabıyla muaf alanlar çizilmez; bölümün bütün alanları muafsa `te.sectionExempt` notu (PDF'te bölüm
 * hiç basılmaz). `columns`: kısa alan ızgarasının en çok kolonu (özet kartının içinde 2 — kart dar kalabilir).
 */
export function MetricFieldsGrid({ section, values, templateFields, columns = 3, ...rest }) {
  const t = useT()
  // Bağlı evet/hayır sorusu "Hayır" olan alan MUAF: sorulmaz (PDF'e de girmez)
  const fields = (section.fields || []).filter((f) => !fieldExempt(f, values.fields))
  if (fields.length === 0) {
    return <p className="m-0 text-sm text-muted-foreground" data-slot="te-section-exempt">{t('te.sectionExempt')}</p>
  }
  const all = templateFields || section.fields || []
  const compact = fields.filter((f) => f.type !== 'textarea')
  const long = fields.filter((f) => f.type === 'textarea')
  const one = (f) => <MetricFieldMemo key={f.id} field={f} values={values} templateFields={all} {...rest} />
  return (
    <>
      {compact.length > 0 && (
        <div className={cn('grid gap-4 sm:grid-cols-2', columns > 2 && 'lg:grid-cols-3')}>{compact.map(one)}</div>
      )}
      {long.length > 0 && <div className="grid gap-4">{long.map(one)}</div>}
    </>
  )
}

function MetricsBlockImpl({ section, values, resolve, uiLang, previous, readOnly, errors, onField, onFieldError, templateFields,
  calc = null, onTarget = null, outageConflict = 0, onScaleOk = null }) {
  return (
    <SectionShell title={resolve(section.title)} slot="te-metrics" sectionId={section.id}>
      <MetricFieldsGrid section={section} values={values} resolve={resolve} uiLang={uiLang} previous={previous} readOnly={readOnly}
        errors={errors} onField={onField} onFieldError={onFieldError} templateFields={templateFields} calc={calc} onTarget={onTarget}
        outageConflict={outageConflict} onScaleOk={onScaleOk} />
    </SectionShell>
  )
}

/** İstemcinin anomali sayı alanı hata anahtarı: bölüm + konu kimliği + alan (sıradan bağımsız). */
export function issueErrorKey(sectionId, issueId, key) {
  return `issue:${sectionId}:${issueId}:${key}`
}

function TextBlockImpl({ section, values, resolve, resolveText, readOnly, errors, onText }) {
  const t = useT()
  const stored = values.texts[section.id]
  // Varsayılan gövde metin sınırıyla çözülür (başlık sınırıyla değil — PDF ile aynı metin)
  const text = stored != null ? stored : (resolveText || resolve)(section.text || '')
  const err = errors[`text.${section.id}`]
  return (
    <SectionShell title={resolve(section.title)} slot="te-text" sectionId={section.id}>
      <div className="flex flex-col gap-1.5" data-field={`text.${section.id}`}>
        <label htmlFor={`te-t-${section.id}`} className="sr-only">{resolve(section.title)}</label>
        <RichTextarea id={`te-t-${section.id}`} rows={3} value={text} disabled={readOnly} maxLength={MAX_RESOLVED_TEXT}
          label={resolve(section.title)} invalid={err ? true : undefined} describedBy={err ? `te-t-${section.id}-e` : undefined}
          onChange={(x) => onText(section.id, x)} />
        <p className="text-xs text-muted-foreground">{t('te.textHint')}</p>
        {err && <p id={`te-t-${section.id}-e`} className="text-sm text-destructive" role="alert">{err}</p>}
      </div>
    </SectionShell>
  )
}

/** Değer alanına götürür: kaydırır ve alanın ilk odaklanabilir öğesine odaklar (özetin "beklenen" bağlantıları). */
function focusValueField(fieldId) {
  if (typeof document === 'undefined') return
  const el = document.querySelector(`[data-field="values.${fieldId}"]`)
  if (!el) return
  try {
    const reduce = window.matchMedia?.('(prefers-reduced-motion: reduce)')?.matches
    el.scrollIntoView?.({ block: 'center', behavior: reduce ? 'auto' : 'smooth' })
  } catch { /* jsdom */ }
  // Önce giriş öğesi (bir seçici listesi belge sırasındaki İLK eşleşmeyi döndürür: biçim araç çubuğunun "Kalın"
  // düğmesi metin kutusundan önce gelir); düğme yalnız başka bir şey yoksa
  const target = el.querySelector('input:not([type="hidden"]), textarea:not(.hidden), [role="radio"]') || el.querySelector('button')
  try { target?.focus?.({ preventScroll: true }) } catch { /* odaklanamaz */ }
}

/**
 * YÖNETİCİ ÖZETİ (2026-10-14): şablondaki cümle kalıpları girilen rakamlarla CANLI dolar (PDF ve e-postadaki metnin
 * aynısı). Rakamı girilmemiş cümle özete girmez; altta "henüz girmeyen cümleler" listesi her cümlenin beklediği
 * rakamı BAĞLANTI olarak verir (tıklayınca o alana gider). Şablondan silinmiş bir alana bağlı cümle ayrıca uyarılır;
 * "Hayır" cevabıyla muaf rakamın cümlesi bilerek düşer. "Metni elle düzenle" otomatik metni düzenlenebilir kopyaya
 * çevirir; elle düzenlenirken güncel otomatik metin açılır kutuda görülür (farklıysa söylenir); "Otomatik metne dön"
 * kopyayı siler (onayla). Boş bırakılan elle metin kayıtta otomatiğe döner (özet kilitlenmez).
 */
function SummaryBlockImpl({ section, template, values, channelName, year, month, resolve, readOnly, errors, onText, onClearText,
  embedded = [], fieldValues = null, uiLang, previous, onField, onFieldError, templateFields, calc = null, onTarget = null,
  outageConflict = 0, onScaleOk = null }) {
  const t = useT()
  const { showConfirm } = useDialog()
  // Kesinti cevabı konularla çelişiyorsa (Hayır + kesinti kaynaklı konu) özet metni "kesinti yaşanmamıştır" der — kartta bant;
  // kesinti alanı bu kartın içindeyse bant alanın yanında (aynı kartta iki kez değil)
  const outageField = outageConflict > 0 ? allFields(template).find((x) => x.id === OUTAGE_FIELD) : null
  const outageInCard = !!outageField && embedded.some((e) => (e.fields || []).some((x) => x.id === OUTAGE_FIELD))
  const outageInText = !!outageField && (section.lines || []).some((l) => summaryRefs(l).some((r) => r.id === OUTAGE_FIELD))
  const override = values.texts[section.id]
  const manual = override != null
  // Geçen ayın değerleri ve raporun o aya özel hedefleri (2026-10-17, 4b): fark / hedef cümleleri ve renkli kutucuklar
  const prevFields = previous?.fields || null
  const targets = values.targets || null
  // Kısaltmayla girilmiş sayılar (2026-10-18): özet ve kutucuklar PDF'teki gibi "4,4G"
  const units = values.units || null
  const auto = summaryAutoText(section, template, values.fields, channelName, year, month, prevFields, targets, units)
  // Önizleme PDF'teki gibi bloklardan: gömülü bölümlerin açıklamaları ilgili cümlenin altında (2026-10-17)
  const blocks = manual ? null : summaryBlocks(template, section, values.fields, values.texts, channelName, year, month, prevFields, targets, units)
  const status = summaryLineStatus(section, template, values.fields, prevFields, targets)
  const tiles = summaryTiles(template, section, values.fields, targets, prevFields, channelName, year, month, units)
  const pending = status.filter((x) => x.state === 'missing')
  const broken = status.filter((x) => x.state === 'broken')
  const err = errors[`text.${section.id}`]
  const id = `te-sum-${section.id}`
  const resolveLine = (x) => resolveTextPlaceholders(x, channelName, year, month, template?.lang)
  const decorateRef = (kind, label) => t(`te.tpl.refKind.${kind}`, label)
  const editBtn = useRef(null)
  const [focusEdit, setFocusEdit] = useState(false)
  // Metin kutusu YALNIZ "Elle düzenle" tıklanınca odak alır — elle düzenlenmiş özeti olan rapor açılınca, taslak geri
  // yüklenince ya da şablon uygulanınca odak çalınmaz (inceleme 2026-10-14: telefonda klavye açılıyordu)
  const [justEdited, setJustEdited] = useState(false)
  useEffect(() => {
    if (focusEdit && !manual) { editBtn.current?.focus(); setFocusEdit(false) }
  }, [focusEdit, manual])
  useEffect(() => {
    if (justEdited && manual) setJustEdited(false)
  }, [justEdited, manual])
  const differs = manual && !richBlank(override) && override !== auto
  const errId = err ? `${id}-e` : undefined
  return (
    <SectionShell title={resolve(section.title)} slot="te-summary" sectionId={section.id} hint={t('te.sum.hint')}>
      <div className="flex flex-wrap items-center justify-between gap-2">
        <Badge variant={manual ? 'outline' : 'secondary'} className="rounded-md overflow-visible" data-slot="te-sum-mode">
          {manual ? <PenLine aria-hidden="true" /> : <Wand2 aria-hidden="true" />}
          {manual ? t('te.sum.manual') : t('te.sum.auto')}
        </Badge>
        {!readOnly && (manual ? (
          <Button type="button" size="sm" variant="outline" className="pointer-coarse:min-h-10" data-slot="te-sum-auto"
            onClick={async () => {
              // Kaybolacak bir şey yoksa (boş ya da otomatik metnin aynısı) onay sorulmaz
              const ok = richBlank(override) || override === auto || await showConfirm({ title: t('te.sum.backToAutoTitle'),
                message: t('te.sum.backToAutoBody'), variant: 'warning', confirmText: t('te.sum.backToAuto'), cancelText: t('te.cancel') })
              if (ok) { onClearText(section.id); setFocusEdit(true) }
            }}>
            <Wand2 aria-hidden="true" /> {t('te.sum.backToAuto')}
          </Button>
        ) : (
          <Button ref={editBtn} type="button" size="sm" variant="outline" className="pointer-coarse:min-h-10" data-slot="te-sum-edit"
            onClick={() => { setJustEdited(true); onText(section.id, auto) }}>
            <PenLine aria-hidden="true" /> {t('te.sum.edit')}
          </Button>
        ))}
      </div>
      <SummaryTiles tiles={tiles} t={t} />
      {manual ? (
        <div className="flex flex-col gap-1.5" data-field={`text.${section.id}`}>
          <label htmlFor={id} className="sr-only">{resolve(section.title)}</label>
          {!readOnly && <p className="m-0 text-sm text-muted-foreground" data-slot="te-sum-manual-note">{t('te.sum.manualNote')}</p>}
          {/* Gömülü bölüm varken (2026-10-17): elle metne söylenmemiş değer eklenmez, notlar yine altına gelir — kullanıcı bilsin */}
          {!readOnly && embedded.length > 0 && (
            <p className="m-0 text-sm text-muted-foreground" data-slot="te-sum-manual-embedded">{t('te.sum.manualEmbedded')}</p>
          )}
          <RichTextarea id={id} rows={6} value={override} disabled={readOnly} maxLength={MAX_RESOLVED_TEXT} autoFocus={justEdited}
            label={resolve(section.title)} invalid={err ? true : undefined} describedBy={errId} onChange={(x) => onText(section.id, x)} />
          {!readOnly && richBlank(override) && <p className="m-0 text-sm text-muted-foreground" role="status">{t('te.sum.blankNote')}</p>}
          {err && <p id={errId} className="m-0 text-sm text-destructive" role="alert">{err}</p>}
          {!readOnly && (
            <Collapsible className="rounded-lg border" data-slot="te-sum-current">
              <CollapsibleTrigger asChild>
                <Button type="button" variant="ghost" size="sm"
                  className="group h-auto w-full justify-between whitespace-normal px-3 py-2 text-left pointer-coarse:min-h-10">
                  <span className="min-w-0">
                    {t('te.sum.currentAuto')}
                    {differs && <span className="block text-xs font-normal text-amber-800 dark:text-amber-300">{t('te.sum.currentDiffers')}</span>}
                  </span>
                  <ChevronDown aria-hidden="true" className="shrink-0 transition-transform group-data-[state=open]:rotate-180 motion-reduce:transition-none" />
                </Button>
              </CollapsibleTrigger>
              <CollapsibleContent className="border-t px-3 py-2 text-sm">
                {auto ? <RichText text={auto} /> : <p className="m-0 text-muted-foreground">{t('te.sum.empty')}</p>}
              </CollapsibleContent>
            </Collapsible>
          )}
        </div>
      ) : blocks.length === 1 && blocks[0].kind === 'text' ? (
        <RichText text={blocks[0].text} className="rounded-lg border bg-muted/30 p-3 text-base sm:p-4" slot="te-sum-text" />
      ) : blocks.length > 0 ? (
        <SummaryPreview blocks={blocks} t={t} />
      ) : (
        <p className="m-0 rounded-lg border border-dashed p-3 text-sm text-muted-foreground" data-slot="te-sum-empty">{t('te.sum.empty')}</p>
      )}
      {outageInText && !outageInCard && <OutageConflictBanner count={outageConflict} label={resolve(outageField.label)} where="summary" />}
      {!manual && pending.length > 0 && (
        <div className="flex flex-col gap-1.5" data-slot="te-sum-pending">
          <p className="m-0 text-sm font-medium">{t('te.sum.pending', pending.length)}</p>
          <ul className="m-0 flex list-none flex-col gap-2 p-0">
            {pending.map((p) => (
              <li key={p.index} className="flex gap-2 text-sm text-muted-foreground">
                <CircleDashed aria-hidden="true" className="mt-0.5 size-4 shrink-0" />
                <span className="min-w-0 [overflow-wrap:anywhere]">
                  {summaryLinePreview(p.line, template, resolve, t('te.sum.removedField'), resolveLine, decorateRef)}{' '}
                  <span className="mt-0.5 flex min-w-0 flex-wrap items-center gap-x-1 gap-y-0.5 text-xs">
                    {/* Boşluk düğümleri flex düzeninde görünmez; kopyalanan / okunan metin "Beklenen: A, B" olur */}
                    <span>{t('te.sum.needsLabel')}</span>{' '}
                    {p.missing.map((f, k) => (
                      <Fragment key={f.id}>
                      <span className="inline-flex min-w-0 max-w-full items-center">
                        {readOnly ? <span>{resolve(f.label)}</span> : (
                          // Button tabanı shrink-0: uzun alan adı sarılsın diye shrink + min-w-0 (390 px'te taşmaz)
                          <Button type="button" variant="link" size="sm" className="h-auto min-h-6 min-w-0 shrink whitespace-normal p-0 text-start text-xs [overflow-wrap:anywhere] pointer-coarse:min-h-10"
                            onClick={() => focusValueField(f.id)} aria-label={t('te.sum.goToField', resolve(f.label))}>
                            {resolve(f.label)}
                          </Button>
                        )}
                        {k < p.missing.length - 1 && <span aria-hidden="true">,</span>}
                      </span>
                      {k < p.missing.length - 1 ? ' ' : null}
                      </Fragment>
                    ))}
                    {/* Fark cümlesi geçen ayın raporunu bekler (4b): rapor yoksa cümle düşer — ne beklendiği söylenir */}
                    {p.needsPrevious && (
                      <span className="inline-flex min-w-0 max-w-full items-center" data-slot="te-sum-needs-previous">
                        {p.missing.length ? <span aria-hidden="true" className="me-1">,</span> : null}{t('te.sum.needsPrevious')}
                      </span>
                    )}
                  </span>
                </span>
              </li>
            ))}
          </ul>
        </div>
      )}
      {!manual && broken.length > 0 && (
        <div className="flex flex-col gap-1" data-slot="te-sum-broken">
          {broken.map((b) => (
            <p key={b.index} className="m-0 flex gap-2 text-xs text-amber-800 dark:text-amber-300 [overflow-wrap:anywhere]">
              <TriangleAlert aria-hidden="true" className="mt-0.5 size-3.5 shrink-0" />
              <span>{t(`te.sum.broken.${b.reason || 'removed'}`, summaryLinePreview(b.line, template, resolve, t('te.sum.removedField'), resolveLine, decorateRef))}</span>
            </p>
          ))}
        </div>
      )}
      {embedded.length > 0 && (
        // Özet kartına gömülü gösterge bölümleri (2026-10-17, kullanıcı kararı): map yapılmamış / kota hataları gibi
        // adet + açıklama burada girilir; alanlar ayrı bölümdeki gibi çalışır (kısaltma, hesap, geçen ay, hata)
        <div className="flex min-w-0 flex-col gap-3 border-t pt-4" data-slot="te-sum-embedded-list" role="group" aria-labelledby={`${id}-emb`}>
          <p id={`${id}-emb`} className="m-0 text-sm font-medium text-muted-foreground">{t('te.sum.embeddedTitle')}</p>
          {embedded.map((e) => (
            <div key={e.id} className="flex min-w-0 flex-col gap-3 rounded-lg border p-3 sm:p-4" data-slot="te-sum-embedded" data-section={e.id}>
              <div data-slot="te-copy-row" className="text-sm leading-snug [overflow-wrap:anywhere]">
                <h4 className="inline text-sm font-semibold leading-snug" data-slot="te-sum-embedded-title">{resolve(e.title)}</h4>
                <CopyTextButton text={resolve(e.title)} />
              </div>
              <MetricFieldsGrid section={e} values={fieldValues || values} resolve={resolve} uiLang={uiLang} previous={previous} readOnly={readOnly}
                errors={errors} onField={onField} onFieldError={onFieldError} templateFields={templateFields} calc={calc} columns={2}
                onTarget={onTarget} outageConflict={outageConflict} onScaleOk={onScaleOk} />
            </div>
          ))}
        </div>
      )}
    </SectionShell>
  )
}

/**
 * Kutucuk tonu → çerçeve / hafif zemin / ton simgesi (2026-12-25, yönetici sunumu yeniden tasarımı). Renk yalnız çerçeve,
 * zemin tonu ve simgede; METİN her zaman ön plan rengi (başarı jetonu açık temada metin kontrastını tutmaz). Ton adı ekran
 * okuyucuya ayrıca söylenir; bilinmeyen asla yeşil değildir. Sol renkli şerit yok (proje kuralı).
 */
const TILE_TONE = {
  good: { box: 'border-success/40 bg-success/5', icon: 'bg-success/10 text-success', Icon: CircleCheck },
  bad: { box: 'border-destructive/40 bg-destructive/5', icon: 'bg-destructive/10 text-destructive', Icon: TriangleAlert },
  neutral: { box: 'border-border bg-card', icon: 'bg-muted text-muted-foreground', Icon: Activity },
  unknown: { box: 'border-dashed border-border bg-muted/30', icon: 'bg-muted text-muted-foreground', Icon: CircleDashed },
}

/** Fark rozetinin tonu (`deltaTone`: daha iyi yöne → iyi, kötü yöne → kötü, yön yok / değişim yok → nötr). */
const DELTA_TONE = {
  good: { chip: 'bg-success/10', icon: 'text-success' },
  bad: { chip: 'bg-destructive/10', icon: 'text-destructive' },
  neutral: { chip: 'bg-muted', icon: 'text-muted-foreground' },
}

function DeltaIcon({ dir, className }) {
  if (dir === 'up') return <TrendingUp aria-hidden="true" className={className} />
  if (dir === 'down') return <TrendingDown aria-hidden="true" className={className} />
  return <Minus aria-hidden="true" className={className} />
}

/**
 * Yönetici özetinin GÖSTERGE KUTUCUKLARI (2026-10-17, 4b; kullanıcı kararı "hedef + yön"; 2026-12-25 yönetici sunumu
 * tasarımı): şablonun seçtiği en çok 6 gösterge — üstte etiket + ton simgesi, büyük değer, önceki aya göre fark rozeti
 * (yön oku + farkın iyi / kötü tonu) ve varsa hedef çipi + "tutturuldu / tutturulamadı". Ton `summaryTiles`tan gelir
 * (PDF / e-posta ile aynı kural); renk tek başına anlam taşımaz: ton adı, hedef sonucu ve fark yönü sözle de söylenir.
 * Telefonda tek, 640+ iki, 1024+ üç kolon.
 */
function SummaryTiles({ tiles, t }) {
  if (!tiles.length) return null
  return (
    <ul className="m-0 grid list-none grid-cols-1 gap-3 p-0 sm:grid-cols-2 lg:grid-cols-3" data-slot="te-tiles" aria-label={t('te.tile.title')}>
      {tiles.map((x) => {
        const tone = TILE_TONE[x.tone] || TILE_TONE.unknown
        const ToneIcon = tone.Icon
        const dTone = DELTA_TONE[x.deltaTone] || DELTA_TONE.neutral
        const unknown = !TILE_TONE[x.tone] || x.tone === 'unknown'
        return (
          <li key={x.id} className={cn('flex min-w-0 flex-col gap-3 rounded-xl border p-4 shadow-xs', tone.box)}
            data-slot="te-tile" data-tile={x.id} data-tone={x.tone}>
            <div className="flex min-w-0 items-start justify-between gap-3">
              <span className="min-w-0 text-sm font-medium leading-snug text-muted-foreground [overflow-wrap:anywhere]" data-slot="te-tile-label">
                {x.label}
              </span>
              <span className={cn('inline-flex size-8 shrink-0 items-center justify-center rounded-lg', tone.icon)} aria-hidden="true"
                data-slot="te-tile-icon">
                <ToneIcon className="size-4" />
              </span>
            </div>
            <span className={cn('flex min-w-0 flex-wrap items-center gap-x-2 text-3xl font-semibold leading-none tracking-tight tabular-nums [overflow-wrap:anywhere]',
              unknown ? 'text-muted-foreground' : 'text-foreground')} data-slot="te-tile-value">
              <span className="min-w-0 [overflow-wrap:anywhere]">{x.value}</span>
              {x.zero && <ZeroOkMark className="size-6" />}
            </span>
            {(x.delta || x.target) && (
              <span className="flex min-w-0 flex-col gap-2 text-xs" data-slot="te-tile-sub">
                {x.delta && (
                  <span className="flex min-w-0 flex-wrap items-center gap-x-2 gap-y-1">
                    <span className={cn('inline-flex min-w-0 items-center gap-1 rounded-md px-1.5 py-0.5 font-medium tabular-nums text-foreground [overflow-wrap:anywhere]', dTone.chip)}
                      data-slot="te-tile-delta" data-delta-tone={x.deltaTone || 'neutral'} data-dir={x.dir || 'flat'}>
                      <DeltaIcon dir={x.dir} className={cn('size-3.5 shrink-0', dTone.icon)} />
                      <span className="min-w-0 [overflow-wrap:anywhere]">{x.delta}</span>
                    </span>
                    <span className="text-muted-foreground">{t('te.tile.prev')}</span>
                  </span>
                )}
                {x.target && (
                  <span className="flex min-w-0 flex-wrap items-center gap-x-2 gap-y-1">
                    <span className="inline-flex min-w-0 items-center gap-1 rounded-md border border-border bg-background/60 px-1.5 py-0.5 text-muted-foreground [overflow-wrap:anywhere]"
                      data-slot="te-tile-target">
                      <Target aria-hidden="true" className="size-3.5 shrink-0" />
                      <span className="min-w-0 [overflow-wrap:anywhere]">{t('te.tile.target', x.target)}</span>
                    </span>
                    {x.met === true && (
                      <span className="inline-flex items-center gap-1 font-medium text-foreground" data-slot="te-tile-met" data-met="true">
                        <Check aria-hidden="true" className="size-3.5 shrink-0 text-success" />
                        {t('te.tile.met')}
                      </span>
                    )}
                    {x.met === false && (
                      <span className="inline-flex items-center gap-1 font-medium text-foreground" data-slot="te-tile-met" data-met="false">
                        <X aria-hidden="true" className="size-3.5 shrink-0 text-destructive" />
                        {t('te.tile.missed')}
                      </span>
                    )}
                  </span>
                )}
              </span>
            )}
            <span className="sr-only">{t(`te.tile.tone.${x.tone}`)}</span>
          </li>
        )
      })}
    </ul>
  )
}

/**
 * Özetin önizlemesi, PDF'teki sırayla: metin parçaları ve gömülü bölümlerin açıklamaları (küçük kalın "Açıklama"
 * etiketi + biçimli metin, hafif içeriden — renkli şerit yok). Tek metin bloğu (gömülü bölüm yok) bu bileşeni kullanmaz.
 */
function SummaryPreview({ blocks, t }) {
  return (
    <div className="flex min-w-0 flex-col gap-3 rounded-lg border bg-muted/30 p-3 text-base sm:p-4" data-slot="te-sum-text">
      {blocks.map((b, i) => (b.kind === 'text' ? (
        <RichText key={i} text={b.text} slot="te-sum-part" />
      ) : (
        <div key={i} className="flex min-w-0 flex-col gap-0.5 ps-3 text-[0.95rem]" data-slot="te-sum-note" data-note-field={b.field}>
          {/* Notun başlığı alanın adıdır (inceleme 2026-10-17: ekip herhangi bir bölümü gömebilir — sabit "Açıklama" iki
              notu ayırt ettirmiyordu); ad boşsa "Açıklama" */}
          <span className="text-xs font-semibold text-muted-foreground [overflow-wrap:anywhere]">{b.label || t('te.sum.note')}</span>
          <RichText text={b.text} />
        </div>
      )))}
    </div>
  )
}

/**
 * TABLO bölümü (2026-10-14, ör. SLA erişilebilirlik tablosu): satırlar ve sütunlar şablondan; grup satırı kalın ve
 * zeminli, altındaki satırlar (yalnız tabloda grup satırı varsa) içeriden başlar. Kap tablonun en az genişliğine
 * (`tableMinWidth`: sütun sayısı ve türünden) yetiyorsa gerçek tablo, yetmiyorsa her satır bir kart — on sütunlu bir
 * tablo dar ekranda 45 px'lik kutulara sıkışmaz. Her hücrenin adı "Satır — Sütun"dur (iki görünümde de). Hata
 * hücrenin altında; anahtar sunucununkiyle aynı (`tables.<bölüm>.<satır>.<sütun>`).
 */
function TableBlockImpl({ section, values, resolve, uiLang, tplLang, readOnly, errors, onCell, onFieldError }) {
  const t = useT()
  const [ref, width] = useElementWidth()
  const cols = section.columns || []
  const rows = section.rows || []
  const minWidth = tableMinWidth(cols)
  // Kabın kenarlığı 2 px: tablo ancak kap minWidth + 2 ise kaymadan sığar. Eşikte 24 px tampon: genişlik sınırda gidip
  // gelirken (kaydırma çubuğu, kenar çubuğu) görünüm titremez
  const fit = minWidth + 2
  const layoutRef = useRef(null)
  let cards = layoutRef.current === 'cards'
  // Genişlik 0 = ölçülemedi (kapalı bölüm, ilk çizim): son görünüm korunur — bölümü kapatıp açmak hücreleri yeniden
  // kurup yarım yazımı silmesin (2026-10-16)
  if (width > 0) cards = layoutRef.current === 'cards' ? width < fit + 24 : width < fit
  const layout = cards ? 'cards' : 'table'
  const focusedCell = useRef(null)
  useEffect(() => {
    const prev = layoutRef.current
    layoutRef.current = layout
    if (prev == null || prev === layout) return
    // Görünüm değişince hücreler yeniden kurulur: yarım kalmış (geçersiz) yazım kaybolur, onun istemci hatası da
    // kalkmalı (yoksa son geçerli değerin altında "sayı yazın" kalır ve kaydı engeller); odaklı hücreye odak döner
    for (const r of rows) for (const c of cols) onFieldError(tableCellKey(section.id, r.id, c.id), null)
    const id = focusedCell.current
    const active = typeof document !== 'undefined' ? document.activeElement : null
    if (id && typeof document !== 'undefined' && (!active || active === document.body || !active.isConnected)) {
      document.getElementById(id)?.focus?.({ preventScroll: true })
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [layout])
  const onFocusIn = (e) => { if (e.target?.id?.startsWith?.(`te-c-${section.id}-`)) focusedCell.current = e.target.id }
  // Odak başka bir öğeye geçince unutulur. Hedefsiz kayıpta yalnız hücre DOM'dan çıktıysa (görünüm değişimi) hatırlanır;
  // hücre bir sonraki karede hâlâ sayfadaysa kullanıcı boş bir yere tıkladı demektir → unutulur (yoksa sonraki bir
  // döndürme / pencere değişiminde eski hücre odağı ve telefonda klavyeyi geri alırdı; inceleme 2026-10-14)
  const onFocusOut = (e) => {
    if (e.relatedTarget) { focusedCell.current = null; return }
    const el = e.target
    requestAnimationFrame(() => {
      if (el?.isConnected && focusedCell.current === el.id && document.activeElement !== el) focusedCell.current = null
    })
  }
  // EXCEL'DEN YAPIŞTIRMA (2026-11-20, C5): sekmeli / satırlı metin odaklı hücreden başlayarak satır satır dağıtılır — sayı
  // hücresi metni YAZILMIŞ GİBİ işler (NumberInput `pasteRaw`: aynı çözümleyici, kısaltma, hata iletisi), metin hücresi
  // yazımın sınırıyla (`maxLength` gibi) alınır. Tek değer (sekme / satır sonu yok) bugünkü gibi tarayıcıya bırakılır.
  const [pasted, setPasted] = useState(null)        // { [anahtar]: { text, seq } }
  const pasteSeq = useRef(0)
  const [pasteNote, setPasteNote] = useState(null)  // { n, outside }
  const onGridPaste = (e) => {
    if (readOnly) return
    const text = e.clipboardData?.getData?.('text/plain')
    if (typeof text !== 'string' || !isGridText(text)) return
    const key = e.target?.closest?.('[data-field]')?.getAttribute?.('data-field')
    const parts = typeof key === 'string' ? key.split('.') : []
    if (parts.length !== 4 || parts[0] !== 'tables' || parts[1] !== section.id) return
    const startRow = rows.findIndex((r) => r.id === parts[2])
    const startCol = cols.findIndex((c) => c.id === parts[3])
    if (startRow < 0 || startCol < 0) return
    e.preventDefault()
    const { rows: grid, cut } = parseGrid(text)
    const plan = planTablePaste(grid, rows.map((r) => r.id), cols.map((c) => c.id), startRow, startCol)
    const colType = new Map(cols.map((c) => [c.id, c.type]))
    const raws = {}
    let truncated = 0
    for (const cell of plan.cells) {
      const k = tableCellKey(section.id, cell.rowId, cell.colId)
      if (colType.get(cell.colId) === 'text') {
        onFieldError(k, null)
        if (cell.raw.length > LIMITS.cellText) truncated++
        onCell(section.id, cell.rowId, cell.colId, cell.raw === '' ? null : cell.raw.slice(0, LIMITS.cellText))
      } else {
        raws[k] = { text: cell.raw, seq: ++pasteSeq.current }
      }
    }
    if (Object.keys(raws).length) setPasted((m) => ({ ...(m || {}), ...raws }))
    // Okunmayan kuyruk (çok uzun metin) ve sınırda kesilen metin hücreleri de söylenir — sessiz kalmaz (inceleme 2026-11-20)
    setPasteNote({ n: plan.cells.length, outside: plan.outside, cut, truncated, seq: pasteSeq.current })
  }
  // İçeriden başlama yalnız bir grup satırının ALTINDAKİ satırlar için (ilk grup satırından önceki satırlar düz)
  const afterGroup = new Set()
  let seenGroup = false
  for (const r of rows) {
    if (seenGroup && !r.group) afterGroup.add(r.id)
    if (r.group) seenGroup = true
  }
  const cell = (r, c) => {
    const key = tableCellKey(section.id, r.id, c.id)
    const id = `te-c-${section.id}-${r.id}-${c.id}`
    const err = errors[key]
    const label = t('te.tbl.cellLabel', resolve(r.label), resolve(c.label))
    const v = values.tables?.[section.id]?.[r.id]?.[c.id]
    const unit = c.type === 'number' ? values.units?.[tableUnitKey(section.id, r.id, c.id)] ?? null : null
    // Salt okunur izleyici (AUDIT vb.) değeri METİN olarak görür: kapalı giriş kutusu yarı saydamdı (≈ 3,5:1 kontrast)
    if (readOnly) {
      const shown = v == null || v === '' ? '—' : c.type === 'text' ? String(v) : formatValue({ type: c.type }, v, uiLang, null, unit)
      const control = (
        <span id={id} data-slot="te-cell-readonly"
          className={cn('block min-h-9 py-2 text-sm leading-snug [overflow-wrap:anywhere]', c.type !== 'text' && 'tabular-nums',
            c.type !== 'text' && !cards && 'text-right', (v == null || v === '') && 'text-muted-foreground')}>{shown}</span>
      )
      return { id, key, err, control }
    }
    const control = c.type === 'text' ? (
      <Input id={id} className="pointer-coarse:h-10" value={v ?? ''} disabled={readOnly} maxLength={LIMITS.cellText}
        aria-label={label} aria-invalid={err ? true : undefined} aria-describedby={err ? `${id}-e` : undefined}
        onChange={(e) => onCell(section.id, r.id, c.id, e.target.value === '' ? null : e.target.value)} />
    ) : (
      <NumberInput id={id} value={v ?? null} lang={uiLang} percent={c.type === 'percent'} negative={c.type === 'percent'}
        disabled={readOnly} ariaLabel={label} invalid={err ? true : undefined} compact={!cards}
        describedBy={err ? `${id}-e` : undefined} unit={unit} pasteRaw={pasted?.[key] || null}
        onChange={(n, exp) => onCell(section.id, r.id, c.id, n, exp)} onError={(k) => onFieldError(key, k ? t(k) : null)} pendingKey={key} />
    )
    return { id, key, err, control }
  }
  // Erişilebilir ad (2026-11-20, A7): tablo / kart listesi adını bölüm başlığından alır; görünmez açıklama yapıyı söyler
  const titleId = `te-tbl-title-${section.id}`
  return (
    <SectionShell title={resolve(section.title)} slot="te-table" sectionId={section.id} hint={t('te.tbl.hint')} titleId={titleId}>
      <div ref={ref} className="min-w-0" data-layout={layout} onFocus={onFocusIn} onBlur={onFocusOut} onPaste={readOnly ? undefined : onGridPaste}>
        {cards ? (
          <ol className="m-0 flex list-none flex-col gap-3 p-0" aria-labelledby={titleId} data-slot="te-table-cards">
            {rows.map((r) => (
              <li key={r.id} className={cn('rounded-xl border p-3', r.group && 'bg-muted/50')} data-slot="te-table-card" data-row={r.id}>
                <p className={cn('m-0 mb-2 text-sm leading-snug [overflow-wrap:anywhere]', r.group ? 'font-bold' : 'font-semibold')}>
                  {resolve(r.label)}
                </p>
                {/* Sayı hücreleri kısa: telefonda da iki kolon (kart boyu yarıya iner); metin sütunu tam satır */}
                <div className="grid grid-cols-2 gap-x-3 gap-y-3">
                  {cols.map((c) => {
                    const x = cell(r, c)
                    return (
                      <div key={c.id} className={cn('flex min-w-0 flex-col justify-end gap-1', c.type === 'text' && 'col-span-2')} data-field={x.key}>
                        <label htmlFor={x.id} aria-hidden={readOnly ? undefined : 'true'} className="text-xs font-medium text-muted-foreground [overflow-wrap:anywhere]" lang={tplLang || undefined}>{resolve(c.label)}</label>
                        {x.control}
                        {x.err && <p id={`${x.id}-e`} className="m-0 text-sm text-destructive" role="alert">{x.err}</p>}
                      </div>
                    )
                  })}
                </div>
              </li>
            ))}
          </ol>
        ) : (
          <div className="rounded-lg border" data-slot="te-table-scroll">
            <Table style={{ minWidth: `${minWidth}px` }} aria-labelledby={titleId} data-te-table="values">
              <TableCaption className="sr-only" data-slot="te-table-caption">{t('te.tbl.caption', rows.length, cols.length)}</TableCaption>
              <TableHeader>
                <TableRow className="bg-muted/60 hover:bg-muted/60">
                  {/* Satır adı sütunu tableMinWidth bütçesindeki 176 px (yüzde genişlik çok sütunda sayılara yer bırakmıyordu) */}
                  <TableHead scope="col" className="w-44 min-w-44 whitespace-normal px-3 py-2 align-bottom">
                    <span className="sr-only">{t('te.tbl.rowHeader')}</span>
                  </TableHead>
                  {cols.map((c) => (
                    <TableHead key={c.id} scope="col" className={cn('h-auto whitespace-normal break-words px-1.5 py-2 align-bottom text-xs font-semibold text-muted-foreground hyphens-auto',
                      c.type === 'text' ? 'min-w-40 text-left' : 'min-w-28 text-right')} lang={tplLang || undefined}>{resolve(c.label)}</TableHead>
                  ))}
                </TableRow>
              </TableHeader>
              <TableBody>
                {rows.map((r) => (
                  <TableRow key={r.id} className={cn('align-top', r.group && 'bg-muted/40 hover:bg-muted/40')} data-slot="te-table-row" data-row={r.id}>
                    <TableHead scope="row" className={cn('h-auto whitespace-normal px-3 py-2 text-left align-top leading-snug text-foreground [overflow-wrap:anywhere]',
                      r.group ? 'font-bold' : 'font-medium', afterGroup.has(r.id) && 'ps-6')}>{resolve(r.label)}</TableHead>
                    {cols.map((c) => {
                      const x = cell(r, c)
                      return (
                        <TableCell key={c.id} className={cn('whitespace-normal px-1 py-1.5 align-top', c.type !== 'text' && '[&_input]:text-right')} data-field={x.key}>
                          {x.control}
                          {x.err && <p id={`${x.id}-e`} className="m-0 mt-1 text-xs text-destructive" role="alert">{x.err}</p>}
                        </TableCell>
                      )
                    })}
                  </TableRow>
                ))}
              </TableBody>
            </Table>
          </div>
        )}
      </div>
      {/* Yapıştırmanın sonucu (C5): kaç hücre dolduruldu, kaç değer tablonun dışında kaldı — sessiz kalmaz */}
      {!readOnly && (
        <p className="m-0 text-sm text-muted-foreground [overflow-wrap:anywhere] empty:hidden" role="status" aria-live="polite"
          data-slot="te-table-paste-note" data-outside={pasteNote?.outside ?? ''} data-cut={pasteNote ? String(!!pasteNote.cut) : ''}
          data-truncated={pasteNote?.truncated ?? ''}>
          {pasteNote ? [
            t(pasteNote.n === 1 ? 'te.tbl.pasted.one' : 'te.tbl.pasted', pasteNote.n),
            pasteNote.outside ? t(pasteNote.outside === 1 ? 'te.tbl.pasteOutside.one' : 'te.tbl.pasteOutside', pasteNote.outside) : null,
            pasteNote.truncated ? t(pasteNote.truncated === 1 ? 'te.tbl.pasteTrunc.one' : 'te.tbl.pasteTrunc', pasteNote.truncated,
              formatNumber(LIMITS.cellText, uiLang)) : null,
            pasteNote.cut ? t('te.tbl.pasteCut', formatNumber(PASTE_MAX_CHARS, uiLang)) : null,
          ].filter(Boolean).join(' ') : ''}
        </p>
      )}
    </SectionShell>
  )
}

// Rapor düzenleyici her tuşta yeniden çizilir; bölüm yalnız kendi props'u değişince çizilir (2026-11-17 performans).
export const MetricsBlock = memo(MetricsBlockImpl)

// Rapor düzenleyici her tuşta yeniden çizilir; bölüm yalnız kendi props'u değişince çizilir (2026-11-17 performans).
export const TextBlock = memo(TextBlockImpl)

// Rapor düzenleyici her tuşta yeniden çizilir; bölüm yalnız kendi props'u değişince çizilir (2026-11-17 performans).
export const SummaryBlock = memo(SummaryBlockImpl)

// Rapor düzenleyici her tuşta yeniden çizilir; bölüm yalnız kendi props'u değişince çizilir (2026-11-17 performans).
export const TableBlock = memo(TableBlockImpl)
