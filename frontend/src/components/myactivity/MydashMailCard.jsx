import { useState } from 'react'
import { Mail } from 'lucide-react'
import { useT } from '../../i18n/index.jsx'
import MydashMailDialog from '../mydash/MydashMailDialog.jsx'
import { Card, CardContent, CardHeader, CardTitle } from '@/components/shadcn/card'
import { Button } from '@/components/shadcn/button'

/**
 * Tercihlerim → Kişisel Panom sabah e-posta özeti (P-D, 2026-12-25). Sayfa açılınca istek göndermez: "Ayarla"
 * aboneliği okuyan pencereyi açar (Kişisel Panom menüsündekiyle aynı pencere).
 */
export default function MydashMailCard() {
  const t = useT()
  const [open, setOpen] = useState(false)
  return (
    <Card data-slot="prefs-mydash-mail" className="min-w-0 gap-3 py-4 shadow-none">
      <CardHeader className="px-4">
        <CardTitle className="flex items-center gap-2 text-sm">
          <Mail aria-hidden="true" className="size-4 text-primary" />
          <span className="min-w-0 [overflow-wrap:anywhere]">{t('mydash.mail.card.title')}</span>
        </CardTitle>
      </CardHeader>
      <CardContent className="flex min-w-0 flex-col items-start gap-3 px-4">
        <p className="text-xs leading-snug text-muted-foreground [overflow-wrap:anywhere]">{t('mydash.mail.card.desc')}</p>
        <Button type="button" variant="outline" size="sm" className="pointer-coarse:h-10" onClick={() => setOpen(true)}
          data-slot="prefs-mydash-mail-open">
          {t('mydash.mail.card.open')}
        </Button>
      </CardContent>
      {open && <MydashMailDialog open onClose={() => setOpen(false)} />}
    </Card>
  )
}
