import { useState } from 'react'
import { Atom, Building2, CalendarClock, ServerCog, Wrench } from 'lucide-react'
import { useT } from '../../i18n/index.jsx'
import { Button } from '@/components/shadcn/button'
import { Card } from '@/components/shadcn/card'
import { cn } from '@/lib/utils'
import PqcFixDialog from './PqcFixDialog.jsx'
import PqcPlanBlock from './PqcPlanBlock.jsx'
import PqcLatestChange from './levelChanges/PqcLatestChange.jsx'
import PqcCertInsight from './PqcCertInsight.jsx'
import PqDeepMeasure from './PqDeepMeasure.jsx'
import PqcReminderButton from './roadmap/PqcReminderButton.jsx'
import { planFromExtra } from './pqcPlanModel.js'
import { PQC_TONE } from './pqcModel.js'
import {
  caLabels, daysToDeadline, deadlineTone, fixInputFromPreview, sectionLinks, stepsOf,
} from './pqcFixModel.js'

const DEADLINE_TONE = {
  danger: 'border-destructive/40 bg-destructive/5 text-destructive',
  warning: 'border-orange-500/40 bg-orange-500/10 text-orange-700 dark:text-orange-300',
  neutral: 'border-border bg-muted/40 text-foreground',
}

/**
 * Sertifika penceresi → SSL sekmesi → "Kuantum geçişi" bölümü (2026-12-12, paket F1). Pencerenin ZATEN aldığı önizleme
 * verisini okur (`pqc_level`, `pqc_reasons`, `chrome_p256_ca_link`, `chrome_p256_ca_subjects`, `tls13_supported`,
 * `pq_kex_group`) — yeni istek yok. Seviye rozeti, son tarih + kalan gün, P-256 halkası, her neden için "neden önemli /
 * ne yapmalı" ve "Nasıl düzeltilir" penceresine (yapılandırma örnekleri, CA rehberi) kısayollar.
 *
 * <p>Seviye yoksa (eski sunucu) HİÇBİR şey çizilmez. Yalnız READY yeşil; bilinmeyen / uygulanmaz nötr. Yüklenen
 * sertifikada (NOT_APPLICABLE) sunucu yapılandırması gösterilmez — bağlantı ölçülmez, yalnız zincir.
 *
 * <p>Test kancaları: `pqc-cert-section` (+ `data-level`), `pqc-cert-deadline` (+ `data-tone`), `pqc-cert-reason`
 * (+ `data-code`), `pqc-cert-ring` (+ `data-ring`), `pqc-cert-upload`, `pqc-cert-open` (+ `data-tab`).
 *
 * <p>Yenileme planı (paket F2): `plan` = `{ extra, canPlan, onPlan }` (`extra` = kartın ek verisi; `undefined` →
 * bilinmiyor, `renewal: null` → plan yok — pqcPlanModel `planFromExtra`) ya da hazır `{ plan, … }` verilirse kaydın
 * MEVCUT yenileme planı bölümde ve "Nasıl düzeltilir" penceresinde gösterilir; "Planla" pencereyi kapatıp çağıranın plan
 * penceresini açar. Verilmezse (önizleme, eski çağıran) plan satırı çizilmez.
 *
 * <p>Son seviye değişikliği (2026-12-24): `history` = `{ domain, onLeave }` verilirse "Son değişiklik: Risk → Hazır ·
 * zaman · bildirim: …" satırı ve Kuantum Geçişi sayfasındaki geçmişe bağlantı çizilir (`PqcLatestChange`, sekme açılınca
 * tek dizinli okuma). Yüklenen sertifikada ve önizlemede verilmez.
 */
export default function PqcCertSection({ data, now, plan: planIn = null, history = null }) {
  const t = useT()
  const [dlg, setDlg] = useState(null)
  const plan = planIn ? { ...planIn, plan: planIn.plan || planFromExtra(planIn.extra) } : null
  const input = fixInputFromPreview(data)
  if (!input) return null
  const { level } = input
  const steps = stepsOf(input)
  const links = sectionLinks(input)
  const days = daysToDeadline(now ?? Date.now())
  const tone = deadlineTone(level, days)
  const deadlineText = days == null ? null
    : days > 0 ? t(days === 1 ? 'pqc.fix.section.deadline.one' : 'pqc.fix.section.deadline', days)
      : days === 0 ? t('pqc.fix.section.deadlineToday') : t('pqc.fix.section.deadlinePassed')
  const affected = input.reasons.includes('CHROME_P256_CA')
  const labels = caLabels(input.subjects)
  const open = (tab) => setDlg(tab)

  return (
    <Card data-slot="pqc-cert-section" data-level={level} className="flex min-w-0 flex-col gap-3 p-4">
      <div className="flex min-w-0 items-start gap-3">
        <span aria-hidden="true"
          className={cn('flex size-10 shrink-0 items-center justify-center rounded-lg border', PQC_TONE[level])}>
          <Atom className="size-5" />
        </span>
        <div className="flex min-w-0 flex-col gap-1">
          <h3 className="m-0 text-sm font-semibold">
            {t('pqc.fix.section.title')}: <span data-slot="pqc-cert-level">{t(`pqc.level.${level}`)}</span>
          </h3>
          <p className="m-0 text-xs leading-relaxed text-muted-foreground [overflow-wrap:anywhere]">{t(`pqc.desc.${level}`)}</p>
        </div>
      </div>

      {deadlineText && (
        <p data-slot="pqc-cert-deadline" data-tone={tone}
          className={cn('m-0 flex min-w-0 items-start gap-2 rounded-md border px-3 py-2 text-xs font-medium', DEADLINE_TONE[tone])}>
          <CalendarClock aria-hidden="true" className="mt-0.5 size-3.5 shrink-0" />
          <span className="[overflow-wrap:anywhere]">{deadlineText}</span>
        </p>
      )}

      {history?.domain && !input.upload && <PqcLatestChange domain={history.domain} onLeave={history.onLeave} />}
      {/* Paket K-C: yenileme tuzağı + veren CA rehberi + sabitleme uyarısı + ömür hazırlığı (tek okuma, sekme açılınca) */}
      {history?.domain && !input.upload && <PqcCertInsight domain={history.domain} port={input.port} />}
      {/* Paket K-A: elle derin ölçüm (grup matrisi + düğümler) — yalnız sunucu izin verdiyse (`pq_deep_can_measure`) */}
      {history?.domain && !input.upload && data?.pq_deep_can_measure === true && <PqDeepMeasure domain={history.domain} data={data} />}

      {plan?.plan && (
        <PqcPlanBlock plan={plan.plan} level={level} canPlan={!!plan.canPlan} onPlan={plan.onPlan} domain={input.domain} />
      )}

      {affected && (
        <div data-slot="pqc-cert-ring" data-ring={input.ring || 'unknown'}
          className="flex min-w-0 flex-col gap-0.5 text-xs leading-relaxed">
          <span className="font-semibold">{t('pqc.fix.ring.title')}</span>
          <span className="[overflow-wrap:anywhere]">{t(input.ring ? `pqc.fix.ring.${input.ring}` : 'pqc.fix.ring.unknown')}</span>
          {labels.length > 0 && (
            <span className="text-muted-foreground [overflow-wrap:anywhere]">{t('pqc.fix.ring.cas', labels.join(', '))}</span>
          )}
        </div>
      )}

      {input.upload && (
        <p data-slot="pqc-cert-upload" className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('pqc.fix.upload')}</p>
      )}

      {steps.length > 0 ? (
        <ul className="m-0 flex list-none flex-col gap-2 p-0">
          {steps.map(({ code }) => (
            <li key={code} data-slot="pqc-cert-reason" data-code={code}
              className="flex min-w-0 flex-col gap-0.5 rounded-md border px-3 py-2 text-xs leading-relaxed">
              <span className="font-semibold [overflow-wrap:anywhere]">{t(`pqc.reason.${code}`)}</span>
              <span className="[overflow-wrap:anywhere]"><span className="font-semibold">{t('pqc.fix.why')}: </span>{t(`pqc.fix.reason.${code}.why`)}</span>
              <span className="[overflow-wrap:anywhere]"><span className="font-semibold">{t('pqc.fix.do')}: </span>{t(`pqc.fix.reason.${code}.do`)}</span>
            </li>
          ))}
        </ul>
      ) : (
        <p data-slot="pqc-cert-none" className="m-0 text-xs text-muted-foreground">{t('pqc.fix.stepsNone')}</p>
      )}

      {steps.length > 0 && (
        <div className="flex min-w-0 flex-wrap gap-2">
          <Button type="button" variant="default" size="sm" data-slot="pqc-cert-open" data-tab="steps"
            className="h-auto min-h-8 whitespace-normal pointer-coarse:min-h-10" onClick={() => open('steps')}>
            <Wrench aria-hidden="true" />{t('pqc.fix.open')}
          </Button>
          {links.config && (
            <Button type="button" variant="outline" size="sm" data-slot="pqc-cert-open" data-tab="config"
              className="h-auto min-h-8 whitespace-normal pointer-coarse:min-h-10" onClick={() => open('config')}>
              <ServerCog aria-hidden="true" />{t('pqc.fix.openConfig')}
            </Button>
          )}
          {links.ca && (
            <Button type="button" variant="outline" size="sm" data-slot="pqc-cert-open" data-tab="ca"
              className="h-auto min-h-8 whitespace-normal pointer-coarse:min-h-10" onClick={() => open('ca')}>
              <Building2 aria-hidden="true" />{t('pqc.fix.openCa')}
            </Button>
          )}
          {level === 'CRITICAL' && history?.domain && !input.upload && (
            <PqcReminderButton domain={history.domain} teamId={history.teamId ?? null} compact />
          )}
        </div>
      )}

      <PqcFixDialog open={dlg != null} onClose={() => setDlg(null)} input={input} initialTab={dlg || 'steps'}
        plan={plan?.plan ? { ...plan, onPlan: plan.onPlan ? () => { setDlg(null); plan.onPlan() } : undefined } : null} />
    </Card>
  )
}
