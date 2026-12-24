import { lazy, Suspense, useState } from 'react'
import { ChevronDown, ListOrdered, ListTree, RefreshCw, ShieldAlert, ShieldCheck, ShieldQuestion, ShieldX, Unplug } from 'lucide-react'
import { formatDate } from '../api/client'
import { useT } from '../i18n/index.jsx'
import AlertBanner from './ui/AlertBanner.jsx'
import SegmentedControl from './ui/SegmentedControl.jsx'
import { LoadingBlock, Spinner } from './ui/Progress.jsx'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import { Card } from '@/components/shadcn/card'
import { Collapsible, CollapsibleContent, CollapsibleTrigger } from '@/components/shadcn/collapsible'
import { cn } from '@/lib/utils'
import SslCheckGroups, { SslStatusIcon } from './certmodal/SslCheckGroups.jsx'
import SslChainView from './certmodal/SslChainView.jsx'
import { ST, STARTTLS_DIALECTS, buildChain, buildConnectionError, buildSslGroups, buildVerdict, isUploadResult, prettyTls, pqKexStatus, pqRows } from './certmodal/sslModel.js'
import { previewTarget } from './certmodal/certHierarchyModel.js'
import PqcSslCard from './pqc/PqcSslCard.jsx'
import PqcCertSection from './pqc/PqcCertSection.jsx'

// Tarayıcı gibi hiyerarşi (2026-10-07) yalnız manuel kayıtta ve istenince yüklenir — ağ satırının paketine girmez.
const ManualCertHierarchy = lazy(() => import('./certmodal/ManualCertHierarchy.jsx'))
// Ağ sertifikasının hiyerarşisi (2026-10-12) — aynı desen: yalnız seçilince ayrı parça olarak yüklenir
const NetworkCertHierarchy = lazy(() => import('./certmodal/NetworkCertHierarchy.jsx'))
// Hiyerarşi sonuçları önizleme yanıtına (nesne kimliği) bağlı — MODÜL düzeyinde: pencere sekmeleri arasında gidip gelmek
// paneli yeniden kurar ama aynı önizleme için yeniden el sıkışma yapılmaz; önizleme nesnesi düşünce kayıt da çöpe gider.
const hierarchyCache = new WeakMap()

/**
 * Sertifika penceresi → "SSL Kontrol" sekmesi (2026-09-28 shadcn yeniden tasarım). Canlı el sıkışmasının
 * (`GET /api/check-preview/{domain}`) sonucunu üç katmanda gösterir:
 *   1) HÜKÜM kartı — tek bakışta "her şey yolunda / dikkat / sorun var" + gerekçe (düz dille) + künye çipleri
 *      (kalan gün, TLS sürümü, düzenleyen, IP, kontrol anı) + "Yeniden kontrol et";
 *   2) GRUPLU kontrol listesi (Sertifika · Güven ve zincir · Bağlantı) — ui: certmodal/SslCheckGroups;
 *   3) ZİNCİR — sunucu sertifikası → ara → kök kartları — ui: certmodal/SslChainView;
 * ve katlanır "Bağlantı ayrıntıları" (bağlanılan adres, yol, süre, ALPN, HTTPS yanıt kodu, güven hatası).
 *
 * Hükümler sunucudan (`assessment`, `security_flags` — CertificateHealthRules); model: certmodal/sslModel.js.
 * Bağlantı kurulamadıysa (`status: 'error'`) hata sınıfına göre düz dille açıklama + çözülen IP'ler + deneme sayısı.
 * Sol renk şeridi YOK: durum rozet/simgeyle; sorunlu hüküm kartın TÜM çerçevesiyle vurgulanır.
 *
 * Props: `data` (check-preview yanıtı), `onRecheck` (isteğe bağlı — verilirse "Yeniden kontrol et"), `rechecking`,
 * `recheckError` (yeniden kontrol başarısız olduysa eski sonuç ekranda kalır, üstte uyarı).
 * Test kancaları: `data-slot="ssl-panel"` (+ `data-source="upload"` manuelde), hüküm `data-slot="ssl-verdict"` + `data-tone`,
 * hata `data-slot="ssl-error"`.
 *
 * MANUEL (dosyadan yüklenen) sertifika (2026-10-07): veri `/check-preview`'ın ÇEVRİM-DIŞI sonucudur (`via: 'upload'`) —
 * aynı hüküm kartı, aynı Sertifika · Güven ve zincir grupları, aynı zincir kartları; "Bağlantı" grubu, alan adı eşleşmesi
 * ve bağlantı ayrıntıları HİÇ çizilmez ("bilinmiyor" diye de değil). Canlı kontrol dili yok: düğme "Yeniden değerlendir".
 *
 * HİYERARŞİ görünümü (2026-10-07, kullanıcı isteği; YALNIZ manuel): zincir bölümünün üstünde "Zincir" (SslChainView —
 * varsayılan) | "Hiyerarşi (tarayıcı gibi)" seçici (ui/SegmentedControl). Hiyerarşi, güncel sürümün zincirini
 * `GET /manual-certs/{id}/versions/{vid}/chain` ile çeker (önizlemenin `inventory_id` + `manual_version_id`'si; yoksa
 * kayıt alan adından) ve certmodal/CertHierarchyView ile kök → ara → yaprak çizer. Seçim `chainView` / `onChainViewChange`
 * ile dışarıda tutulabilir (sertifika penceresi oturum boyunca hatırlar); verilmezse bileşen içi.
 *
 * AĞ satırında hiyerarşi (2026-10-12, kullanıcı isteği: "otomatik çekilen sertifikalarda da aynı gösterim, mevcut işlevleri
 * bozmadan"): `networkHierarchyDomain` verilirse (sertifika penceresi, envanter kaydı — ad-hoc önizlemede verilmez) aynı
 * seçici ağ satırında da çizilir; "Hiyerarşi" `GET /certificates/{domain}/hierarchy` ile sunucunun sunduğu zinciri okur,
 * kökü güven deposundan tamamlar (certmodal/NetworkCertHierarchy). Varsayılan yine "Zincir"; prop yoksa ağ satırı eskisi gibi.
 */

const VERDICT = {
  ok: { Icon: ShieldCheck, box: 'border-success/40 bg-success/5 dark:bg-success/10', ink: 'bg-success/15 text-success dark:bg-success/20' },
  warn: { Icon: ShieldAlert, box: 'border-amber-500/50 bg-amber-500/5 dark:bg-amber-500/10', ink: 'bg-amber-500/15 text-amber-700 dark:bg-amber-500/20 dark:text-amber-300' },
  fail: { Icon: ShieldX, box: 'border-destructive/50 bg-destructive/5 dark:bg-destructive/10', ink: 'bg-destructive/10 text-destructive dark:bg-destructive/20' },
  unknown: { Icon: ShieldQuestion, box: 'bg-muted/30', ink: 'bg-muted text-muted-foreground' },
}
const BTN = 'max-sm:h-10 pointer-coarse:h-10'

function RecheckButton({ onRecheck, rechecking, t, label, upload = false }) {
  if (!onRecheck) return null
  return (
    <Button type="button" variant="outline" size="sm" className={cn(BTN, 'gap-1.5')} onClick={onRecheck}
      disabled={rechecking} aria-busy={rechecking || undefined}>
      {rechecking ? <Spinner size={14} inline decorative /> : <RefreshCw aria-hidden="true" className="size-4" />}
      {rechecking ? t(upload ? 'sslv.m.rechecking' : 'sslv.rechecking') : (label || t(upload ? 'sslv.m.recheck' : 'sslv.recheck'))}
    </Button>
  )
}

function Fact({ children, className }) {
  return (
    <Badge variant="outline" className={cn('h-auto max-w-full gap-1 py-0.5 font-normal whitespace-normal [overflow-wrap:anywhere]', className)}>
      {children}
    </Badge>
  )
}

function CheckedLine({ data, t }) {
  const upload = isUploadResult(data)
  const parts = upload ? [
    data.checked_at ? t('sslv.m.checkedAt', formatDate(data.checked_at)) : null,
    data.manual_version != null ? t('sslv.m.version', data.manual_version) : null,
  ].filter(Boolean) : [
    data.checked_at ? t('sslv.checkedAt', formatDate(data.checked_at)) : null,
    data.via ? t(data.via === 'proxy' ? 'sslv.via.proxy' : 'sslv.via.direct') : null,
    Number.isFinite(data.elapsed_ms) ? t('sslv.elapsed', data.elapsed_ms) : null,
  ].filter(Boolean)
  if (!parts.length) return null
  return <p data-slot="ssl-checked" className="text-xs text-muted-foreground">{parts.join(' · ')}</p>
}

function Verdict({ data, verdict, onRecheck, rechecking, t }) {
  const v = VERDICT[verdict.tone] ?? VERDICT.ok
  const upload = isUploadResult(data)
  const reasons = verdict.tone === ST.FAIL ? verdict.problems : verdict.tone === ST.WARN ? verdict.attention : []
  const days = typeof data.days_remaining === 'number' ? data.days_remaining : null
  const tls = prettyTls(data.tls_version)
  const issuer = data.issuer_cn || data.issuer
  const ip = data.peer_ip && data.via !== 'proxy' ? data.peer_ip : data.resolved_ip
  // Kuantum sonrası anahtar değişimi + Chrome 2027 P-256 CA — sayfanın başlıca sorusu; ayrıntı satırı "Bağlantı" /
  // "Güven" grubunda, kafada da tek bakışta görünür. Alan yoksa (eski kayıt, proxy, hafif kontrol) çip yok.
  const pq = data.pq_key_exchange ? pqKexStatus(data.pq_key_exchange) : null
  const p256 = String(data.chrome_p256_ca || '').toUpperCase() === 'AFFECTED'
  return (
    <Card data-slot="ssl-verdict" data-tone={verdict.tone}
      className={cn('min-w-0 gap-3 px-4 py-4 shadow-none sm:px-5', v.box)}>
      <div className="flex min-w-0 flex-col gap-3 sm:flex-row sm:items-start">
        <span className={cn('flex size-11 shrink-0 items-center justify-center rounded-full', v.ink)} aria-hidden="true">
          <v.Icon className="size-6" />
        </span>
        <div className="flex min-w-0 flex-1 flex-col gap-1">
          <h3 className="text-base leading-snug font-semibold">{t(`sslv.verdict.${verdict.tone}`)}</h3>
          {reasons.length > 0 ? (
            <ul data-slot="ssl-verdict-reasons" className="flex flex-col gap-1 text-sm">
              {reasons.map((r) => (
                <li key={r.key} className="flex min-w-0 items-start gap-1.5">
                  <SslStatusIcon status={r.status} className="mt-0.5 size-4" />
                  <span className="min-w-0 [overflow-wrap:anywhere]">{t(r.textKey, ...r.args)}</span>
                </li>
              ))}
            </ul>
          ) : (
            <p className="text-sm text-muted-foreground [overflow-wrap:anywhere]">
              {t(verdict.tone === ST.UNKNOWN
                ? (upload ? 'sslv.m.verdict.unknownDetail' : 'sslv.verdict.unknownDetail')
                : (upload ? 'sslv.m.verdict.okDetail' : 'sslv.verdict.okDetail'), data.domain || '')}
            </p>
          )}
          <p data-slot="ssl-verdict-score" className="text-xs text-muted-foreground">
            {t('sslv.verdict.passed', verdict.passed, verdict.total)}
            {verdict.unknown > 0 && <> · {t('sslv.verdict.unknownCount', verdict.unknown)}</>}
            {verdict.advice.length > 0 && <> · {t('sslv.verdict.advice', verdict.advice.length)}</>}
          </p>
        </div>
        <div className="flex shrink-0 sm:self-start">
          <RecheckButton onRecheck={onRecheck} rechecking={rechecking} t={t} upload={upload} />
        </div>
      </div>
      <div data-slot="ssl-facts" className="flex min-w-0 flex-wrap gap-1.5">
        {days != null && (
          <Fact className={cn('font-semibold', days < 0 ? 'border-destructive/40 text-destructive' : '')}>
            {days < 0 ? t('sslv.expiredBadge') : t('sslv.daysLeft', days)}
          </Fact>
        )}
        {tls && <Fact>{tls}</Fact>}
        {pq && (
          <Fact className={cn(pq === ST.OK ? 'border-emerald-500/40 text-emerald-700 dark:text-emerald-400'
            : pq === ST.WARN ? 'border-amber-500/50 text-amber-700 dark:text-amber-400' : '')}>
            <span data-slot="ssl-fact-pq" data-status={pq}>{t(`sslv.fact.pq.${pq}`)}</span>
          </Fact>
        )}
        {p256 && (
          <Fact className="border-amber-500/50 text-amber-700 dark:text-amber-400">
            <span data-slot="ssl-fact-p256">{t('sslv.fact.chromeP256')}</span>
          </Fact>
        )}
        {issuer && <Fact>{t('sslv.fact.issuer', issuer)}</Fact>}
        {ip && <Fact className="font-mono">{ip}{data.port && data.port !== 443 ? `:${data.port}` : ''}</Fact>}
      </div>
      <CheckedLine data={data} t={t} />
    </Card>
  )
}

/** Katlanır bağlantı ayrıntıları — ölçülen ama hüküm taşımayan alanlar (yol, süre, ALPN, yanıt kodu, güven hatası). */
function ConnectionDetails({ data, t }) {
  const [open, setOpen] = useState(false)
  const rows = [
    data.peer_ip && [t('sslv.f.peer'), `${data.peer_ip}${data.peer_port ? `:${data.peer_port}` : ''}`, true],
    data.source_ip && [t('sslv.f.source'), `${data.source_ip}${data.source_port ? `:${data.source_port}` : ''}`, true],
    data.via && [t('sslv.f.route'), t(data.via === 'proxy' ? 'sslv.via.proxy' : 'sslv.via.direct')],
    data.port && [t('sslv.f.port'), String(data.port), true],
    data.tls_mode_used && [t('sslv.f.tlsMode'), data.tls_mode_used, true],
    data.alpn && [t('sslv.f.alpn'), data.alpn, true],
    data.http_status != null && [t('sslv.f.httpStatus'), String(data.http_status), true],
    Number.isFinite(data.elapsed_ms) && [t('sslv.f.elapsed'), t('sslv.elapsed', data.elapsed_ms)],
    data.trust_error && [t('sslv.f.trustError'), data.trust_error, true],
  ].filter(Boolean)
  if (!rows.length) return null
  return (
    <Collapsible open={open} onOpenChange={setOpen} data-slot="ssl-connection" className="flex min-w-0 flex-col gap-2">
      <CollapsibleTrigger asChild>
        <Button type="button" variant="ghost" size="sm" className={cn(BTN, '-mx-2 w-fit justify-start gap-1.5 px-2 text-[13px] font-medium text-muted-foreground')}>
          <ChevronDown aria-hidden="true" className={cn('size-4 transition-transform motion-reduce:transition-none', !open && '-rotate-90')} />
          {t('sslv.connTitle')}
        </Button>
      </CollapsibleTrigger>
      <CollapsibleContent>
        <dl className="grid grid-cols-1 gap-x-4 gap-y-2.5 rounded-lg border bg-card p-3 sm:grid-cols-2 lg:grid-cols-3">
          {rows.map(([label, value, mono]) => (
            <div key={label} className="flex min-w-0 flex-col gap-0.5">
              <dt className="text-[11px] font-semibold tracking-wide text-muted-foreground uppercase">{label}</dt>
              <dd className={cn('min-w-0 text-[13px] [overflow-wrap:anywhere]', mono && 'font-mono text-xs')}>{value}</dd>
            </div>
          ))}
        </dl>
      </CollapsibleContent>
    </Collapsible>
  )
}

/** Bağlantı kurulamadı (`status: 'error'`): hata sınıfına göre düz dille neden + ham ileti + IP'ler + deneme sayısı. */
function ConnectionError({ data, onRecheck, rechecking, t }) {
  const e = buildConnectionError(data)
  // Paket F4: STARTTLS ucu — sertifika kontrolü STARTTLS konuşmaz (hata kalır); PQ sondası ön konuşmayla ölçtü.
  const starttls = STARTTLS_DIALECTS.includes(data.pq_starttls) || data.pq_starttls === 'PROXY'
  const pq = pqRows(data)
  return (
    <Card data-slot="ssl-error" data-tone="fail"
      className="min-w-0 gap-3 border-destructive/50 bg-destructive/5 px-4 py-4 shadow-none sm:px-5 dark:bg-destructive/10">
      <div className="flex min-w-0 flex-col gap-3 sm:flex-row sm:items-start">
        <span className="flex size-11 shrink-0 items-center justify-center rounded-full bg-destructive/10 text-destructive dark:bg-destructive/20" aria-hidden="true">
          <Unplug className="size-6" />
        </span>
        <div className="flex min-w-0 flex-1 flex-col gap-1">
          <h3 className="text-base leading-snug font-semibold">{t('ssl.errorTitle')}</h3>
          <p className="text-sm [overflow-wrap:anywhere]">{t(e.classKey)}</p>
        </div>
        <div className="flex shrink-0 sm:self-start">
          <RecheckButton onRecheck={onRecheck} rechecking={rechecking} t={t} label={t('sslv.retry')} />
        </div>
      </div>
      {e.message && (
        <div className="flex min-w-0 flex-col gap-1">
          <span className="text-[11px] font-semibold tracking-wide text-muted-foreground uppercase">{t('sslv.err.message')}</span>
          <code data-slot="ssl-error-message" className="block rounded-md bg-muted px-2.5 py-2 font-mono text-xs whitespace-pre-wrap [overflow-wrap:anywhere]">{e.message}</code>
        </div>
      )}
      <div className="flex min-w-0 flex-wrap gap-1.5">
        {data.port && <Fact className="font-mono">{t('sslv.f.port')} {data.port}</Fact>}
        {e.stage && <Fact>{t('sslv.err.stage', e.stage)}</Fact>}
        {e.attempts && <Fact>{t('sslv.err.attempts', e.attempts)}</Fact>}
        {e.ips.map((ip) => <Fact key={ip} className="font-mono">{ip}</Fact>)}
      </div>
      <CheckedLine data={data} t={t} />
      {starttls && (
        <p data-slot="ssl-error-starttls" className="text-sm text-muted-foreground [overflow-wrap:anywhere]">
          {t('sslv.err.starttls')}
        </p>
      )}
      {pq.length > 0 && <SslCheckGroups groups={[{ key: 'pq', rows: pq }]} />}
    </Card>
  )
}

/**
 * Manuel kaydın zincir bölümü: görünüm seçici + seçilen görünüm. Hiyerarşi tembel yüklenir (yalnız seçilince).
 */
function UploadChainArea({ data, chain, view, onViewChange, t }) {
  const target = previewTarget(data)
  return (
    <div data-slot="ssl-chain-area" data-view={view} className="flex min-w-0 flex-col gap-3">
      <SegmentedControl value={view} onChange={onViewChange} ariaLabel={t('chier.viewToggle')}
        className="max-w-full self-start" itemClassName="max-sm:h-10 pointer-coarse:h-10"
        options={[
          { value: 'chain', label: t('chier.view.chain'), icon: ListOrdered },
          { value: 'hierarchy', label: t('chier.view.hierarchy'), icon: ListTree },
        ]} />
      {view === 'hierarchy' ? (
        <Suspense fallback={<LoadingBlock label={t('chier.loading')} fullWidth />}>
          <ManualCertHierarchy domain={data.domain || null}
            inventoryId={target?.inventoryId ?? null} versionId={target?.versionId ?? null} />
        </Suspense>
      ) : (
        <SslChainView chain={chain} trustStatus={data.trust_status} />
      )}
    </div>
  )
}

/**
 * Ağ kaydının zincir bölümü (2026-10-12): aynı seçici + seçilen görünüm. Hiyerarşi sonucu önizleme verisine bağlı önbellekte
 * (WeakMap) tutulur — görünümler arasında gidip gelmek sunucuya yeniden bağlanmaz.
 */
/** Önizlemenin başarılı yolu — hiyerarşi aynı yoldan okunur (kontrolün TLS kipi / proxy geri düşüşüyle başaran hostlar). */
function routeOf(data) {
  const r = {}
  if (data?.tls_mode_used === 'browser' || data?.tls_mode_used === 'default') r.tlsMode = data.tls_mode_used
  if (data?.via === 'proxy' || data?.via === 'direct') r.via = data.via
  return Object.keys(r).length ? r : null
}

function NetworkChainArea({ data, chain, view, onViewChange, domain, cache, t }) {
  return (
    <div data-slot="ssl-chain-area" data-view={view} className="flex min-w-0 flex-col gap-3">
      <SegmentedControl value={view} onChange={onViewChange} ariaLabel={t('chier.viewToggle')}
        className="max-w-full self-start" itemClassName="max-sm:h-10 pointer-coarse:h-10"
        options={[
          { value: 'chain', label: t('chier.view.chain'), icon: ListOrdered },
          { value: 'hierarchy', label: t('chier.view.hierarchy'), icon: ListTree },
        ]} />
      {view === 'hierarchy' ? (
        <Suspense fallback={<LoadingBlock label={t('chier.net.loading')} fullWidth />}>
          <NetworkCertHierarchy domain={domain} cache={cache} cacheKey={data} route={routeOf(data)} />
        </Suspense>
      ) : (
        <SslChainView chain={chain} trustStatus={data.trust_status} />
      )}
    </div>
  )
}

export default function SslCheckerPanel({ data, onRecheck, rechecking = false, recheckError = null, chainView, onChainViewChange,
  networkHierarchyDomain = null, pqcGuide = false, pqcPlan = null,
  // Kuantum seviye geçmişi (2026-12-24): `{ domain, onLeave }` → kuantum bölümünde "Son değişiklik" satırı (yalnız ağ kaydı)
  pqcHistory = null }) {
  const t = useT()
  // Manuel kayıtta zincir görünümü: dışarıdan denetlenebilir (pencere oturum boyunca hatırlar), yoksa bileşen içi
  const [ownView, setOwnView] = useState('chain')
  const view = chainView === 'hierarchy' || chainView === 'chain' ? chainView : ownView
  const setView = onChainViewChange || setOwnView
  if (!data) return null
  const upload = isUploadResult(data)

  const banner = recheckError != null && (
    <AlertBanner tone="warning" title={t(upload ? 'sslv.m.recheckFailed' : 'sslv.recheckFailed')} className="mb-0">{recheckError || t('sslv.loadFailedHint')}</AlertBanner>
  )

  if (data.status === 'error') {
    return (
      <div data-slot="ssl-panel" className="flex min-w-0 flex-col gap-4">
        {banner}
        <ConnectionError data={data} onRecheck={onRecheck} rechecking={rechecking} t={t} />
        <ConnectionDetails data={data} t={t} />
      </div>
    )
  }

  const groups = buildSslGroups(data)
  const verdict = buildVerdict(groups)
  const chain = buildChain(data)
  return (
    <div data-slot="ssl-panel" data-source={upload ? 'upload' : undefined} className="flex min-w-0 flex-col gap-4">
      {banner}
      <Verdict data={data} verdict={verdict} onRecheck={onRecheck} rechecking={rechecking} t={t} />
      {/* Sertifika penceresi (2026-12-12, paket F1): seviye özeti yerine "Kuantum geçişi" bölümü — nedenler, son tarih,
          P-256 halkası ve "Nasıl düzeltilir" penceresi. Açık TLS denetim sayfası eski özet kartını gösterir. */}
      {pqcGuide ? <PqcCertSection data={data} plan={pqcPlan} history={pqcHistory} /> : <PqcSslCard data={data} />}
      <div className="grid min-w-0 grid-cols-1 gap-5 lg:grid-cols-[minmax(0,1fr)_minmax(0,1fr)]">
        <SslCheckGroups groups={groups} />
        {upload
          ? <UploadChainArea data={data} chain={chain} view={view} onViewChange={setView} t={t} />
          : networkHierarchyDomain
            ? <NetworkChainArea data={data} chain={chain} view={view} onViewChange={setView} domain={networkHierarchyDomain}
                cache={hierarchyCache} t={t} />
            : <SslChainView chain={chain} trustStatus={data.trust_status} />}
      </div>
      {/* Dosyadan yüklenen sertifikada bağlantı yok — ayrıntı bölümü hiç çizilmez */}
      {!upload && <ConnectionDetails data={data} t={t} />}
    </div>
  )
}
