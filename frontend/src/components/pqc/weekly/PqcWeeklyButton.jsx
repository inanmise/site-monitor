import { useState } from 'react'
import { Mail } from 'lucide-react'
import { useT } from '../../../i18n/index.jsx'
import { Button } from '@/components/shadcn/button'
import PqcWeeklyDialog from './PqcWeeklyDialog.jsx'

/** Kuantum Geçişi başlığındaki "Haftalık özet" düğmesi + penceresi (paket G1). Test kancası: `pqp-weekly-open`. */
export default function PqcWeeklyButton() {
  const t = useT()
  const [open, setOpen] = useState(false)
  return (
    <>
      <Button variant="outline" data-slot="pqp-weekly-open" onClick={() => setOpen(true)}>
        <Mail aria-hidden="true" />
        {t('pqc.wk.open')}
      </Button>
      {open && <PqcWeeklyDialog open={open} onClose={() => setOpen(false)} />}
    </>
  )
}
