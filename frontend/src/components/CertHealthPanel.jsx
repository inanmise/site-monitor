import { useCallback, useEffect, useRef, useState } from 'react'
import { Check, X, HelpCircle, TriangleAlert, RefreshCw, ChevronRight, ShieldCheck, Lock, Globe } from 'lucide-react'
import { api, formatDateSec } from '../api/client'
import { useT } from '../i18n/index.jsx'
import AlertBanner from './ui/AlertBanner.jsx'
import CopyButton from './ui/CopyButton.jsx'
import { LoadingBlock } from './ui/Progress.jsx'
import { Button } from '@/components/shadcn/button'
import { Badge } from '@/components/shadcn/badge'
import { cn } from '@/lib/utils'
import { REVOCATION_REASONS, attemptText } from '../utils/revocationInfo.js'
import HstsExplainer from './certhealth/HstsExplainer.jsx'
import TlsGradeSection from './tlsgrade/TlsGradeSection.jsx'

/**
 * Sertifika Sağlık Kontrol Listesi.
 *
 * <p><b>Burada sağlık MANTIĞI yoktur.</b> Hangi satırın hangi durumda olduğuna backend'deki tek
 * çekirdek karar verir ({@code CertificateHealthService}); bu bileşen yalnız sunar. Arayüzde
 * ikinci bir if-else zinciri yazılsaydı iki taraf zamanla ayrışır ve aynı sertifika için farklı
 * hüküm gösterilirdi.
 *
 * <p><b>Açılış ağ beklemez (K2):</b> panel kalıcı son kontrolle anında çizilir; canlı el sıkışması
 * yalnız "Şimdi kontrol et" ile koşar.
 *
 * <p><b>UNKNOWN gri çizilir, kırmızı DEĞİL:</b> kurumsal proxy arkasında OCSP/CRL erişilemez, eski
 * kayıtlarda protokol/cipher boştur. Doğrulanamayanı hata gibi göstermek yanlış alarm üretir.
 */

/** Durum → ikon + sınıf. Bilinmeyen durum nötr çizilir (sessiz boşluk olmaz). */
const STATUS_STYLE = {
  OK: { Icon: Check, cls: 'ok' },
  WARN: { Icon: TriangleAlert, cls: 'warn' },
  FAIL: { Icon: X, cls: 'fail' },
  UNKNOWN: { Icon: HelpCircle, cls: 'unknown' },
  NA: { Icon: HelpCircle, cls: 'na' },
}

/** Grup → başlık anahtarı + ikon. */
const GROUPS = [
  { key: 'certificate', Icon: ShieldCheck },
  { key: 'transport', Icon: Lock },
  { key: 'application', Icon: Globe },
]

/** Kanıt haritasında ham JSON gibi görünen alanları okunur kısaltmaya çevirir. */
function evidenceText(value) {
  if (value == null) return '—'
  const s = String(value)
  return s.length > 160 ? s.slice(0, 160) + '…' : s
}

/** Değeri boşken "sertifikada tanımlı değil" yazılan kanıt alanları (2026-10-08: boş da olsa gösterilir). */
const NOT_IN_CERT_KEYS = new Set(['ocsp_url', 'crl_url'])

/**
 * Kanıt değeri. İptal satırı (2026-10-08): boş OCSP/CRL adresi "Sertifikada tanımlı değil", neden kodu okunur cümle,
 * denemeler (ulaşılamayan adresler) satır satır "CRL · adres — HTTP 404 döndü".
 */
function EvidenceValue({ k, v, t }) {
  if (v == null && NOT_IN_CERT_KEYS.has(k)) {
    return <span data-slot="hlth-ev-empty" className="text-muted-foreground">{t('hlth.ev.notInCert')}</span>
  }
  if (k === 'revocation_reason' && REVOCATION_REASONS.includes(String(v))) {
    return <span data-slot="hlth-ev-reason" data-reason={String(v)}>{t(`hlth.revReason.${v}`)}</span>
  }
  if (k === 'revocation_attempts' && Array.isArray(v)) {
    return (
      <ul data-slot="hlth-ev-attempts" className="m-0 flex list-none flex-col gap-0.5 p-0">
        {v.map((a, i) => <li key={i} className="[overflow-wrap:anywhere]">{attemptText(a, t)}</li>)}
      </ul>
    )
  }
  return evidenceText(v)
}

// canConfirm (2026-10-12): "planlı yenileme" onayı bir KAYIT yazımıdır — erişim paylaşımında DÜZENLEME düzeyi ister;
// verilmezse canRefresh ile aynı (eski davranış).
export default function CertHealthPanel({ domain, canRefresh = true, canConfirm = canRefresh }) {
  const t = useT()
  const [data, setData] = useState(null)
  const [error, setError] = useState(null)
  const [refreshing, setRefreshing] = useState(false)
  const [confirming, setConfirming] = useState(false)
  const [open, setOpen] = useState(null)
  // "Yalnız sorunlular": liste 12+ satır ve çoğu temiz; "11/12 temiz" özeti EKSİK olanı
  // söylemiyordu, kullanıcı hangi satırın sorunlu olduğunu bulmak için hepsini geziyordu.
  const [onlyIssues, setOnlyIssues] = useState(false)
  // TLS notu bölümü (2026-10-10): "Şimdi kontrol et" HSTS'i / anlaşılan takımı değiştirebilir → bölüm yeniden okunur
  const [gradeReload, setGradeReload] = useState(0)
  // Uçuşan istek sayacı: yanıt döndüğünde "hâlâ bu domain mi" sorusunun cevabı.
  const seqRef = useRef(0)

  /**
   * Sağlık listesini yükler.
   *
   * <p><b>Neden sayaç ve neden `setData(null)`.</b> Modal KALICI mount'lu, yalnız `domain` prop'u
   * değişiyor. Eski hâlde domain değiştiğinde panel önceki domainin satırlarını ekranda TUTUYORDU
   * (yeni yanıt gelene kadar) ve iki yanıt yarışırsa geç dönen ESKİ domainin verisi kazanabiliyordu.
   * Sonuç: A kartını açan kullanıcı B'nin parmak izlerini/uyarısını A'ya ait sanıyor — sertifika
   * sağlığı gibi bir yüzeyde bu, yanlış domain hakkında hüküm kurdurur. Veri artık domain
   * değişiminde sıfırlanır (yükleniyor gösterilir) ve yalnız EN SON isteğin yanıtı yazılır.
   */
  const load = useCallback(async () => {
    const seq = ++seqRef.current
    setError(null)
    setData(null)
    try {
      const res = await api.getCertificateHealth(domain)
      if (seq !== seqRef.current) return
      if (res?.success) setData(res.data)
      else { setData(null); setError(res?.error || t('hlth.loadError')) }
    } catch (e) {
      if (seq !== seqRef.current) return
      setData(null)
      setError(e?.message || String(e))
    }
  }, [domain, t])

  useEffect(() => { load() }, [load])

  async function refresh() {
    const seq = seqRef.current
    setRefreshing(true)
    try {
      const res = await api.refreshCertificateHealth(domain)
      // Kullanıcı bu arada başka bir domaine geçtiyse yanıt BAŞKA bir kaydın canlı kontrolüdür.
      if (seq !== seqRef.current) return
      if (res?.success) { setData(res.data); setError(null); setGradeReload((n) => n + 1) }
      else setError(res?.error || t('hlth.refreshError'))
    } catch (e) {
      if (seq !== seqRef.current) return
      setError(e?.message || String(e))
    } finally {
      if (seq === seqRef.current) setRefreshing(false)
    }
  }

  /**
   * "Planlı yenilemeydi" onayı — sunucu onayı kalıcılaştırır (kim/ne zaman/hangi parmak izi) ve
   * güncel listeyi döner; satır yeşile döner. Aynı yarış koruması: domain değiştiyse yanıt yazılmaz.
   */
  async function confirmRenewal() {
    const seq = seqRef.current
    setConfirming(true)
    try {
      const res = await api.confirmCertificateRenewal(domain)
      if (seq !== seqRef.current) return
      if (res?.success) { setData(res.data); setError(null) }
      else setError(res?.error || t('hlth.confirmError'))
    } catch (e) {
      if (seq !== seqRef.current) return
      setError(e?.message || String(e))
    } finally {
      if (seq === seqRef.current) setConfirming(false)
    }
  }

  if (error && !data) return <AlertBanner tone="danger" title={t('hlth.loadError')}>{error}</AlertBanner>
  if (!data) return <LoadingBlock label={t('modal.loading')} />

  const allRows = Array.isArray(data.rows) ? data.rows : []
  // "Sorunlu" = temiz OLMAYAN. UNKNOWN da dahildir: doğrulanamamış bir satır, kullanıcının
  // bakması gereken şeydir — "sorun yok" ile aynı kovaya konmamalı (bu ekranda karışık içerik
  // satırı tam olarak orada kayboluyordu).
  const isIssue = (r) => r.status !== 'OK' && r.status !== 'NA'
  const issueCount = allRows.filter(isIssue).length
  const rows = onlyIssues ? allRows.filter(isIssue) : allRows
  // Satır sırası SUNUCUDAN gelir; grup başlıkları yalnız görsel bölümlemedir.
  const byGroup = (g) => rows.filter(r => r.group === g)

  return (
    <div className="hlth-panel">
      {error && <AlertBanner tone="warning" title={t('hlth.refreshError')}>{error}</AlertBanner>}

      {/* TLS yapılandırma notu (2026-10-10): aşağıdaki sağlık kurallarının üstüne kurulu tek not + nedenler + TLS profili */}
      <TlsGradeSection domain={domain} reloadKey={gradeReload} />

      {/* Üst künye — geçerlilik penceresi ve kontrol zamanları tek satırda.
          İLK çip HANGİ HOST: liste, kaydın adını hiçbir yerde yazmıyordu; kalıcı mount'lu modalda
          yanlış domaine bakıp doğru sanmak bu yüzden mümkündü (parmak izi satırı bunun en pahalı
          örneği). Künye, sunucunun DÖNDÜĞÜ domaini gösterir — formdakini değil. */}
      <div className="hlth-meta">
        <span className="hlth-chip">
          <span className="hlth-chip-k">{t('hlth.host')}</span>
          <span className="hlth-chip-v">
            {data.domain || domain}{data.port && data.port !== 443 ? `:${data.port}` : ''}
          </span>
        </span>
        <span className="hlth-chip">
          <span className="hlth-chip-k">{t('hlth.validFrom')}</span>
          <span className="hlth-chip-v">{data.not_before ? formatDateSec(data.not_before) : '—'}</span>
        </span>
        <span className="hlth-chip">
          <span className="hlth-chip-k">{t('hlth.validUntil')}</span>
          <span className="hlth-chip-v">{data.not_after ? formatDateSec(data.not_after) : '—'}</span>
        </span>
        <span className={`hlth-chip hlth-chip--days${daysTone(data.days_remaining)}`}>
          <span className="hlth-chip-k">{t('hlth.daysRemaining')}</span>
          <span className="hlth-chip-v">
            {data.days_remaining == null ? '—' : t('hlth.daysValue', data.days_remaining)}
          </span>
        </span>
        <span className="hlth-chip">
          <span className="hlth-chip-k">{t('hlth.lastCheck')}</span>
          <span className="hlth-chip-v">{data.checked_at ? formatDateSec(data.checked_at) : '—'}</span>
        </span>
        <span className="hlth-chip" title={data.check_interval_hours ? t('inv.formIntervalHint') : undefined}>
          <span className="hlth-chip-k">{t('hlth.nextCheck')}</span>
          <span className="hlth-chip-v">
            {data.next_check_at ? formatDateSec(data.next_check_at) : '—'}
            {/* Alan başına kontrol sıklığı (2026-09-12): genel saatlik zamanlamadan sapıyorsa yanında yazar. */}
            {data.check_interval_hours ? ` · ${t(`inv.interval${data.check_interval_hours}h`)}` : ''}
            {/* Sıklaştırma (2026-12-03, S1 madde 2): aralık geçici olarak saatliğe indiyse nedeni */}
            {['error', 'alert', 'expiry', 'plan'].includes(data.interval_tightened) && (
              <span data-slot="hlth-interval-tightened" data-reason={data.interval_tightened}>
                {` · ${t(`hlth.tightened.${data.interval_tightened}`)}`}
              </span>
            )}
          </span>
        </span>

        <span className="hlth-meta-spacer" />

        {/* Özet (K7): doğrulanamayanlar paydaya girmez — "8/9" derken bilinmeyeni hata saymayız. */}
        <span className="hlth-summary">{t('hlth.summary', data.ok_count, data.evaluated_count)}</span>

        {/* Sorunluları TEK tıkla süz. Sayı düğmenin üstünde: kaç satırın ilgi beklediği,
            filtreyi açmadan da görünür. Sorun yoksa düğme hiç çizilmez — boş bir filtre
            sunmak "bir şey kaçırdım mı" sorusunu üretir. */}
        {issueCount > 0 && (
          <Button type="button"
            variant={onlyIssues ? 'default' : 'secondary'} size="sm"
            aria-pressed={onlyIssues} className="pointer-coarse:h-10"
            onClick={() => setOnlyIssues(v => !v)}>
            <TriangleAlert size={13} />
            {onlyIssues ? t('hlth.showAll') : t('hlth.onlyIssues', issueCount)}
          </Button>
        )}

        {canRefresh && (
          <Button type="button" variant="secondary" size="sm" className="hlth-refresh pointer-coarse:h-10"
            onClick={refresh} disabled={refreshing}>
            <RefreshCw size={13} className={refreshing ? 'hlth-spin' : undefined} />
            {refreshing ? t('hlth.checking') : t('hlth.checkNow')}
          </Button>
        )}
      </div>

      {GROUPS.map(({ key, Icon }) => {
        const groupRows = byGroup(key)
        if (groupRows.length === 0) return null
        return (
          <section key={key} className="hlth-group">
            <h4 className="hlth-group-title"><Icon size={14} /> {t('hlth.group.' + key)}</h4>
            <div className="hlth-rows">
              {groupRows.map(row => (
                <HealthRow key={row.key} row={row} t={t}
                  tlsModeUsed={data.tls_mode_used}
                  expanded={open === row.key}
                  confirming={confirming} onConfirmRenewal={canConfirm ? confirmRenewal : undefined}
                  onToggle={() => setOpen(open === row.key ? null : row.key)} />
              ))}
            </div>
          </section>
        )
      })}
    </div>
  )
}

/** Değer rozeti tonu (eski .hlth-value-badge--*) — shadcn Badge. */
const VALUE_TONE = {
  ok: 'bg-success/15 text-success dark:bg-success/20',
  warn: 'bg-amber-500/15 text-amber-700 dark:bg-amber-500/20 dark:text-amber-300',
  fail: 'bg-destructive/10 text-destructive dark:bg-destructive/20',
  unknown: 'bg-muted text-muted-foreground',
  na: 'bg-muted text-muted-foreground',
}

function HealthRow({ row, t, tlsModeUsed, expanded, onToggle, confirming = false, onConfirmRenewal }) {
  const style = STATUS_STYLE[row.status] || STATUS_STYLE.UNKNOWN
  const { Icon } = style
  const evidence = row.evidence && typeof row.evidence === 'object' ? row.evidence : {}
  // HSTS satırı (2026-10-08) HER ZAMAN açılır: kanıt olmasa da "HSTS nedir / eklenmeli mi" açıklaması okunabilsin.
  // Politika ayrıntısı (hsts_policy) genel kanıt listesinde değil, açıklama panelinde çizilir.
  const isHsts = row.key === 'hsts'
  const evidenceRows = Object.entries(evidence).filter(([k]) => k !== 'hsts_policy')
  const hasEvidence = evidenceRows.length > 0 || isHsts
  const noAction = row.action_key === 'none'
  const cipher = evidence.cipher_suite

  // TLS_MODE=browser: istemci 1.2'ye sabitli olabilir → anlaşılan sürüm sunucunun MAKSİMUMU
  // olmayabilir (K6). Ek el sıkışma yapmak yerine satır altına dürüst bir not koyuyoruz.
  const showTlsModeNote = row.key === 'protocol' && String(tlsModeUsed || '').toLowerCase() === 'browser'

  return (
    <div className={`hlth-row hlth-row--${style.cls}${expanded ? ' is-open' : ''}`}>
      {/* Satır başlığı — shadcn Button (ızgara yerleşimi Tailwind; eski .hlth-row-head). Telefonda 3 sütun: işaret ·
          başlık/eylem/değer alt alta · ok; geniş ekranda 5 sütun. Kanıtı olmayan satır açılmaz (disabled, soluk değil). */}
      <Button type="button" variant="ghost" data-slot="hlth-row-head" aria-expanded={expanded}
        onClick={hasEvidence ? onToggle : undefined}
        disabled={!hasEvidence}
        className="grid h-auto w-full grid-cols-[30px_minmax(0,1fr)_16px] items-center gap-2.5 rounded-none px-3 py-[11px] text-left font-normal whitespace-normal text-foreground hover:bg-primary/5 hover:text-foreground disabled:opacity-100 has-[>svg]:px-3 lg:grid-cols-[32px_minmax(0,1fr)_minmax(0,220px)_minmax(0,200px)_16px] dark:hover:bg-primary/10">
        <span className={`hlth-mark hlth-mark--${style.cls}`} aria-hidden="true"><Icon size={16} /></span>

        <span className="hlth-row-main">
          <span className="hlth-row-title">{t(`hlth.row.${row.key}.title`)}</span>
          <span className="hlth-row-desc">{t(`hlth.row.${row.key}.desc`)}</span>
          {showTlsModeNote && <span className="hlth-row-note">{t('hlth.note.browserMode')}</span>}
        </span>

        <span className={`hlth-row-action${noAction ? ' is-none' : ''} col-start-2 lg:col-start-auto`}>
          {t(`hlth.act.${row.action_key}`, ...(row.action_args || []))}
        </span>

        <span className="hlth-row-value col-start-2 lg:col-start-auto">
          <Badge variant="secondary" data-slot="hlth-value" data-tone={style.cls} className={cn('font-semibold', VALUE_TONE[style.cls] ?? VALUE_TONE.unknown)}>
            {t(`hlth.val.${row.value_key}`, ...(row.value_args || []))}
          </Badge>
          {cipher && <span className="hlth-cipher sys-mono">{cipher}<CopyButton value={cipher} as="span"
            label={t('a11y.rowAction', cipher, t('hlth.copyCipher'))} copiedLabel={t('hlth.cipherCopied')} /></span>}
        </span>

        {hasEvidence && <ChevronRight size={15} className="hlth-row-caret" aria-hidden="true" />}
      </Button>

      {/* Onay düğmesi başlık <button>unun DIŞINDA: iç içe button geçersiz DOM'dur (TeamBadge dersi).
          Yalnız "değişti — planlı mıydı doğrula" durumunda çizilir; onaylanınca satır OK gelir. */}
      {row.key === 'pinnedFingerprint' && row.status === 'WARN' && row.action_key === 'confirmRenewal' && onConfirmRenewal && (
        <div className="hlth-row-cta">
          <Button type="button" size="sm" onClick={onConfirmRenewal} disabled={confirming}>
            <ShieldCheck size={13} /> {confirming ? t('hlth.btn.confirming') : t('hlth.btn.confirmRenewal')}
          </Button>
          <span className="hlth-row-cta-hint">{t('hlth.cta.confirmHint')}</span>
        </div>
      )}


      {expanded && evidenceRows.length > 0 && (
        <dl className="hlth-evidence">
          {evidenceRows.map(([k, v]) => (
            <div key={k} className="hlth-evidence-row">
              <dt>{t(`hlth.ev.${k}`) === `hlth.ev.${k}` ? k : t(`hlth.ev.${k}`)}</dt>
              <dd><EvidenceValue k={k} v={v} t={t} /></dd>
            </div>
          ))}
        </dl>
      )}
      {expanded && isHsts && <HstsExplainer policy={evidence.hsts_policy} />}
    </div>
  )
}

/** Kalan gün çipinin tonu — eşik hükmü SUNUCUDA, bu yalnız çipin rengi. */
function daysTone(days) {
  if (days == null) return ''
  if (days < 0) return ' is-fail'
  if (days <= 7) return ' is-fail'
  if (days <= 30) return ' is-warn'
  return ' is-ok'
}
