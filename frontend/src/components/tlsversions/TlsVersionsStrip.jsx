import { useState } from 'react'
import { ChevronRight, ShieldQuestion, TriangleAlert } from 'lucide-react'
import { useT } from '../../i18n/index.jsx'
import { formatDateSec } from '../../api/client'
import { relTimeOrRaw } from '../../utils/relativeTime.js'
import { Button } from '@/components/shadcn/button'
import { Popover, PopoverContent, PopoverTrigger } from '@/components/shadcn/popover'
import { cn } from '@/lib/utils'
import { MODE_HINT_KEY, MODE_KEY, stateKey, stripAria, summaryText, tlsVersionsOfRow, versionNoteKey } from './tlsVersionsModel.js'

const stop = (e) => e.stopPropagation()

/**
 * Segment tonları — renk tek sinyal değil: açık = dolu zemin, kapalı = üstü çizili soluk, bilinmiyor = kesikli kenar + "?".
 * Bilinmeyen ASLA yeşil boyanmaz.
 */
export const SEGMENT_TONE = {
  legacyOn: 'border-amber-500/45 bg-amber-500/15 text-amber-800 dark:bg-amber-500/25 dark:text-amber-300',
  modernOn: 'border-success/40 bg-success/15 text-success dark:bg-success/20',
  off: 'border-border bg-muted/40 text-muted-foreground line-through decoration-1',
  unknown: 'border-dashed border-muted-foreground/45 bg-transparent text-muted-foreground',
}

/** Açılır kutudaki durum rozeti tonları (sözcük yazılı). */
const STATE_BADGE = {
  legacyOn: SEGMENT_TONE.legacyOn,
  modernOn: SEGMENT_TONE.modernOn,
  off: 'border-border bg-muted text-muted-foreground',
  unknown: 'border-dashed border-muted-foreground/45 text-muted-foreground',
}

/**
 * Desteklenen TLS sürümleri "protokol şeridi" (2026-12-24) — Tüm Sertifikalar tablosu (Pano kartı aynı gün küçük
 * rozete geçti: `TlsVersionsBadge`; ayrıntı kutusu ortak — `TlsVersionsDetail`).
 *
 * <p>Dört segment: TLS 1.0 · 1.1 · 1.2 · 1.3. Eski sürüm açık = turuncu, modern sürüm açık = yeşil, kapalı = üstü
 * çizili soluk, bilinmiyor = kesikli nötr; saatlik kontrolün anlaştığı sürüm noktayla işaretli ("son bağlantı").
 * Profil hiç ölçülmediyse / ölçülemediyse / okunamadıysa tek nötr segment. Profil "kapalı" dediği hâlde son bağlantı o
 * sürümü kullandıysa (sunucu `conflict`) segment bilinmiyor + "!" ve açılır kutu "profil ile son bağlantı çelişiyor —
 * yeniden ölçün" der (asla yeşil değil). Durum ekran okuyucuya SÖZCÜKLE söylenir (düğme adı).
 *
 * <p>Şerit bir DÜĞMEDİR: dokununca / tıklayınca (fare, klavye, dokunmatik — yalnız-hover bilgi yok) açılır kutu her
 * sürümü sözcükle, son bağlantının sürümünü, OCSP zımbalamayı, zayıf takım kabulünü, sunucunun tercih ettiği takımı,
 * son ölçümü (İstanbul saati, göreli) ve yolu (vekil / doğrudan) gösterir. Veri SATIRDAN gelir (`tls_versions`,
 * `tls_negotiated`, `tls_versions_unreadable` — liste anlık görüntüsü; ek istek yok; anlaşılan şifre takımı yalnız
 * pencerenin Sağlık sekmesinde). Elle yüklenen ya da alanı olmayan satırda hiçbir şey çizilmez.
 *
 * <p>Kart / satır tıklaması pencereyi açar: tetik ve içerik tıklaması dışarı taşınmaz. Test kancaları:
 * `data-slot="tls-versions"` (+ `data-mode`, `data-legacy`), `tls-versions-trigger`, `tls-versions-seg`
 * (+ `data-version`, `data-state`, `data-negotiated`, `data-conflict`), `tls-versions-detail`, `tls-versions-row`
 * (+ `data-conflict`), `tls-versions-summary` (+ `data-conflict`), `tls-versions-legend`, `tls-versions-open`.
 *
 * @param compact      Kompakt kart / tablo hücresi: "Eski sürüm açık" metni yazılmaz
 * @param onOpenDetail sertifika penceresinin Sağlık sekmesini açar (verilmezse düğme çizilmez)
 */
export default function TlsVersionsStrip({ cert, compact = false, rowLabel, onOpenDetail, triggerClassName, className }) {
  const t = useT()
  const [open, setOpen] = useState(false)
  const view = tlsVersionsOfRow(cert)
  if (!view) return null
  const label = rowLabel || cert?.domain || ''
  const measured = view.mode === 'measured'

  return (
    <div data-slot="tls-versions" data-mode={view.mode} data-legacy={view.legacyOn ? 'true' : undefined}
      className={cn('flex min-w-0 max-w-full', className)}>
      <Popover open={open} onOpenChange={setOpen}>
        <PopoverTrigger asChild>
          <Button type="button" variant="ghost" onClick={stop} onKeyDown={stop} aria-label={stripAria(t, label, view)}
            data-slot="tls-versions-trigger"
            className={cn('h-auto min-h-0 max-w-full min-w-0 shrink justify-start gap-1 rounded-md p-0.5 font-[inherit] whitespace-normal',
              'hover:bg-muted/60 dark:hover:bg-muted/40 max-md:min-h-10 pointer-coarse:min-h-10', triggerClassName)}>
            {measured ? (
              <span className="flex min-w-0 flex-wrap items-center gap-1">
                <span aria-hidden="true" className="text-[10.5px] font-bold tracking-wide text-muted-foreground">TLS</span>
                {view.versions.map((x) => (
                  <span key={x.version} aria-hidden="true" data-slot="tls-versions-seg" data-version={x.version} data-state={x.state}
                    data-negotiated={x.negotiated ? 'true' : undefined} data-conflict={x.conflict ? 'true' : undefined}
                    className={cn('inline-flex h-5 items-center gap-0.5 rounded border px-1.5 text-[11px] leading-none font-semibold tabular-nums', SEGMENT_TONE[x.tone],
                      x.conflict && 'border-amber-500/60 text-amber-800 dark:text-amber-300')}>
                    {x.version}
                    {x.state === 'unknown' && <span className="no-underline opacity-70">{x.conflict ? '!' : '?'}</span>}
                    {x.negotiated && <span data-slot="tls-versions-negotiated-dot" className="ml-0.5 size-1.5 shrink-0 rounded-full bg-current no-underline" />}
                  </span>
                ))}
                {!compact && view.legacyOn && (
                  <span aria-hidden="true" className="inline-flex items-center gap-1 text-[11px] font-semibold text-amber-800 dark:text-amber-300">
                    <TriangleAlert className="size-3 shrink-0" />{t('tlsv.legacyShort')}
                  </span>
                )}
              </span>
            ) : (
              <span aria-hidden="true" data-slot="tls-versions-seg" data-state="unknown"
                className={cn('inline-flex min-h-5 min-w-0 items-center gap-1 rounded border px-1.5 py-0.5 text-left text-[11px] leading-snug font-medium', SEGMENT_TONE.unknown)}>
                <ShieldQuestion className="size-3 shrink-0" />
                <span className="min-w-0 [overflow-wrap:anywhere]">{t(MODE_KEY[view.mode])}</span>
              </span>
            )}
          </Button>
        </PopoverTrigger>
        <TlsVersionsDetail cert={cert} view={view} onOpenDetail={onOpenDetail} onClose={() => setOpen(false)} />
      </Popover>
    </div>
  )
}

/**
 * Ayrıntı kutusu (Popover içeriği) — şerit (tablo sütunu) ve kart rozeti AYNI içeriği kullanır. `<Popover>` içinde
 * çizilir; `onClose` "Sertifika penceresinde aç" basılınca kutuyu kapatır. `legend` = şerit bölümlerinin renk
 * açıklaması; yalnız şeritten açılınca anlamlı (kart rozeti bölüm çizmez, kutudaki her sürüm zaten sözcükle yazılı).
 */
export function TlsVersionsDetail({ cert, view, onOpenDetail, onClose, legend = true }) {
  const t = useT()
  const measured = view.mode === 'measured'
  const browserMode = cert?.tls_mode_used === 'browser'
  return (
    <PopoverContent side="bottom" align="start" sideOffset={6} collisionPadding={8}
      aria-label={t('tlsv.title')} data-slot="tls-versions-detail" data-mode={view.mode}
      onClick={stop} onKeyDown={stop}
      className="z-(--z-menu) flex max-h-(--radix-popover-content-available-height) w-[min(22rem,calc(100vw-1.5rem))] flex-col overflow-hidden p-0 text-left">
      <div className="shrink-0 border-b px-3 py-2.5">
        <p className="m-0 text-sm font-semibold">{t('tlsv.title')}</p>
        <p data-slot="tls-versions-summary" data-conflict={view.conflicts.length ? 'true' : undefined}
          className={cn('m-0 mt-0.5 text-xs leading-relaxed',
            view.legacyOn || view.conflicts.length ? 'font-medium text-amber-800 dark:text-amber-300' : 'text-muted-foreground')}>
          {measured ? summaryText(t, view) : t(MODE_HINT_KEY[view.mode])}
        </p>
      </div>
      {/* Uzun içerik (telefon, alt kenara yakın kart) gövdede kayar; klavyeyle de kaydırılabilsin diye odaklanabilir */}
      <div data-slot="tls-versions-detail-body" tabIndex={0} role="group" aria-label={t('tlsv.title')}
        className="min-h-0 flex-1 overflow-y-auto overscroll-contain outline-none focus-visible:ring-2 focus-visible:ring-ring/50 focus-visible:ring-inset">
        {measured && (
          <ul className="m-0 flex list-none flex-col gap-1 border-b py-2.5 ps-0" aria-label={t('tlsv.versionsList')}>
            {view.versions.map((x) => {
              const note = versionNoteKey(x.version, x.state, x.conflict)
              return (
                <li key={x.version} data-slot="tls-versions-row" data-version={x.version} data-state={x.state}
                  data-conflict={x.conflict ? 'true' : undefined}
                  className="flex min-w-0 flex-wrap items-center gap-x-2 gap-y-0.5 px-3 text-xs">
                  <span className="w-12 shrink-0 font-semibold tabular-nums">TLS {x.version}</span>
                  <span className={cn('inline-flex items-center rounded border px-1.5 py-px text-[11px] font-semibold', STATE_BADGE[x.tone])}>
                    {t(stateKey(x.state))}
                  </span>
                  {note && <span className={x.conflict ? 'font-medium text-amber-800 dark:text-amber-300' : 'text-muted-foreground'}>{t(note)}</span>}
                  {x.negotiated && (
                    <span className="inline-flex items-center gap-1 font-medium text-foreground/80">
                      <span aria-hidden="true" className="size-1.5 rounded-full bg-current" />{t('tlsv.negotiatedShort')}
                    </span>
                  )}
                </li>
              )
            })}
          </ul>
        )}
        <dl className="m-0 flex flex-col gap-2 px-3 py-2.5 text-xs">
          <Fact label={t('tlsv.negotiated')}>
            {view.negotiated ? (
              <>
                <span className="font-mono">TLS {view.negotiated}</span>
                {browserMode && <span className="mt-0.5 block text-muted-foreground">{t('tlsv.browserModeNote')}</span>}
              </>
            ) : <span className="text-muted-foreground">{t('tlsv.negotiatedUnknown')}</span>}
          </Fact>
          {measured && (
            <>
              <Fact label={t('tlsv.ocsp')}>{t(`tlsv.ocspVal.${view.ocsp}`)}</Fact>
              <Fact label={t('tlsv.weak')}>
                <span className={view.weak === 'on' ? 'font-medium text-destructive' : undefined}>{t(`tlsv.weakVal.${view.weak}`)}</span>
                {view.weakSuite && <span className="mt-0.5 block font-mono break-all text-destructive">{view.weakSuite}</span>}
              </Fact>
              {view.preferred && <Fact label={t('tlsv.preferred')}><span className="font-mono break-all">{view.preferred}</span></Fact>}
            </>
          )}
          {view.probedAt && (
            <Fact label={t('tlsv.lastProbe')}>
              <span data-slot="tls-versions-probed">{formatDateSec(view.probedAt)} ({relTimeOrRaw(view.probedAt, t)})</span>
              {view.via && <span className="text-muted-foreground"> · {t(`tlsv.via.${view.via}`)}</span>}
            </Fact>
          )}
        </dl>
        {measured && legend && <p data-slot="tls-versions-legend" className="m-0 px-3 pb-2.5 text-[11px] leading-relaxed text-muted-foreground">{t('tlsv.legend')}</p>}
      </div>
      {onOpenDetail && (
        <div className="shrink-0 border-t px-3 py-2">
          <Button type="button" variant="outline" size="sm" className="max-md:h-10 pointer-coarse:h-10" data-slot="tls-versions-open"
            onClick={(e) => { stop(e); onClose?.(); onOpenDetail() }}>
            {t('tlsv.openDetail')} <ChevronRight aria-hidden="true" />
          </Button>
        </div>
      )}
    </PopoverContent>
  )
}

function Fact({ label, children }) {
  return (
    <div className="min-w-0">
      <dt className="text-muted-foreground">{label}</dt>
      <dd className="m-0 [overflow-wrap:anywhere]">{children}</dd>
    </div>
  )
}
