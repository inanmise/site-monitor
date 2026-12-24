import { ChevronRight, Cpu, MemoryStick, Package } from 'lucide-react'
import { Button } from '@/components/shadcn/button'
import { formatDate } from '../../../api/client'
import { dateLocale, formatPercent } from '../../../i18n/dateLocale.js'
import { ProgressBar } from '../../ui/Progress.jsx'
import MiniChart from '../MiniChart'
import ToneBadge from '../ToneBadge.jsx'
import { EnvBadge } from '../releases/DeployBadges.jsx'
import { HEALTH_THRESHOLDS, MEMORY_PCT, formatDurationShort } from './healthModel.js'
import { CARD_GRID, CHART_GRID, ERR_T, OK_T, WARN_T, KvList, PodChip, SectionError, SubTitle, SysCard } from './HealthParts.jsx'

/**
 * Uygulama ve JVM bölümü: sürüm/örnek kartı, JVM bellek kartı ve son 24 saatin CPU / heap / thread grafikleri
 * (MiniChart → tıklanınca ChartModal). Metrik ucu düşerse grafiklerin yerinde hata bloğu + "Tekrar dene".
 * Hepsi BU POD'undur (2026-10-23, çok pod R2b, MP-37a / N5): grafikler ayrı istekle gelir ve başka pod'a düşebilir — her biri
 * yanıtlayan pod'la etiketlenir; pod başına kalıcı seriler Metrikler sayfasında.
 */
export default function SystemSection({ t, health, metrics, metricsPod, metricsError, onRetry, onOpenChart, onOpenMetrics }) {
  const { build, memory, scheduler } = health || {}
  const servedPod = health?.served_by_pod || health?.served_by || scheduler?.instance_id || null
  // Oturum deposu (2026-10-09): jdbc = veritabanı (pod yeniden başlayınca oturum sürer), memory = pod belleği
  const sessionStore = health?.session_store
  // Bellek okunamadıysa (alan yok / yüzde sayı değil) BİLİNMİYOR — yeşil değil (inceleme 2026-12-24)
  const memLevel = !memory || !Number.isFinite(memory.used_pct) ? 'unknown'
    : memory.used_pct >= MEMORY_PCT.crit ? 'crit' : memory.used_pct >= MEMORY_PCT.warn ? 'warn' : undefined
  const memTone = memLevel === 'crit' ? ERR_T : memLevel === 'warn' ? WARN_T : memLevel === 'unknown' ? 'text-muted-foreground' : OK_T
  const mono = 'font-mono'
  const monoSm = 'font-mono text-xs'
  const chart = (label, key, unit, color, thresholds, maxY) => {
    const data = (metrics || []).map((p) => ({ ts: p.ts, value: p[key] }))
    return (
      <MiniChart label={label} unit={unit} color={color} maxY={maxY} data={data}
        thresholds={thresholds} breachLabel={thresholds ? t('sys.breach') : null}
        onClick={() => onOpenChart({ label, unit, color, maxY, data })} />
    )
  }
  return (
    <div className="flex flex-col gap-4">
      <div className={CARD_GRID}>
        <SysCard icon={Package} iconClass="text-primary" title={t('health.buildTitle')} cardKey="build"
          right={build?.environment && <EnvBadge env={build.environment} />}>
          <KvList>
            <dt>{t('sys.buildVersion')}</dt>
            <dd className={mono}>{build?.version ? `v${build.version}` : '—'}</dd>
            <dt>{t('sys.buildCommit')}</dt>
            <dd className={mono}>{build?.commit || '—'}</dd>
            {build?.image_version && (<><dt>{t('health.buildImage')}</dt><dd className={mono}>{build.image_version}</dd></>)}
            {build?.helm_revision != null && (<><dt>{t('deploy.helm')}</dt><dd className={mono}>{build.helm_revision}</dd></>)}
            <dt>{t('deploy.uptime')}</dt>
            <dd>{build?.uptime_seconds != null ? formatDurationShort(build.uptime_seconds, t) : '—'}
              {build?.started_at && <span className="text-muted-foreground"> · {t('health.uptimeSince', formatDate(build.started_at))}</span>}</dd>
            <dt>{t('hmp.servingPod')}</dt>
            <dd className={`${monoSm} [overflow-wrap:anywhere]`} data-slot="serving-pod">{servedPod || '—'}
              {scheduler?.instance_id && scheduler.instance_id !== servedPod && <span className="block text-muted-foreground">{scheduler.instance_id}</span>}</dd>
            {sessionStore?.store && (
              <>
                <dt>{t('health.sessionStore')}</dt>
                <dd data-slot="session-store" data-store={sessionStore.store} className="flex flex-wrap items-center gap-1.5">
                  <ToneBadge tone={sessionStore.store === 'jdbc' ? 'success' : 'warning'} className="font-semibold">
                    {t(sessionStore.store === 'jdbc' ? 'health.sessionStoreJdbc' : 'health.sessionStoreMemory')}
                  </ToneBadge>
                  <span className="text-muted-foreground">
                    {sessionStore.store === 'jdbc'
                      ? (sessionStore.live != null ? t('health.sessionStoreLive', sessionStore.live) : '')
                      : t('health.sessionStoreMemoryHint')}
                  </span>
                </dd>
              </>
            )}
            {/* Denetim izi yedek dosyası (H paketi 2026-11-26, yönetim B7): DB'ye yazılamayıp YANITLAYAN pod'un dosyasında bekleyen
                kayıt — sayı o pod'undur (küme toplamı değil), pod adıyla. -1 = sayılamadı (bilinmiyor ≠ temiz). Eski sunucu alanı
                göndermez → satır yok. */}
            {typeof health?.audit_fallback_pending === 'number' && (
              <AuditFallbackRow t={t} pending={health.audit_fallback_pending} pod={health.audit_fallback_pending_pod || servedPod} />
            )}
            {/* Kuantum geçişi F3: gömülü Chrome Root Store kataloğu (sürüm + tarih); 90 günden eskiyse uyarı. Eski sunucu → satır yok. */}
            {health?.pqc_catalog && typeof health.pqc_catalog === 'object' && (
              <PqcCatalogRow t={t} catalog={health.pqc_catalog} />
            )}
          </KvList>
        </SysCard>

        <SysCard icon={MemoryStick} iconClass={memTone} title={t('sys.memTitle')} cardKey="memory" alarm={memLevel === 'crit'}
          right={memory && <ToneBadge tone={memLevel === 'crit' ? 'danger' : memLevel === 'warn' ? 'warning' : memLevel === 'unknown' ? 'muted' : 'success'} className="font-semibold" data-slot="mem-badge" data-level={memLevel || 'ok'}>{memLevel === 'unknown' ? '—' : formatPercent(memory.used_pct)}</ToneBadge>}>
          <PodChip t={t} pod={servedPod} />
          {memory ? (
            <>
              <ProgressBar value={memory.used_pct} max={100} size="sm" showValue label={t('sys.memUsed')} tone={memLevel === 'unknown' ? undefined : memLevel} />
              <KvList>
                <dt>{t('sys.memUsed')}</dt><dd>{memory.used_mb} MB</dd>
                <dt>{t('sys.memFree')}</dt><dd>{memory.free_mb} MB</dd>
                <dt>{t('sys.memTotal')}</dt><dd>{memory.total_mb} MB</dd>
                <dt>{t('sys.memMax')}</dt><dd>{memory.max_mb} MB</dd>
              </KvList>
            </>
          ) : <p className="text-[0.9em] text-muted-foreground">{t('sys.poolUnavailable')}</p>}
        </SysCard>
      </div>

      <div className="flex flex-col gap-2 sm:flex-row sm:flex-wrap sm:items-center sm:justify-between">
        <SubTitle className="mt-0"><Cpu size={14} aria-hidden="true" className="text-primary" />{t('health.sectionCpu')} · {t('sys.metricsTitle')}</SubTitle>
        <div className="flex flex-wrap items-center gap-2">
          {!metricsError && <PodChip t={t} pod={metricsPod} />}
          {onOpenMetrics && (
            <Button type="button" variant="outline" size="sm" onClick={onOpenMetrics} className="pointer-coarse:h-10" data-slot="jvm-open-metrics">
              {t('hmp.openMetrics')}<ChevronRight aria-hidden="true" />
            </Button>
          )}
        </div>
      </div>
      {metricsError ? (
        <SectionError t={t} onRetry={onRetry} />
      ) : (
        <div className={CHART_GRID} data-slot="jvm-charts">
          {chart(t('sys.cpuProcess'), 'cpu_process', '%', '#4f9cf9', HEALTH_THRESHOLDS.cpu, 100)}
          {chart(t('sys.heapPct'), 'heap_pct', '%', '#10b981', HEALTH_THRESHOLDS.heap, 100)}
          {chart(t('sys.threads'), 'threads', '', '#a78bfa', null, undefined)}
        </div>
      )}
    </div>
  )
}

/**
 * Chrome Root Store kataloğu satırı (kuantum geçişi F3): sürüm + alınma tarihi; `stale === true` → uyarı rozeti ve
 * yenileme betiği adı. Tazelik bilinmiyorsa (alan yok) yalnız künye — asla yeşil "taze" rozeti yok.
 */
function catalogDay(iso) {
  const d = new Date(`${iso}T00:00:00Z`)
  return Number.isNaN(d.getTime()) ? '—'
    : d.toLocaleDateString(dateLocale(), { day: 'numeric', month: 'long', year: 'numeric', timeZone: 'UTC' })
}

function PqcCatalogRow({ t, catalog }) {
  const version = typeof catalog.version === 'number' ? catalog.version : null
  const retrieved = typeof catalog.retrieved === 'string' ? catalog.retrieved : null
  const stale = catalog.stale === true
  return (
    <>
      <dt>{t('health.pqcCatalog')}</dt>
      <dd data-slot="pqc-catalog" data-stale={stale ? 'true' : catalog.stale === false ? 'false' : 'unknown'}
        className="flex flex-wrap items-center gap-1.5 [overflow-wrap:anywhere]">
        <span>{t('health.pqcCatalogValue', version ?? '—', retrieved ? catalogDay(retrieved) : '—')}</span>
        {stale && (
          <ToneBadge tone="warning" className="h-auto overflow-visible rounded-md font-semibold whitespace-normal">
            {t('health.pqcCatalogStale', catalog.age_days ?? '—')}
          </ToneBadge>
        )}
        {stale && <code className="font-mono text-xs text-muted-foreground">scripts/refresh-chrome-root-store.sh</code>}
      </dd>
    </>
  )
}

/**
 * Denetim izi yedek dosyası satırı (H paketi 2026-11-26): bekleyen sayı + hangi pod'un dosyası. Bekleyen varsa uyarı tonu
 * (pod DB okunabilir olunca kendiliğinden geri aktarır; `.failed` dosyaları elle incelenir), sayılamadıysa uyarı tonu
 * "sayılamadı" — asla yeşil "temiz". Sıfır = düz metin.
 */
function AuditFallbackRow({ t, pending, pod }) {
  const unknown = pending < 0
  return (
    <>
      <dt>{t('health.auditFallback')}</dt>
      <dd data-slot="audit-fallback" data-pending={unknown ? 'unknown' : String(pending)}
        className="flex flex-wrap items-center gap-1.5">
        {unknown || pending > 0 ? (
          <ToneBadge tone="warning" className="h-auto overflow-visible rounded-md font-semibold whitespace-normal">
            {unknown ? t('health.auditFallbackUnknown') : t('health.auditFallbackPending', pending)}
          </ToneBadge>
        ) : <span>{t('health.auditFallbackNone')}</span>}
        {pod && (
          <span data-slot="audit-fallback-pod" className="font-mono text-xs text-muted-foreground [overflow-wrap:anywhere]">
            {t('health.auditFallbackPod', pod)}
          </span>
        )}
      </dd>
    </>
  )
}
