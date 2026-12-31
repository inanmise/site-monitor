import { memo } from 'react'
import { Gauge } from 'lucide-react'
import { Badge } from '@/components/shadcn/badge'
import { cn } from '@/lib/utils'
import HintPopover from '../../ui/HintPopover.jsx'
import { BADGE_WRAP } from '../../ui/badgeWrap.js'
import { fmtDay, fmtNum, TONE_CLASS } from './roadmapFormat.js'
import { teamPaceTone } from './pqcRoadmapModel.js'

function weekly(v, lang) {
  if (typeof v !== 'number' || !Number.isFinite(v)) return null
  return v.toLocaleString(lang === 'en' ? 'en-GB' : 'tr-TR', { maximumFractionDigits: 1 })
}

/**
 * Takım hızı rozeti (paket K-D madde 4): takımın kritik sertifikalarını hedef güne kadar bitirmek için gereken haftalık
 * azalma ile gerçek hızı (Theil–Sen, son 28 gün). Yalnız "yetişiyor" / "tamam" yeşil; geride uyarı; veri toplanıyor,
 * bilinmiyor, kritik yok ama ölçülemeyen var, hedef geçti nötr — bilinmeyen asla yeşil değil. Dokununca ayrıntı
 * (HintPopover — dokunmatikte de açılır). `pace` = `teamPaceOf(...)` (null → hiçbir şey çizilmez).
 *
 * <p>Test kancası: `pqp-team-pace` (+ `data-verdict`, `data-tone`).
 */
function PqcTeamPaceBadgeImpl({ pace, teamName, lang, t }) {
  if (!pace) return null
  const verdict = pace.verdict || 'unknown'
  const tone = teamPaceTone(verdict)
  const lines = []
  if (pace.unavailable) {
    lines.push(t('pqp.tpace.unavailable'))
  } else {
    lines.push(t(`pqp.tpace.why.${verdict}`))
    if (pace.current != null) lines.push(t('pqp.tpace.current', fmtNum(pace.current, lang)))
    const req = weekly(pace.requiredWeekly, lang)
    if (req != null) lines.push(t('pqp.tpace.required', req))
    const act = weekly(pace.actualWeekly < 0 ? -pace.actualWeekly : pace.actualWeekly, lang)
    if (act != null) lines.push(t(pace.actualWeekly < 0 ? 'pqp.tpace.actualUp' : 'pqp.tpace.actual', act))
    if (pace.zeroDay) lines.push(t('pqp.tpace.zeroDay', fmtDay(pace.zeroDay, lang)))
    if (pace.daysLeft != null && pace.daysLeft >= 0) lines.push(t('pqp.tpace.daysLeft', fmtNum(pace.daysLeft, lang)))
    if (verdict === 'collecting' && pace.haveDays != null) lines.push(t('pqp.tpace.haveDays', fmtNum(pace.haveDays, lang)))
    if (pace.targetDate) lines.push(t('pqp.tpace.target', fmtDay(pace.targetDate, lang)))
  }
  return (
    // K-D inceleme: dokunmatikte görünür tetik 40 px (rozet satırında ölçülen ≈ 28 px idi); ::after vuruş alanı da kalır
    <HintPopover content={lines.join('\n')} triggerClassName="rounded-md pointer-coarse:min-h-10"
      aria-label={t('pqp.tpace.aria', teamName || '—', t(`pqp.tpace.verdict.${verdict}`))}>
      <Badge variant="outline" data-slot="pqp-team-pace" data-verdict={verdict} data-tone={tone}
        className={cn(BADGE_WRAP, 'gap-1 text-[11px] font-medium', TONE_CLASS[tone] || TONE_CLASS.neutral)}>
        <Gauge aria-hidden="true" className="size-3 shrink-0" />
        {t(`pqp.tpace.verdict.${verdict}`)}
      </Badge>
    </HintPopover>
  )
}

const PqcTeamPaceBadge = memo(PqcTeamPaceBadgeImpl)
export default PqcTeamPaceBadge
