import { useState } from 'react'
import { ShieldQuestion, TriangleAlert } from 'lucide-react'
import { useT } from '../../i18n/index.jsx'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import { Popover, PopoverTrigger } from '@/components/shadcn/popover'
import { cn } from '@/lib/utils'
import { badgeView, stripAria, tlsVersionsOfRow } from './tlsVersionsModel.js'
import { TlsVersionsDetail } from './TlsVersionsStrip.jsx'

const stop = (e) => e.stopPropagation()

/**
 * Rozet tonları — renk tek sinyal değil: metin açık sürüm aralığını yazar ("1.2–1.3"), eski sürüm / çelişkide uyarı
 * simgesi, ölçülmemişte kesikli kenar + soru simgesi. Bilinmeyen ASLA yeşil boyanmaz.
 */
export const BADGE_TONE = {
  good: 'border-success/40 bg-success/10 text-success dark:bg-success/20',
  warn: 'border-amber-500/45 bg-amber-500/15 text-amber-800 dark:bg-amber-500/25 dark:text-amber-300',
  neutral: 'border-border bg-muted/50 text-foreground/80',
  unknown: 'border-dashed border-muted-foreground/45 bg-transparent text-muted-foreground',
}

/**
 * Sertifika kartının küçük TLS sürümleri rozeti (2026-12-24, kullanıcı: "kartta TLS şeridini küçültelim, TLS'e
 * tıklanınca ayrıntıları versin, kart düzeninde en uygun yere koyalım").
 *
 * <p>Kartın durum satırında, TLS notu rozetinin hemen yanında durur ve onunla aynı boydadır: "TLS 1.2–1.3" (açık
 * sürümlerin aralığı). Eski sürüm açıksa ya da profil ile son bağlantı çelişiyorsa turuncu + uyarı simgesi; yalnız
 * modern sürümler açık ve hepsi biliniyorsa yeşil; bazı sürümler bilinmiyorsa sonuna "?"; ölçülmediyse / okunamadıysa
 * kesikli "TLS ?". Rozet bir DÜĞMEDİR: dokununca / tıklayınca tablo şeridiyle AYNI ayrıntı kutusu açılır (her sürüm
 * sözcükle, son bağlantı, OCSP, zayıf takım, son ölçüm). Durum ekran okuyucuya düğme adında sözcükle söylenir. Elle
 * yüklenen ya da alanı olmayan satırda hiçbir şey çizilmez.
 *
 * <p>Kart tıklaması pencereyi açar: tetik ve içerik tıklaması dışarı taşınmaz. Test kancaları:
 * `data-slot="tls-versions"` (+ `data-variant="badge"`, `data-mode`, `data-legacy`, `data-tone`),
 * `tls-versions-trigger`, `tls-versions-badge-text`, `tls-versions-badge-mark`; ayrıntı kancaları şeritle aynı.
 *
 * @param compact      Kompakt kart: TLS notu rozeti yalnız harf olduğundan (satır yüksekliği 12 px) bu rozetin metni de
 *                     12 px satır yüksekliğiyle çizilir — iki rozet aynı boyda kalır (Zengin kartta ikisi de "TLS …")
 * @param onOpenDetail sertifika penceresinin Sağlık sekmesini açar (verilmezse düğme çizilmez)
 */
export default function TlsVersionsBadge({ cert, compact = false, rowLabel, onOpenDetail, triggerClassName }) {
  const t = useT()
  const [open, setOpen] = useState(false)
  const view = tlsVersionsOfRow(cert)
  if (!view) return null
  const b = badgeView(view)
  const label = rowLabel || cert?.domain || ''

  return (
    <Popover open={open} onOpenChange={setOpen}>
      <PopoverTrigger asChild>
        <Button type="button" variant="ghost" onClick={stop} onKeyDown={stop} aria-label={stripAria(t, label, view)}
          data-slot="tls-versions-trigger"
          className={cn('h-auto min-h-0 shrink-0 rounded-full p-0 font-[inherit] hover:bg-transparent dark:hover:bg-transparent max-md:min-h-10 pointer-coarse:min-h-10',
            triggerClassName)}>
          <Badge variant="outline" data-slot="tls-versions" data-variant="badge" data-mode={view.mode} data-tone={b.tone}
            data-legacy={view.legacyOn ? 'true' : undefined}
            className={cn('cursor-pointer gap-1 px-2 py-[3px] text-[11px] font-bold tabular-nums', BADGE_TONE[b.tone])}>
            {b.tone === 'warn' && <TriangleAlert aria-hidden="true" className="size-3" />}
            {b.tone === 'unknown' && <ShieldQuestion aria-hidden="true" className="size-3" />}
            <span aria-hidden="true" className={cn('font-semibold opacity-80', compact && 'leading-3')}>TLS</span>
            <span aria-hidden="true" data-slot="tls-versions-badge-text" className={compact ? 'leading-3' : 'leading-none'}>{b.text}</span>
            {b.mark && <span aria-hidden="true" data-slot="tls-versions-badge-mark" className={cn('opacity-80', compact ? 'leading-3' : 'leading-none')}>{b.mark}</span>}
          </Badge>
        </Button>
      </PopoverTrigger>
      <TlsVersionsDetail cert={cert} view={view} onOpenDetail={onOpenDetail} onClose={() => setOpen(false)} legend={false} />
    </Popover>
  )
}
