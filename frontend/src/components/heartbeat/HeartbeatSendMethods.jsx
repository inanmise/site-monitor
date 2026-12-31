import { useLanguage, useT } from '../../i18n/index.jsx'
import { cn } from '@/lib/utils'
import { CodeBlock } from './HeartbeatExamples.jsx'
import {
  BODY_MAX_KB, KEY_HEADER, OPTIONAL_FIELDS, RESPONSE_FIELDS, RESPONSE_OPTIONAL_FIELDS, SIGNAL_METHODS, optionalFieldText, recommendedExample, simplestExample,
} from './heartbeatExamplesModel.js'

const SUB = 'm-0 text-xs font-semibold text-foreground'
const MUTED = 'm-0 text-xs text-muted-foreground [overflow-wrap:anywhere]'
const CODE = 'rounded bg-muted px-1 py-0.5 font-mono text-[12px] text-foreground [overflow-wrap:anywhere]'

/**
 * Gönderim yöntemleri (Nabız İzleme, 2026-12-25): üç sinyal (ne zaman, adres eki, etkisi), isteğe bağlı başlıklar / JSON alanları,
 * başarılı yanıtın alanları, önce "en basit" tek satır, sonra "önerilen" kalıp (başlangıç + çıkış koduna göre başarı / hata,
 * aynı çalıştırma kimliği). Bağlantı sekmesinde örneklerin üstünde ve kullanım kılavuzunda aynı bileşen.
 *
 * <p>Anahtar her zaman `X-Heartbeat-Key` başlığında ve ortam değişkeninden (`$SM_HEARTBEAT_KEY`) — burada anahtar asla yazılmaz.
 * Liste düzeni (tablo değil): telefonda satırlar alt alta kayar, adlar / kodlar sarar.
 *
 * Test kancaları: `hbm-methods`, `hbm-methods-key`, `hbm-methods-signals` (öğe `data-signal`), `hbm-methods-fields` (öğe
 * `data-field`), `hbm-methods-body`, `hbm-methods-response`, `hbm-methods-simplest`, `hbm-methods-recommended`.
 */
export default function HeartbeatSendMethods({ pingUrl, className }) {
  const t = useT()
  const { lang } = useLanguage()
  return (
    <div data-slot="hbm-methods" className={cn('flex min-w-0 flex-col gap-3', className)}>
      <p data-slot="hbm-methods-key" className={MUTED}>
        {t('hbm.methods.keyHeader')} <code className={CODE}>{KEY_HEADER}</code>
      </p>

      <div className="flex min-w-0 flex-col gap-1.5">
        <h4 className={SUB}>{t('hbm.methods.signals')}</h4>
        <ul data-slot="hbm-methods-signals" className="m-0 flex list-none flex-col gap-1.5 p-0">
          {SIGNAL_METHODS.map((s) => (
            <li key={s.id} data-signal={s.id} className="flex min-w-0 flex-col gap-0.5 rounded-md border bg-muted/30 px-3 py-2 text-xs">
              <span className="flex min-w-0 flex-wrap items-baseline gap-x-2 gap-y-0.5">
                <span className="font-semibold text-foreground">{t(`hbm.signal.${s.id.toUpperCase()}`)}</span>
                <code className={CODE}>{`POST …${s.suffix || ''}`}</code>
                {!s.suffix && <span className="text-muted-foreground">{t('hbm.methods.noSuffix')}</span>}
              </span>
              <span className="text-muted-foreground [overflow-wrap:anywhere]">{t(`hbm.methods.when.${s.id}`)}</span>
              <span className="text-foreground [overflow-wrap:anywhere]">{t(`hbm.methods.effect.${s.id}`)}</span>
            </li>
          ))}
        </ul>
      </div>

      <div className="flex min-w-0 flex-col gap-1.5">
        <h4 className={SUB}>{t('hbm.methods.optional')}</h4>
        <ul data-slot="hbm-methods-fields" className="m-0 flex list-none flex-col gap-1.5 p-0">
          {OPTIONAL_FIELDS.map((f) => (
            <li key={f.id} data-field={f.id} className="flex min-w-0 flex-col gap-0.5 text-xs">
              <span className="flex min-w-0 flex-wrap items-baseline gap-x-2 gap-y-0.5">
                {f.header ? <code className={CODE}>{f.header}</code> : <span className="text-muted-foreground">{t('hbm.methods.headerNone')}</span>}
                <span className="text-muted-foreground">·</span>
                <code className={CODE}>{`{ "${f.json}": … }`}</code>
              </span>
              <span className="text-muted-foreground [overflow-wrap:anywhere]">{t(`hbm.methods.field.${f.id}`)}</span>
            </li>
          ))}
        </ul>
        <p data-slot="hbm-methods-body" className={MUTED}>{t('hbm.methods.body', BODY_MAX_KB)}</p>
      </div>

      <p data-slot="hbm-methods-response" className={MUTED}>
        {t('hbm.methods.response')}{' '}
        {RESPONSE_FIELDS.map((f, i) => (
          <span key={f}>{i > 0 && ', '}<code className={CODE}>{f}</code></span>
        ))}
        {RESPONSE_OPTIONAL_FIELDS.map((f) => (
          <span key={f}>, <code className={CODE}>{f}</code> {t(optionalFieldText(f))}</span>
        ))}
      </p>

      <CodeBlock slot="hbm-methods-simplest" title={t('hbm.methods.simplest')} code={simplestExample(pingUrl)} copyLabel={t('hbm.ex.copy')} />
      <CodeBlock slot="hbm-methods-recommended" title={t('hbm.methods.recommended')} code={recommendedExample(pingUrl, lang)}
        copyLabel={t('hbm.ex.copy')} />
    </div>
  )
}
