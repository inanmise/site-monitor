import { useState } from 'react'
import { Atom, ChevronRight } from 'lucide-react'
import { useT } from '../../i18n/index.jsx'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import { Popover, PopoverContent, PopoverTrigger } from '@/components/shadcn/popover'
import { cn } from '@/lib/utils'
import { PQC_TONE, pqcOfRow } from './pqcModel.js'

const stop = (e) => e.stopPropagation()

/**
 * Kuantum geçişi hazırlık rozeti (2026-12-11, kuantum geçişi paket C) — Pano kartı ve Tüm Sertifikalar tablosu.
 *
 * <p>Rozet bir DÜĞMEDİR: dokununca / tıklayınca (fare, klavye, dokunmatik) seviyenin anlamı ve nedenleri açılır.
 * Seviye ve nedenler SUNUCUDAN gelir (`pqc_level`, `pqc_reasons`); burada kural yazılmaz. Satırda seviye yoksa (eski
 * sunucu) hiçbir şey çizilmez. Kart / satır tıklaması pencereyi açar: tetik ve içerik tıklaması dışarı taşınmaz.
 *
 * <p>Test kancaları: `data-slot="pqc-badge"` (+ `data-level`), `pqc-trigger`, `pqc-detail`, `pqc-reason`
 * (+ `data-code`), `pqc-open`.
 *
 * @param onOpenDetail sertifika penceresini açar (verilmezse düğme çizilmez)
 */
export default function PqcBadge({ cert, rowLabel, onOpenDetail, triggerClassName }) {
  const t = useT()
  const [open, setOpen] = useState(false)
  const p = pqcOfRow(cert)
  if (!p) return null
  const { level, reasons } = p
  const label = rowLabel || cert?.domain || ''
  const short = t(`pqc.short.${level}`)

  return (
    <Popover open={open} onOpenChange={setOpen}>
      <PopoverTrigger asChild>
        <Button type="button" variant="ghost" onClick={stop} onKeyDown={stop} aria-label={t('pqc.badgeAria', label, short)}
          data-slot="pqc-trigger"
          className={cn('h-auto min-h-0 shrink-0 rounded-full p-0 font-[inherit] hover:bg-transparent dark:hover:bg-transparent max-md:min-h-10 pointer-coarse:min-h-10',
            triggerClassName)}>
          <Badge variant="outline" data-slot="pqc-badge" data-level={level}
            className={cn('cursor-pointer gap-1 px-2 py-[3px] text-[11px] font-bold', PQC_TONE[level])}>
            <Atom aria-hidden="true" className="size-3" />
            {/* "PQ" öneki her zaman: tek başına "Hazır" kartın geçerlilik rozetiyle karışırdı */}
            <span className="font-semibold opacity-80">{t('pqc.badgePrefix')}</span>
            <span className="leading-none">{short}</span>
          </Badge>
        </Button>
      </PopoverTrigger>
      <PopoverContent side="bottom" align="start" sideOffset={6} collisionPadding={8}
        aria-label={t('pqc.title')} data-slot="pqc-detail" data-level={level}
        onClick={stop} onKeyDown={stop}
        className="z-(--z-menu) flex max-h-(--radix-popover-content-available-height) w-[min(22rem,calc(100vw-1.5rem))] flex-col overflow-hidden p-0 text-left">
        {/* Uzun içerik (telefon, alt kenara yakın kart, çok neden) gövdede kayar — pencere ekrandan taşmaz
            (2026-12-24, mweb incelemesi; TlsVersionsStrip kalıbı). Klavyeyle de kaydırılabilsin diye odaklanabilir. */}
        <div data-slot="pqc-detail-body" tabIndex={0} role="group" aria-label={t('pqc.title')}
          className="min-h-0 flex-1 overflow-y-auto overscroll-contain outline-none focus-visible:ring-2 focus-visible:ring-ring/50 focus-visible:ring-inset">
          <div className="flex items-start gap-3 border-b px-3 py-2.5">
            <span aria-hidden="true"
              className={cn('flex size-11 shrink-0 items-center justify-center rounded-lg border', PQC_TONE[level])}>
              <Atom className="size-5" />
            </span>
            <div className="min-w-0">
              <p className="m-0 text-sm font-semibold">{t('pqc.title')}</p>
              <p className="m-0 mt-0.5 text-xs font-semibold">{t(`pqc.level.${level}`)}</p>
              <p className="m-0 mt-0.5 text-xs leading-relaxed text-muted-foreground [overflow-wrap:anywhere]">{t(`pqc.desc.${level}`)}</p>
            </div>
          </div>
          <div className="flex flex-col gap-1 px-3 py-2.5">
            {reasons.length === 0 ? (
              <p className="m-0 text-xs leading-relaxed text-muted-foreground">{t('pqc.noReasons')}</p>
            ) : (
              <>
                <p className="m-0 text-xs font-semibold">{t('pqc.why')}</p>
                <ul className="m-0 flex list-none flex-col gap-1 p-0">
                  {reasons.map((code) => (
                    <li key={code} data-slot="pqc-reason" data-code={code}
                      className="flex min-w-0 items-start gap-1.5 text-xs leading-relaxed">
                      <span aria-hidden="true" className="mt-1.5 size-1.5 shrink-0 rounded-full bg-current opacity-70" />
                      <span className="min-w-0 [overflow-wrap:anywhere]">{t(`pqc.reason.${code}`)}</span>
                    </li>
                  ))}
                </ul>
              </>
            )}
          </div>
        </div>
        {onOpenDetail && (
          <div className="shrink-0 border-t px-3 py-2">
            <Button type="button" variant="outline" size="sm" className="max-md:h-10 pointer-coarse:h-10" data-slot="pqc-open"
              onClick={(e) => { stop(e); setOpen(false); onOpenDetail() }}>
              {t('pqc.openDetail')} <ChevronRight aria-hidden="true" />
            </Button>
          </div>
        )}
      </PopoverContent>
    </Popover>
  )
}
