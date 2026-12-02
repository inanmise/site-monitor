/**
 * "Kişiye bildir" düğmesi + penceresi (2026-12-02) — görev notu ve günün notu için. Pencere yalnız açıkken bağlanır.
 * Props: `{ teamId, source, sourceLabel, taskId?, slot, onSent? }`.
 */
import { useState } from 'react'
import { BellRing } from 'lucide-react'
import { Button } from '@/components/shadcn/button'
import { useT } from '../../../i18n/index.jsx'
import NotifyDialog from './NotifyDialog.jsx'

export default function NotifyButton({ teamId, source, sourceLabel, taskId = null, slot = 'or-notify', onSent = () => {} }) {
  const t = useT()
  const [open, setOpen] = useState(false)
  return (
    <>
      <Button type="button" size="sm" variant="ghost" className="self-start pointer-coarse:min-h-10" data-slot={slot}
        onClick={() => setOpen(true)}>
        <BellRing aria-hidden="true" />{t('or.share.notify')}
      </Button>
      {open && (
        <NotifyDialog open={open} onClose={() => setOpen(false)} teamId={teamId} source={source} sourceLabel={sourceLabel}
          taskId={taskId} onSent={onSent} />
      )}
    </>
  )
}
