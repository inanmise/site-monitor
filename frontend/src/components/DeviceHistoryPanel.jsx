import { useState, useEffect, useCallback } from 'react'
import { Monitor, Smartphone, ShieldAlert, LogOut, KeyRound, ChevronRight } from 'lucide-react'
import { api, formatDateSec } from '../api/client'
import { useT } from '../i18n/index.jsx'
import { useToast } from './ui/Toast.jsx'
import { useDialog } from './ui/Dialog.jsx'
import PaginationBar from './ui/PaginationBar.jsx'
import { useServerPagination } from '../hooks/useServerPagination.js'
import StatusBlock from './ui/StatusBlock.jsx'
import CopyButton from './ui/CopyButton.jsx'
import { LoadingBlock } from './ui/Progress.jsx'
import { Button } from '@/components/shadcn/button'
import { Badge } from '@/components/shadcn/badge'
import { Card } from '@/components/shadcn/card'
import { cn } from '@/lib/utils'
import { reasonText } from './myactivity/activityModel.js'

/**
 * Cihaz Geçmişi / Oturum Güvenliği.
 *
 * <p>Airbnb'nin "cihaz geçmişi" düzeninin DÜRÜST uyarlaması. SiteMonitor tek-aktif-oturum
 * modelindedir: kullanıcının aynı anda TEK canlı oturumu olur ve her giriş eski "beni hatırla"
 * kayıtlarını iptal eder. Yani Airbnb'deki "hâlâ açık üç oturum" listesi bizde yapısal olarak
 * yoktur — onun yerine EN FAZLA bir hatırlanan cihaz ve asıl değer olarak giriş GEÇMİŞİ gösterilir.
 * Bunu ekranda da söylüyoruz; olmayan bir yetenek varmış gibi davranmıyoruz.
 *
 * <p>Cihaz özeti SUNUCUDA üretilir ({@code UserAgentSummary}); burada ikinci bir ayrıştırıcı
 * YOKTUR. Tanınamayan cihaz genel "Oturum" etiketiyle çizilir — ham UA listeye asla dökülmez,
 * yalnız satır genişletmesinde görünür.
 */

/** Sunucunun `device` alanı → ikon. Bilinmiyorsa masaüstü ikonu (nötr varsayılan). */
function DeviceIcon({ device, size = 18 }) {
  const Icon = device === 'mobile' ? Smartphone : Monitor
  return <Icon size={size} className="dev-icon" aria-hidden="true" />
}

/** "İstanbul, TR" · "Kurum ağı" · null — private IP'de geo çözülemez, satır boş görünmesin. */
function locationText(row, t) {
  if (row?.location_kind === 'CORPORATE_NETWORK') return t('dev.corporateNetwork')
  const parts = [row?.city, row?.country].filter(Boolean)
  return parts.length ? parts.join(', ') : null
}

/** Meta satırı: "Konum · Zaman" — eksik parça sessizce düşer, ayraç ortada kalmaz. */
function metaLine(parts) {
  return parts.filter(Boolean).join(' · ')
}

function AnomalyChips({ flags, t }) {
  if (!flags?.length) return null
  return (
    <span className="dev-anomalies">
      {flags.map(f => (
        <span key={f} className={`dev-anomaly dev-anomaly--${f.toLowerCase().replace(/_/g, '-')}`}>
          {/* t(key, arg) ikinci argumani YEDEK degil {0} yer tutucusu olarak kullanir; bu yuzden
              TUM bayrak anahtarlari i18n'de tanimli (tanimsizsa anahtarin kendisi basilirdi). */}
          {t(`dev.flag.${f}`)}
        </span>
      ))}
    </span>
  )
}

/**
 * @param userId Verilirse BASKA bir kullanicinin gecmisi gosterilir (admin, SALT-OKUNUR).
 *   Salt-okunurluk ayri bir bayrak DEGIL, bu tek gercekten turetilir — sunucu tarafinda da
 *   admin yolunda eylem ucu yoktur; iki taraf ayni kurala bagli kalir.
 */
export default function DeviceHistoryPanel({ userId = null, onChangePassword = null }) {
  const isAdminView = userId != null
  const t = useT()
  const toast = useToast()
  const { showConfirm } = useDialog()

  const [devices, setDevices] = useState(null)
  const [loading, setLoading] = useState(true)

  const [logins, setLogins] = useState([])
  // Sayfalama standardı (2026-09-26): eskiden `SIZE = 50` + boyut seçicisi çizilen ama `onPageSizeChange` verilmeyen
  // (ÖLÜ) çubuk vardı. Panel ön ayarı (25, seçici çalışır), kullanıcı değişince sayfa 1, API 0-tabanlı.
  const sp = useServerPagination({ listKey: 'device-logins', preset: 'panel', resetDeps: [isAdminView, userId], apiBase: 0 })
  const { apiPage: loginPage, pageSize: loginSize, setTotal: setLoginTotal } = sp
  const [loginsLoading, setLoginsLoading] = useState(false)
  const [expanded, setExpanded] = useState(null)

  const [failed, setFailed] = useState([])
  const [failedOpen, setFailedOpen] = useState(false)
  // Başarısız denemeler okuması (UIA-G4, 2026-10-22): null = okunmadı, 'ok', 'error'. Eskiden okuma düşünce "Başarısız
  // deneme yok" çiziliyordu (güvenlik panelinde "yok" ≠ "okunamadı"); atılan istek yakalanmamış söz reddiydi.
  const [failedState, setFailedState] = useState(null)
  const [retentionDays, setRetentionDays] = useState(null)

  const FAILED_PREVIEW = 50   // "Başarısız denemeler" bölümü: son 50 kayıt (sınırlı önizleme, çubuksuz)

  // Hata durumu ({ message }; mesaj yoksa çizimde i18n yedeği): request() ağ hatasında throw eder — eskiden
  // `setLoading(false)` hiç çalışmıyor, panel sonsuza dek "yükleniyor" kalıyordu; başarısız yanıtta da "kayıt yok"
  // gibi görünen boş kartlar çiziliyordu. Artık hata + Tekrar dene.
  const [devicesError, setDevicesError] = useState(null)
  const [loginsError, setLoginsError] = useState(null)

  const loadDevices = useCallback(async () => {
    try {
      const res = isAdminView ? await api.admin.getUserDevices(userId) : await api.me.getMyDevices()
      if (res?.success) {
        setDevices(res.data || {})
        setDevicesError(null)
        if (res.data?.retention_days) setRetentionDays(res.data.retention_days)
      } else {
        setDevicesError({ message: res?.error || null })
      }
    } catch (e) {
      setDevicesError({ message: e?.message || null })
    } finally {
      setLoading(false)
    }
  }, [isAdminView, userId])
  const retryDevices = () => { setLoading(true); loadDevices() }

  const loadLogins = useCallback(async () => {
    setLoginsLoading(true)
    try {
      const res = isAdminView
        ? await api.admin.getUserDeviceLogins(userId, { page: loginPage, size: loginSize })
        : await api.me.getMyDeviceLogins({ page: loginPage, size: loginSize })
      if (res?.success) {
        setLogins(res.data?.rows ?? [])
        setLoginTotal(res.data?.total ?? 0)
        setLoginsError(null)
        if (res.data?.retention_days) setRetentionDays(res.data.retention_days)
      } else {
        setLoginsError({ message: res?.error || null })
      }
    } catch (e) {
      setLoginsError({ message: e?.message || null })
    } finally {
      setLoginsLoading(false)
    }
  }, [isAdminView, userId, loginPage, loginSize, setLoginTotal])

  const loadFailed = useCallback(async () => {
    try {
      const res = isAdminView
        ? await api.admin.getUserDeviceLogins(userId, { page: 0, size: FAILED_PREVIEW, failed: true })
        : await api.me.getMyDeviceLogins({ page: 0, size: FAILED_PREVIEW, failed: true })
      if (res?.success) { setFailed(res.data?.rows ?? []); setFailedState('ok') } else setFailedState('error')
    } catch {
      setFailedState('error')
    }
  }, [isAdminView, userId])

  useEffect(() => { loadDevices() }, [loadDevices])
  useEffect(() => { loadLogins() }, [loadLogins])

  // Başarısız denemeler YALNIZ bölüm açılınca çekilir — kapalıyken sorgu yapmak boşuna yük.
  // Başka kullanıcının geçmişi (yönetici görünümü) → eski satırlar / durum düşer
  useEffect(() => { setFailedState(null); setFailed([]) }, [loadFailed])
  // Bir kez okunur (hata durumunda Tekrar dene ile); başarısız okuma kendini döngüde yeniden tetiklemez.
  useEffect(() => { if (failedOpen && failedState == null) loadFailed() }, [failedOpen, failedState, loadFailed])

  async function revokeRemembered(row) {
    const ok = await showConfirm({
      title: t('dev.revokeTitle'),
      message: t('dev.revokeMsg', row.ua_summary || t('dev.genericSession')),
      confirmText: t('dev.revokeConfirm'),
      variant: 'danger',
    })
    if (!ok) return
    const res = await api.me.revokeRememberedDevice(row.id)
    if (res?.success) {
      toast.success(t('dev.revokeDone'))
      loadDevices()
    } else {
      toast.error(res?.error || t('dev.revokeFailed'))
    }
  }

  async function logoutOthers() {
    const ok = await showConfirm({
      title: t('dev.logoutOthersTitle'),
      // DÜRÜST metin: tek-oturum modelinde başka canlı oturum zaten olamaz; iptal edilen şey
      // kalıcı (beni hatırla) girişleridir.
      message: t('dev.logoutOthersMsg'),
      confirmText: t('dev.logoutOthersConfirm'),
      variant: 'danger',
    })
    if (!ok) return
    const res = await api.me.logoutOtherDevices()
    if (res?.success) {
      toast.success(t('dev.logoutOthersDone'))
      loadDevices()
    } else {
      toast.error(res?.error || t('dev.revokeFailed'))
    }
  }

  async function reportLogin(row) {
    const ok = await showConfirm({
      title: t('dev.reportTitle'),
      message: t('dev.reportMsg'),
      confirmText: t('dev.reportConfirm'),
      variant: 'danger',
    })
    if (!ok) return
    const res = await api.me.reportSuspiciousLogin(row.id)
    if (!res?.success) { toast.error(res?.error || t('dev.reportFailed')); return }
    // Aynı giriş daha önce bildirildiyse sunucu yeni kayıt açmaz (`duplicate: true`, ilk bildirimin referansı):
    // "gönderildi" denmez — kullanıcı ilk bildirimin geçerli olduğunu ve referansını görür.
    const duplicate = res.duplicate === true
    if (duplicate) toast.info(t('dev.reportDuplicate', res.ref || '—'))
    else toast.success(t('dev.reportDone'))

    // ASIL degerli an: oneriyi metin olarak yazmak yerine dugmeyi onune koymak.
    // Referans numarasi da gosterilir — kullanici destege basvururken soyleyebilsin.
    const wantsRevoke = await showConfirm({
      title: t('dev.afterReportTitle'),
      message: duplicate ? t('dev.afterReportMsgDuplicate', res.ref || '—')
        : res.ref ? t('dev.afterReportMsgRef', res.ref) : t('dev.afterReportMsg'),
      confirmText: t('dev.afterReportRevoke'),
      cancelText: t('dev.afterReportLater'),
      variant: 'danger',
    })
    if (wantsRevoke) {
      const r = await api.me.logoutOtherDevices()
      if (r?.success) { toast.success(t('dev.logoutOthersDone')); loadDevices() }
      else toast.error(r?.error || t('dev.revokeFailed'))
    }
  }

  if (loading) return <LoadingBlock label={t('app.loading')} className="dev-loading" />

  const current = devices?.current ?? {}
  const remembered = devices?.remembered ?? []
  // Cihaz bilgisi hiç okunamadıysa "kayıt yok" gibi görünen boş kartlar yerine hata + Tekrar dene (bölüm 1–2).
  const devicesFailed = devicesError != null && devices == null

  return (
    <div className="dev-panel">
      {devicesFailed ? (
        <section className="dev-section" data-slot="dev-devices-error">
          <h3 className="dev-section-title">{t('dev.thisDeviceTitle')}</h3>
          <StatusBlock tone="danger" role="alert" icon={ShieldAlert}
            description={devicesError.message || t('dev.devicesLoadFailed')}
            actions={<Button type="button" variant="outline" onClick={retryDevices}>{t('dev.retry')}</Button>} />
        </section>
      ) : (<>
      {/* ── 1. Bu cihaz ─────────────────────────────────────────────────── */}
      <section className="dev-section">
        <h3 className="dev-section-title">{t('dev.thisDeviceTitle')}</h3>
        {/* Bu cihaz — shadcn Card (eski .dev-card) */}
        <Card data-slot="dev-card" className="flex-row items-start gap-3 rounded-[10px] px-4 py-3.5 shadow-none">
          <DeviceIcon device={current.device} size={22} />
          <div className="dev-card-body">
            <div className="dev-card-head">
              <span className="dev-card-name">{current.ua_summary || t('dev.genericSession')}</span>
              {/* Rozet YALNIZ kendi gorunumunde: admin baskasinin kaydina bakiyor, o oturum
                  onun "mevcut oturumu" DEGIL. */}
              {!isAdminView && (
                <Badge data-slot="dev-badge" data-kind="current">{t('dev.currentSession')}</Badge>
              )}
              {current.remembered_on_this_device && (
                <Badge variant="outline" data-slot="dev-badge" data-kind="remembered" className="bg-muted text-muted-foreground">{t('dev.rememberedHere')}</Badge>
              )}
            </div>
            {current.known ? (
              <div className="dev-card-meta">
                {metaLine([locationText(current, t), formatDateSec(current.login_at)])}
              </div>
            ) : (
              // Grandfathered kullanıcı (aktif oturum kaydı yok) — ekran çökmez, dürüstçe söyler.
              <div className="dev-card-meta dev-muted">{t('dev.noSessionInfo')}</div>
            )}
            {current.last_seen_at && (
              <div className="dev-card-sub">{t('dev.lastSeen', formatDateSec(current.last_seen_at))}</div>
            )}
          </div>
        </Card>
      </section>

      {/* ── 2. Hatırlanan cihazlar ──────────────────────────────────────── */}
      <section className="dev-section">
        <h3 className="dev-section-title">{t('dev.rememberedTitle')}</h3>
        {remembered.length === 0 ? (
          <StatusBlock tone="neutral" icon={Monitor}
            title={t('dev.noRememberedTitle')} description={t('dev.noRememberedDesc')} />
        ) : (
          <ul className="dev-list">
            {remembered.map(row => (
              <li key={row.id} className="dev-row">
                <DeviceIcon device={row.device} />
                <div className="dev-row-body">
                  <div className="dev-row-head">
                    <span className="dev-row-name">{row.ua_summary || t('dev.genericSession')}</span>
                    {row.is_this_device && (
                      <Badge data-slot="dev-badge" data-kind="current">{t('dev.thisDevice')}</Badge>
                    )}
                  </div>
                  <div className="dev-row-meta">
                    {metaLine([locationText(row, t), row.last_used_at
                      ? t('dev.lastUsed', formatDateSec(row.last_used_at))
                      : t('dev.neverUsed')])}
                  </div>
                </div>
                {!isAdminView && (
                  <Button type="button" variant="ghost" size="sm" className="shrink-0 text-muted-foreground hover:text-foreground pointer-coarse:h-10"
                    aria-label={t('a11y.rowAction', row.ua_summary || t('dev.genericSession'), t('dev.revokeAction'))}
                    onClick={() => revokeRemembered(row)}>
                    {t('dev.revokeAction')}
                  </Button>
                )}
              </li>
            ))}
          </ul>
        )}
      </section>
      </>)}

      {/* ── 3. Giriş geçmişi ────────────────────────────────────────────── */}
      <section className="dev-section">
        <div className="dev-section-head">
          <h3 className="dev-section-title">{t('dev.loginHistoryTitle')}</h3>
          {retentionDays && <span className="dev-retention">{t('dev.retentionNote', retentionDays)}</span>}
        </div>
        {loginsLoading ? <LoadingBlock label={t('app.loading')} className="dev-loading" />
          : loginsError ? (
            <StatusBlock tone="danger" role="alert" icon={ShieldAlert}
              description={loginsError.message || t('dev.loginsLoadFailed')}
              actions={<Button type="button" variant="outline" onClick={() => loadLogins()}>{t('dev.retry')}</Button>} />
          ) : logins.length === 0 ? (
            <StatusBlock tone="neutral" icon={Monitor} title={t('dev.noLogins')} />
          ) : (
            <ul className="dev-list">
              {logins.map(row => (
                <li key={row.id} className="dev-row dev-row--expandable">
                  <DeviceIcon device={row.device} />
                  <div className="dev-row-body">
                    <div className="dev-row-head">
                      <span className="dev-row-name">{row.ua_summary || t('dev.genericSession')}</span>
                      <AnomalyChips flags={row.anomaly_flags} t={t} />
                    </div>
                    <div className="dev-row-meta">
                      {metaLine([locationText(row, t), formatDateSec(row.at)])}
                    </div>
                    {expanded === row.id && (
                      <div className="dev-row-detail">
                        {row.ip && (
                          <div className="dev-detail-line">
                            <span className="dev-detail-key">{t('dev.ip')}</span>
                            <span className="dev-mono">{row.ip}</span>
                            <CopyButton value={row.ip} label={t('dev.copyIp')} copiedLabel={t('err.copied')} className="pointer-coarse:size-10" />
                          </div>
                        )}
                        {row.org && (
                          <div className="dev-detail-line">
                            <span className="dev-detail-key">{t('dev.org')}</span>{row.org}
                          </div>
                        )}
                        {row.ua_raw && (
                          <div className="dev-detail-line">
                            <span className="dev-detail-key">{t('dev.rawUa')}</span>
                            <span className="dev-mono dev-ua-raw">{row.ua_raw}</span>
                          </div>
                        )}
                        {!isAdminView && (
                          <Button type="button" variant="outline" size="xs" className="hover:border-destructive hover:text-destructive pointer-coarse:h-10"
                            aria-label={t('a11y.rowAction', formatDateSec(row.at), t('dev.reportAction'))}
                            onClick={() => reportLogin(row)}>
                            <ShieldAlert size={13} aria-hidden="true" />{t('dev.reportAction')}
                          </Button>
                        )}
                      </div>
                    )}
                  </div>
                  <Button type="button" variant="ghost" size="icon-sm" className="shrink-0 text-muted-foreground pointer-coarse:size-10"
                    aria-expanded={expanded === row.id}
                    aria-label={t('dev.toggleDetailFor', formatDateSec(row.at))}
                    onClick={() => setExpanded(e => (e === row.id ? null : row.id))}>
                    <ChevronRight size={15} aria-hidden="true" className={cn('transition-transform motion-reduce:transition-none', expanded === row.id && 'rotate-90')} />
                  </Button>
                </li>
              ))}
            </ul>
          )}
        <PaginationBar {...sp.bar} />
      </section>

      {/* ── 4. Başarısız denemeler ──────────────────────────────────────── */}
      <section className="dev-section">
        <Button type="button" variant="ghost" className="h-auto justify-start gap-1.5 px-1 py-1 text-[.95em] font-bold has-[>svg]:px-1 pointer-coarse:min-h-10"
          aria-expanded={failedOpen} onClick={() => setFailedOpen(o => !o)}>
          <ChevronRight size={15} aria-hidden="true" className={cn('text-muted-foreground transition-transform motion-reduce:transition-none', failedOpen && 'rotate-90')} />
          {t('dev.failedTitle')}
        </Button>
        {failedOpen && (
          failedState == null
            ? <div className="dev-empty-inline" aria-busy="true">{t('app.loading')}</div>
          : failedState === 'error'
            ? (
              <div data-slot="dev-failed-error">
                <StatusBlock tone="danger" role="alert" icon={ShieldAlert} description={t('dev.failedAttemptsLoadFailed')}
                  actions={<Button type="button" variant="outline" className="pointer-coarse:h-10"
                    onClick={() => { setFailedState(null) }}>{t('dev.retry')}</Button>} />
              </div>
            )
          : failed.length === 0
            ? <div className="dev-empty-inline">{t('dev.noFailed')}</div>
            : (
              <ul className="dev-list dev-list--failed">
                {failed.map(row => (
                  <li key={row.id} className="dev-row dev-row--failed">
                    <DeviceIcon device={row.device} />
                    <div className="dev-row-body">
                      <div className="dev-row-head">
                        <span className="dev-row-name">{row.ua_summary || t('dev.genericSession')}</span>
                        <AnomalyChips flags={row.anomaly_flags} t={t} />
                      </div>
                      <div className="dev-row-meta">
                        {/* Gerekçe çevrilir (Etkinliklerim ile aynı kural) — ham "KOD: Türkçe metin" basılmaz */}
                        {metaLine([locationText(row, t), formatDateSec(row.at),
                          reasonText({ event_type: 'LOGIN_FAILED', outcome: row.outcome, failure_reason: row.failure_reason }, t)])}
                      </div>
                    </div>
                  </li>
                ))}
              </ul>
            )
        )}
      </section>

      {/* ── Güvenlik eylemleri ──────────────────────────────────────────── */}
      {!isAdminView && (
      <section className="dev-actions">
        <Button type="button" variant="destructive" size="sm" className="pointer-coarse:h-10" onClick={logoutOthers}>
          <LogOut size={13} />{t('dev.logoutOthersAction')}
        </Button>
        {/* Eskiden yalniz METINDI: "parolani da degistir" diyip kullaniciyi kendi basina
            birakiyordu. Akis App seviyesinde (selfPwdModalOpen) ve prop ile geliyor;
            gelmezse metne duseriz — panel her durumda calisir. */}
        {onChangePassword ? (
          <Button type="button" variant="secondary" size="sm" className="pointer-coarse:h-10" onClick={onChangePassword}>
            <KeyRound size={13} />{t('dev.changePasswordAction')}
          </Button>
        ) : (
          <span className="dev-actions-hint">
            <KeyRound size={13} />{t('dev.passwordHint')}
          </span>
        )}
      </section>
      )}
    </div>
  )
}
