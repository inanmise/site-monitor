import { History } from 'lucide-react'
import { useT } from '../i18n/index.jsx'
import { tabMetaKey } from '../utils/pageMeta.js'
import { applyTabView } from '../utils/navigate.js'
import AlertBanner from './ui/AlertBanner.jsx'
import { Button } from '@/components/shadcn/button'

/**
 * "Kaldığınız yere dönün: <sayfa adı>" (2026-12-03, D1). Oturum düştükten / hareketsizlik çıkışından sonra AYNI kişi
 * yeniden girince bir kez görünür (bkz. utils/sessionResume.js). Tek tık: sayfa görünümüyle (süzgeçler dahil) açılır —
 * kendiliğinden yönlendirme yoktur. Kapatılınca bir daha gösterilmez (kayıt girişte tüketildi).
 *
 * Test kancası: `data-slot="resume-strip"` + `data-tab`; düğme `data-action="resume-go"`.
 */
export default function ResumeStrip({ target, onDone }) {
  const t = useT()
  if (!target?.tab) return null
  const page = t(`${tabMetaKey(target.tab)}.title`)
  const go = () => {
    onDone?.()
    applyTabView(target.tab, target.params || {})
  }
  return (
    <div data-slot="resume-strip" data-tab={target.tab}>
      <AlertBanner
        tone="info"
        icon={History}
        title={t('resume.title', page)}
        onDismiss={() => onDone?.()}
        dismissLabel={t('resume.dismiss')}
        actions={(
          <Button type="button" size="sm" data-action="resume-go" className="pointer-coarse:h-10" onClick={go}>
            {t('resume.go')}
          </Button>
        )}
      >
        <span className="[overflow-wrap:anywhere]">{t('resume.body')}</span>
      </AlertBanner>
    </div>
  )
}
