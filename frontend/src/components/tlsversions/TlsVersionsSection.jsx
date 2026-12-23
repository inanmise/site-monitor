import { useId } from 'react'
import { RefreshCw, ShieldQuestion, TriangleAlert } from 'lucide-react'
import { useT } from '../../i18n/index.jsx'
import { formatDateSec } from '../../api/client'
import { relTimeOrRaw } from '../../utils/relativeTime.js'
import { Spinner } from '../ui/Progress.jsx'
import { Button } from '@/components/shadcn/button'
import { Card } from '@/components/shadcn/card'
import { Table, TableBody, TableCell, TableHead, TableHeader, TableRow } from '@/components/shadcn/table'
import { cn } from '@/lib/utils'
import { SEGMENT_TONE } from './TlsVersionsStrip.jsx'
import { MODE_HINT_KEY, MODE_KEY, stateKey, summaryText, tlsVersionsOfRow, versionNoteKey } from './tlsVersionsModel.js'

const STATE_BADGE = {
  legacyOn: SEGMENT_TONE.legacyOn,
  modernOn: SEGMENT_TONE.modernOn,
  off: 'border-border bg-muted text-muted-foreground',
  unknown: 'border-dashed border-muted-foreground/45 text-muted-foreground',
}

/** Profil durumu metin anahtarları (`tlsg.sec.status.*`); tanınmayan durum "ölçülemedi" okunur — ham kod yazılmaz. */
const STATUS_KEYS = ['OK', 'PARTIAL', 'FAILED', 'BLOCKED']

/** Ham profil değeri ("YES" / "NO" / "UNKNOWN") — sürüm "açık" ama profil bilmiyorsa durum son bağlantıdan çıkarılmıştır. */
function rawProtocol(profile, version) {
  const v = profile?.protocols?.[`tls${version.replace('.', '')}`]
  return v === 'YES' || v === 'NO' ? v : 'UNKNOWN'
}

/**
 * Sertifika penceresi Sağlık sekmesi — "Desteklenen TLS sürümleri" ayrıntısı (2026-12-24). TLS notu bölümünün
 * ALTINDA, onun verisini paylaşır (`GET /api/certificates/{d}/tls-grade` → `tls_versions`, `tls_negotiated`,
 * `negotiated`, `profile`, `can_rescan`): ek istek yok, "Yeniden ölç" aynı uç (`POST …/tls-grade/rescan`) ve aynı
 * meşguliyet durumu.
 *
 * <p>Sürüm tablosu (sürüm · durum · not): eski sürüm açık → "eski — kapatın", 1.3 açık → "önerilen", 1.3 kapalı →
 * "açılması önerilir"; sürüm profilden bilinmiyor ama son bağlantı o sürümle kurulduysa "son bağlantıdan biliniyor";
 * profil KAPALI dediği hâlde son bağlantı o sürümle kurulduysa (sunucu `conflict`) durum "bilinmiyor" + "profil ile son
 * bağlantı çelişiyor — yeniden ölçün" (asla yeşil değil). Ardından son bağlantı (sürüm + takım — takım yalnız burada,
 * pencere ayrıntısından `negotiated.cipher_suite`; tarayıcı kipinde 1.2'nin en yüksek sürüm olmadığı notu), OCSP
 * zımbalama, zayıf takım, son ölçüm (İstanbul saati + göreli) · yol · profil durumu · elle tarama. Protokol / zımbalama /
 * zayıf takım / son bağlantı / son ölçüm satırları ve "Yeniden ölç" düğmesi YALNIZ burada — TLS notu bölümü bu alan
 * gelince onları çizmez (tek düğme, tekrar yok). Eski sunucu alanı göndermezse bölüm çizilmez; elle yüklenen
 * sertifikada sunucu alanı hiç yazmaz.
 *
 * <p>Test kancaları: `data-slot="tls-versions-section"` (+ `data-mode`, `data-legacy`, `data-conflict`),
 * `tls-versions-section-summary`, `tls-versions-table-row` (+ `data-version`, `data-state`, `data-inferred`,
 * `data-conflict`), `tls-versions-section-negotiated`, `tls-versions-section-probed`, `tls-versions-rescan`.
 */
export default function TlsVersionsSection({ data, busy = false, onRescan }) {
  const t = useT()
  const headingId = useId()
  if (!data || !data.tls_versions || typeof data.tls_versions !== 'object') return null
  const view = tlsVersionsOfRow({
    domain: data.domain,
    tls_versions: data.tls_versions,
    tls_negotiated: data.tls_negotiated,
  })
  if (!view) return null
  const measured = view.mode === 'measured'
  const conflict = view.conflicts.length > 0
  const browserMode = data.negotiated?.tls_mode_used === 'browser'
  // Anlaşılan şifre takımı yalnız pencere ayrıntısında (liste satırı taşımaz) — son bağlantı sürümüyle aynı satırda
  const cipher = view.negotiated && typeof data.negotiated?.cipher_suite === 'string' && data.negotiated.cipher_suite.trim()
    ? data.negotiated.cipher_suite.trim() : null
  const profile = data.profile || null
  const warn = view.legacyOn || conflict
  const summary = !measured
    ? `${t(MODE_KEY[view.mode])} — ${t(MODE_HINT_KEY[view.mode])}`
    : conflict ? t('tlsv.sec.summaryConflict', view.conflicts.map((v) => `TLS ${v}`).join(', ')) : summaryText(t, view)

  return (
    <Card data-slot="tls-versions-section" data-mode={view.mode} data-legacy={view.legacyOn ? 'true' : undefined}
      data-conflict={conflict ? 'true' : undefined}
      role="region" aria-labelledby={headingId} className="mb-3 gap-0 overflow-hidden py-0 shadow-none">
      <div className="flex flex-col gap-3 border-b p-3 sm:flex-row sm:items-start sm:justify-between sm:p-4">
        <div className="min-w-0">
          <h3 id={headingId} className="m-0 text-base font-semibold">{t('tlsv.title')}</h3>
          <p data-slot="tls-versions-section-summary" className={cn('m-0 mt-1 flex items-start gap-1.5 text-sm leading-relaxed',
            warn ? 'font-medium text-amber-800 dark:text-amber-300' : 'text-muted-foreground')}>
            {warn && <TriangleAlert aria-hidden="true" className="mt-0.5 size-4 shrink-0" />}
            {!measured && <ShieldQuestion aria-hidden="true" className="mt-0.5 size-4 shrink-0" />}
            <span className="min-w-0 [overflow-wrap:anywhere]">{summary}</span>
          </p>
        </div>
        {data.can_rescan && onRescan && (
          <Button type="button" variant="outline" size="sm" data-slot="tls-versions-rescan" onClick={onRescan} disabled={busy}
            aria-busy={busy || undefined} className="w-full shrink-0 sm:w-auto max-md:h-10 pointer-coarse:h-10">
            {busy ? <Spinner decorative size={14} /> : <RefreshCw aria-hidden="true" />}
            {busy ? t('tlsv.sec.rescanning') : t('tlsv.sec.rescan')}
          </Button>
        )}
      </div>

      {measured && (
        <Table aria-labelledby={headingId} className="table-fixed">
          <colgroup>
            <col className="w-[30%] sm:w-[22%]" />
            <col className="w-[30%] sm:w-[22%]" />
            <col />
          </colgroup>
          <TableHeader>
            <TableRow>
              <TableHead className="ps-3 whitespace-normal sm:ps-4">{t('tlsv.sec.colVersion')}</TableHead>
              <TableHead className="whitespace-normal">{t('tlsv.sec.colState')}</TableHead>
              <TableHead className="pe-3 whitespace-normal sm:pe-4">{t('tlsv.sec.colNote')}</TableHead>
            </TableRow>
          </TableHeader>
          <TableBody>
            {view.versions.map((x) => {
              const note = versionNoteKey(x.version, x.state, x.conflict)
              const inferred = x.state === 'on' && rawProtocol(profile, x.version) === 'UNKNOWN'
              return (
                <TableRow key={x.version} data-slot="tls-versions-table-row" data-version={x.version} data-state={x.state}
                  data-inferred={inferred ? 'true' : undefined} data-conflict={x.conflict ? 'true' : undefined}>
                  <TableCell className="ps-3 font-semibold whitespace-normal tabular-nums sm:ps-4">TLS {x.version}</TableCell>
                  <TableCell className="whitespace-normal">
                    <span className={cn('inline-flex items-center rounded border px-1.5 py-px text-xs font-semibold', STATE_BADGE[x.tone])}>
                      {t(stateKey(x.state))}
                    </span>
                  </TableCell>
                  <TableCell className="pe-3 text-xs whitespace-normal text-muted-foreground sm:pe-4">
                    <span className="flex flex-col gap-0.5">
                      {note && <span className={x.tone === 'legacyOn' || x.conflict ? 'font-medium text-amber-800 dark:text-amber-300' : undefined}>{t(note)}</span>}
                      {x.negotiated && (
                        <span className="inline-flex items-center gap-1 font-medium text-foreground/80">
                          <span aria-hidden="true" className="size-1.5 rounded-full bg-current" />{t('tlsv.negotiatedShort')}
                        </span>
                      )}
                      {inferred && <span>{t('tlsv.sec.inferred')}</span>}
                      {!note && !x.negotiated && !inferred && <span aria-hidden="true">—</span>}
                    </span>
                  </TableCell>
                </TableRow>
              )
            })}
          </TableBody>
        </Table>
      )}

      <dl className="m-0 grid gap-x-6 gap-y-2.5 p-3 text-sm sm:grid-cols-2 sm:p-4">
        <Fact label={t('tlsv.negotiated')}>
          {view.negotiated ? (
            <>
              <span data-slot="tls-versions-section-negotiated" className="font-mono text-xs break-all">TLS {view.negotiated}{cipher ? ` · ${cipher}` : ''}</span>
              {browserMode && <span className="mt-0.5 block text-xs text-muted-foreground">{t('tlsv.browserModeNote')}</span>}
            </>
          ) : <span className="text-muted-foreground">{t('tlsv.negotiatedUnknown')}</span>}
        </Fact>
        {measured && <Fact label={t('tlsv.ocsp')}>{t(`tlsv.ocspVal.${view.ocsp}`)}</Fact>}
        {measured && (
          <Fact label={t('tlsv.weak')}>
            <span className={view.weak === 'on' ? 'font-medium text-destructive' : undefined}>{t(`tlsv.weakVal.${view.weak}`)}</span>
            {view.weakSuite && <span className="mt-0.5 block font-mono text-xs break-all text-destructive">{view.weakSuite}</span>}
          </Fact>
        )}
        <Fact label={t('tlsv.lastProbe')}>
          {view.probedAt ? (
            <span data-slot="tls-versions-section-probed">
              {formatDateSec(view.probedAt)} ({relTimeOrRaw(view.probedAt, t)})
              {view.via && <span className="text-muted-foreground"> · {t(`tlsv.via.${view.via}`)}</span>}
              {profile?.status && <span className="text-muted-foreground"> · {t(`tlsg.sec.status.${STATUS_KEYS.includes(profile.status) ? profile.status : 'FAILED'}`)}</span>}
              {profile?.trigger === 'MANUAL' && <span className="text-muted-foreground"> · {t('tlsg.sec.manualScan')}</span>}
            </span>
          ) : <span className="text-muted-foreground">{t('tlsv.sec.never')}</span>}
        </Fact>
      </dl>
    </Card>
  )
}

function Fact({ label, children }) {
  return (
    <div className="min-w-0">
      <dt className="text-xs text-muted-foreground">{label}</dt>
      <dd className="m-0 [overflow-wrap:anywhere]">{children}</dd>
    </div>
  )
}
