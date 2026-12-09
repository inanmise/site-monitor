import { useId, useState } from 'react'
import { useT } from '../../../i18n/index.jsx'
import ModalShell from '../../ui/ModalShell.jsx'
import ToneBadge, { SystemRoleBadge } from '../ToneBadge.jsx'
import { statusLabel } from './alertHistoryModel.js'
import ForwardBadge from '../../forwards/ForwardBadge.jsx'
import { isForwardRow, forwardTeamName } from '../../forwards/forwardModel.js'
import { Button } from '@/components/shadcn/button'
import { Checkbox } from '@/components/shadcn/checkbox'
import { Label } from '@/components/shadcn/label'
import { cn } from '@/lib/utils'
import { webhookTypeLabel } from '../webhookTypes.jsx'

const EMPTY = 'py-2.5 text-sm text-muted-foreground'

/** Alıcı seçim satırı — shadcn Checkbox + bağlı Label (tüm satır tıklanabilir). */
function RecipientRow({ checked, disabled, onToggle, title, children }) {
  const id = useId()
  return (
    // Dokunmatikte satır en az 40 px (2026-11-05): kutu 16 px, dokunma alanı bağlı Label ile satırın tamamı
    <div className="flex w-full items-center gap-2 border-b py-1.5 text-sm last:border-b-0 pointer-coarse:min-h-10" title={title}>
      <Checkbox id={id} checked={checked} disabled={disabled} onCheckedChange={onToggle} />
      <Label htmlFor={id} className={cn('flex min-w-0 flex-1 cursor-pointer flex-wrap items-center gap-2 font-normal', disabled && 'cursor-not-allowed opacity-70')}>
        {children}
      </Label>
    </div>
  )
}

/**
 * "Tekrar Bildir" onayı: gönderim ÖNCESİ alıcı listesi, KANAL KANAL. E-posta ve webhook alıcıları ayrı ayrı
 * çıkarılabilir; gönderilemeyecek webhook alıcıları da SEBEBİYLE, pasif satır olarak görünür.
 *
 * <p>Alarm iletimi (2026-11-05): sunucunun `kind: "FORWARD"` satırları (sahip takımın alarmını alan başka takım / kişiler —
 * e-postada adres başına, push'ta kişi başına) "İletim · <alıcı takım>" rozetiyle çizilir (ham rol metni yerine); onlar da
 * tek tek çıkarılabilir ve seçim sayısına girer. Alan yoksa (eski sunucu) bugünkü ekran.
 *
 * <p>Grup Teams / Slack kanalı (İ3 bağımsız inceleme #2, 2026-12-03): sunucunun `channels` satırları (grup, tür, ana
 * makine — adres YOK) ayrı bölümde; gönderim bu kanallara da yazar, çıkarılan satır (`excludeChannels`) gitmez ve seçim
 * sayısına girmez. Alan yoksa (eski sunucu) bölüm yok.
 */
export default function ReNotifyConfirmModal({ domain, recipients, webhook, channels = [], emailBlockReason = null, sending, onSend, onClose }) {
  const t = useT()
  // İzlemenin e-posta kanalı alarm anında kapalıysa (2026-10-22, sunucu `email_block_reason: SKIPPED_MONITOR_OFF`) gönderim
  // e-postayı atlar — genel "alıcı yok" yerine nedeni söylenir, e-posta satırı sayılmaz. Alan yoksa bugünkü ekran.
  const emailMonitorOff = emailBlockReason === 'SKIPPED_MONITOR_OFF'
  const emailRows = emailMonitorOff ? [] : (recipients || [])
  const [uncheckedEmails, setUncheckedEmails] = useState(() => new Set())
  const [uncheckedUsers, setUncheckedUsers] = useState(() => new Set())
  const [uncheckedChannels, setUncheckedChannels] = useState(() => new Set())
  // Kanal takım postasının parçası: e-posta kapalıysa sunucu da satır göndermez, burada da çizilmez
  const channelRows = emailMonitorOff ? [] : (Array.isArray(channels) ? channels : []).filter((c) => c && c.group_id != null)

  const pushRows = webhook?.recipients || []
  const sendableUsers = pushRows.filter((r) => r.status === 'PENDING')
  const blockReason = webhook?.channel_enabled === false ? 'CHANNEL_DISABLED' : (webhook?.block_reason || null)

  const toggleIn = (setter) => (key) => setter((s) => { const n = new Set(s); if (n.has(key)) n.delete(key); else n.add(key); return n })
  const toggleEmail = toggleIn(setUncheckedEmails)
  const toggleUser = toggleIn(setUncheckedUsers)
  const toggleChannel = toggleIn(setUncheckedChannels)

  const selectedEmails = emailRows.length - uncheckedEmails.size
  const selectedUsers = sendableUsers.length - uncheckedUsers.size
  // Adresi okunamayan kanal (sunucu `readable: false`) gönderimde yalnız hata satırı yazar — seçilemez, sayılmaz
  const selectedChannels = channelRows.filter((c) => c.readable !== false && !uncheckedChannels.has(c.group_id)).length
  const selectedCount = selectedEmails + selectedUsers + selectedChannels

  return (
    <ModalShell open onClose={onClose} busy={sending} size="md" title={t('alh.renotifyModal.title')}
      footer={(
        <>
          <Button variant="secondary" onClick={onClose} disabled={sending}>{t('alh.renotifyModal.cancel')}</Button>
          <Button variant="warning" disabled={sending || selectedCount === 0} aria-busy={sending || undefined}
            onClick={() => onSend([...uncheckedEmails], [...uncheckedUsers], {
              pushCount: Math.max(0, selectedUsers),
              channelCount: Math.max(0, selectedChannels),
              excludeChannels: [...uncheckedChannels],
            })}>
            {t('alh.renotifyModal.send')}
          </Button>
        </>
      )}>
      <p className="mb-3 text-[0.88em] text-muted-foreground">{t('alh.renotifyModal.desc', domain)}</p>

      <div className="mb-3">
        <strong>{t('alh.renotifyModal.emailSection')}</strong>
        {emailMonitorOff
          ? <div className={EMPTY} data-slot="renotify-email-monitor-off">{t('alh.renotifyModal.emailMonitorOff')}</div>
          : emailRows.length === 0 ? <div className={EMPTY}>{t('alh.renotifyModal.noRecipients')}</div> : emailRows.map((r) => (
          <RecipientRow key={r.email} checked={!uncheckedEmails.has(r.email)} onToggle={() => toggleEmail(r.email)}>
            {isForwardRow(r) ? (
              // İletim alıcısı: adres + "İletim · <alıcı takım>" (sunucunun Türkçe rol metni basılmaz)
              <>
                <strong className="min-w-0 [overflow-wrap:anywhere]">{r.email}</strong>
                <ForwardBadge teamName={forwardTeamName(r.team_name) || r.name} data-renotify="forward" />
              </>
            ) : (
              <>
                <strong>{r.name || r.email}</strong>
                <SystemRoleBadge role={r.kind === 'TEAM' ? (r.role || t('alh.renotifyModal.kindTeam')) : (r.role || '')} />
                <span className="text-xs text-muted-foreground">{r.email}</span>
              </>
            )}
          </RecipientRow>
        ))}
      </div>

      {channelRows.length > 0 && (
        <div className="mb-3" data-slot="renotify-channels">
          <strong>{t('alh.renotifyModal.channelSection')}</strong>
          {channelRows.map((c) => (
            <RecipientRow key={`ch:${c.group_id}`} checked={c.readable !== false && !uncheckedChannels.has(c.group_id)}
              disabled={c.readable === false} onToggle={() => toggleChannel(c.group_id)}>
              <strong className="min-w-0 [overflow-wrap:anywhere]">{c.group_name || t('alh.renotifyModal.channelUnnamed')}</strong>
              <ToneBadge tone="info">{webhookTypeLabel(t, c.type)}</ToneBadge>
              {c.host && <span className="min-w-0 font-mono text-xs text-muted-foreground [overflow-wrap:anywhere]" data-slot="renotify-channel-host">{c.host}</span>}
              {c.readable === false && (
                <span className="min-w-0 text-xs text-destructive [overflow-wrap:anywhere]" data-slot="renotify-channel-unreadable">
                  {t('alh.renotifyModal.channelUnreadable')}
                </span>
              )}
            </RecipientRow>
          ))}
        </div>
      )}

      <div className="mb-1">
        <strong>{t('alh.renotifyModal.webhookSection')}</strong>
        {blockReason ? (
          <div className={EMPTY}>{t('alh.renotifyModal.webhookOff', blockReason)}</div>
        ) : pushRows.length === 0 ? (
          <div className={EMPTY}>{t('alh.renotifyModal.noRecipients')}</div>
        ) : pushRows.map((r) => {
          const willSend = r.status === 'PENDING'
          return (
            <RecipientRow key={`${isForwardRow(r) ? 'fwd' : 'own'}:${r.username}`} disabled={!willSend} title={willSend ? undefined : r.status}
              checked={willSend && !uncheckedUsers.has(r.username)} onToggle={() => toggleUser(r.username)}>
              <strong>{r.display_name || r.username}</strong>
              <ToneBadge tone={willSend ? 'info' : 'muted'}>{willSend ? t('alh.renotifyModal.willSend') : t('alh.renotifyModal.wontSend')}</ToneBadge>
              {isForwardRow(r) && <ForwardBadge teamName={r.team_name} data-renotify="forward" />}
              <span className="text-xs text-muted-foreground [overflow-wrap:anywhere]">{willSend ? r.username : statusLabel(t, r.status)}</span>
              {/* Aynı kişi (2026-10-21): push bu kişinin öbür hesabına gidecek */}
              {r.same_person_of && (
                <span data-slot="renotify-same-person" className="text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('push.samePersonOf', r.same_person_of)}</span>
              )}
            </RecipientRow>
          )
        })}
      </div>

      <div className="mt-2.5 text-[0.82em] text-muted-foreground">{channelRows.length > 0
        ? t('alh.renotifyModal.selectedTotalCh', selectedCount, selectedEmails, selectedUsers, selectedChannels)
        : t('alh.renotifyModal.selectedTotal', selectedCount, selectedEmails, selectedUsers)}</div>
    </ModalShell>
  )
}
