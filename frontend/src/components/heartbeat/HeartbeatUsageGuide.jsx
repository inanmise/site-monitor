import { BookOpen } from 'lucide-react'
import { useT } from '../../i18n/index.jsx'
import ModalShell from '../ui/ModalShell.jsx'
import { PHONE_FULLSCREEN } from '../ui/modalClasses.js'
import { Accordion, AccordionContent, AccordionItem, AccordionTrigger } from '@/components/shadcn/accordion'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import { cn } from '@/lib/utils'
import HeartbeatExamples, { CodeBlock } from './HeartbeatExamples.jsx'
import HeartbeatSendMethods from './HeartbeatSendMethods.jsx'
import {
  BODY_MAX_KB, EXIT_CODE_HEADER, GUIDE_RESPONSES, KEY_ENV, KEY_HEADER, PLACEHOLDER_URL, RESPONSE_FIELDS, RESPONSE_OPTIONAL_FIELDS, optionalFieldText, RUN_ID_HEADER, RUN_ID_MAX,
  firstSignalTest, guideResponseKey,
} from './heartbeatExamplesModel.js'
import { absolutePingUrl } from './heartbeatModel.js'

/** Bölümler — sıra kalıcı (test kancası `hbm-guide-sec` + `data-section`). */
export const GUIDE_SECTIONS = Object.freeze(['steps', 'methods', 'alarms', 'request', 'response', 'examples', 'test', 'trouble', 'security'])
const OPEN_BY_DEFAULT = ['steps', 'methods']

const P = 'm-0 text-sm text-foreground [overflow-wrap:anywhere]'
const MUTED = 'm-0 text-xs text-muted-foreground [overflow-wrap:anywhere]'
const CODE = 'rounded bg-muted px-1 py-0.5 font-mono text-[12px] text-foreground [overflow-wrap:anywhere]'
const LIST = 'm-0 flex list-none flex-col gap-2 p-0'
const ITEM = 'flex min-w-0 flex-col gap-0.5 text-sm [overflow-wrap:anywhere]'

function Item({ term, children }) {
  return (
    <li className={ITEM}>
      <span className="font-semibold text-foreground">{term}</span>
      <span className="text-muted-foreground">{children}</span>
    </li>
  )
}

/**
 * Nabız izleme kullanım kılavuzu (2026-12-25, kullanıcı bildirimi: "nasıl POST isteği gönderilecek, nasıl çağrılacak, eksik").
 *
 * <p>Sayfa başlığından (izleme yokken / alarm görünümündeyken de), Bağlantı sekmesinden, anahtar penceresinden, formdan ve boş
 * durumdan açılır. Bir izlemeden açılınca örnekler o izlemenin GERÇEK ping adresini kullanır; sayfa düzeyinde yer tutucu
 * ({@link PLACEHOLDER_URL}). Anahtar burada HİÇBİR zaman yazılmaz — örnekler ortam değişkeninden (`$SM_HEARTBEAT_KEY`) okur.
 *
 * <p>İstek / yanıt başvurusu sunucuyla birebir (`HeartbeatPingController`, `HeartbeatIngestService`; kapı
 * `heartbeatExamples.test.js` Java kaynağını okur). Tembel parça: yalnız açılınca indirilir.
 *
 * `openSection` (H1, 2026-12-25): yalnız o bölüm açık başlar (ilk sinyal bekleyicisinin "sorun giderme" bağlantısı);
 * verilmezse bugünkü açık bölümler.
 *
 * Test kancaları: `hbm-guide` (+ `data-mode` monitor|page), bölüm `hbm-guide-sec` (+ `data-section`), adres `hbm-guide-url`,
 * yanıt satırı `hbm-guide-resp` (+ `data-code`, `data-status`), ilk deneme `hbm-guide-test-code`, kapat `hbm-guide-close`.
 */
export default function HeartbeatUsageGuide({ open = true, onClose, monitor = null, openSection = null }) {
  const t = useT()
  if (!open) return null
  const url = absolutePingUrl(monitor?.ping_url).url
  const fromMonitor = Boolean(url)
  const shownUrl = url || PLACEHOLDER_URL
  const sec = (id, title, body) => (
    <AccordionItem key={id} value={id} data-slot="hbm-guide-sec" data-section={id}>
      <AccordionTrigger className="pointer-coarse:min-h-10 [overflow-wrap:anywhere]">{title}</AccordionTrigger>
      <AccordionContent className="flex min-w-0 flex-col gap-3">{body}</AccordionContent>
    </AccordionItem>
  )

  return (
    <ModalShell open onClose={onClose} icon={BookOpen} size="lg" scrollBody className={PHONE_FULLSCREEN}
      title={t('hbm.guide.title')}
      footer={<Button type="button" data-slot="hbm-guide-close" className="pointer-coarse:h-10" onClick={onClose}>{t('hbm.guide.close')}</Button>}>
      <div data-slot="hbm-guide" data-mode={fromMonitor ? 'monitor' : 'page'} className="flex min-w-0 flex-col gap-3">
        <p className={P}>{t('hbm.guide.intro')}</p>
        {fromMonitor ? (
          <div className="flex min-w-0 flex-col gap-1.5">
            <p className={MUTED}>{t('hbm.guide.forMonitor', monitor?.name || '')}</p>
            <CodeBlock slot="hbm-guide-url" code={url} copyLabel={t('hbm.conn.copyUrl')} />
          </div>
        ) : (
          <p data-slot="hbm-guide-placeholder" className={MUTED}>{t('hbm.guide.placeholderNote')}</p>
        )}

        <Accordion type="multiple" defaultValue={GUIDE_SECTIONS.includes(openSection) ? [openSection] : OPEN_BY_DEFAULT} className="min-w-0">
          {sec('steps', t('hbm.guide.sec.steps'), (
            <ol className="m-0 flex list-decimal flex-col gap-2 ps-5 text-sm">
              <li className="[overflow-wrap:anywhere]">{t('hbm.guide.step1')}</li>
              <li className="[overflow-wrap:anywhere]">{t('hbm.guide.step2', KEY_ENV)}</li>
              <li className="[overflow-wrap:anywhere]">{t('hbm.guide.step3')}</li>
            </ol>
          ))}

          {sec('methods', t('hbm.guide.sec.methods'), <HeartbeatSendMethods pingUrl={url || null} />)}

          {sec('alarms', t('hbm.guide.sec.alarms'), (
            <>
              <ul className={LIST}>
                <Item term={t('incov.type.HEARTBEAT_LATE')}>{t('hbm.guide.flow.late')}</Item>
                <Item term={t('incov.type.HEARTBEAT_FAIL')}>{t('hbm.guide.flow.fail')}</Item>
                <Item term={t('incov.type.HEARTBEAT_OVERRUN')}>{t('hbm.guide.flow.overrun')}</Item>
              </ul>
              <p className={MUTED}>{t('hbm.guide.flow.business')}</p>
            </>
          ))}

          {sec('request', t('hbm.guide.sec.request'), (
            <ul className={LIST}>
              <Item term={t('hbm.guide.req.methodTerm')}>{t('hbm.guide.req.method')}</Item>
              <li className={ITEM}>
                <span className="font-semibold text-foreground">{t('hbm.guide.req.urlTerm')}</span>
                <code className={cn(CODE, 'self-start')}>{`${shownUrl}[/start | /fail | /success]`}</code>
                <span className="text-muted-foreground">{t('hbm.guide.req.url')}</span>
              </li>
              <Item term={KEY_HEADER}>{t('hbm.guide.req.key')}</Item>
              <Item term={RUN_ID_HEADER}>{t('hbm.guide.req.runId', RUN_ID_MAX)}</Item>
              <Item term={EXIT_CODE_HEADER}>{t('hbm.guide.req.exitCode')}</Item>
              <Item term={t('hbm.guide.req.bodyTerm')}>{t('hbm.guide.req.body', BODY_MAX_KB)}</Item>
              <Item term={t('hbm.guide.req.maskTerm')}>{t('hbm.guide.req.mask')}</Item>
            </ul>
          ))}

          {sec('response', t('hbm.guide.sec.response'), (
            <>
              <p className={MUTED}>
                {t('hbm.guide.resp.okFields')}{' '}
                {RESPONSE_FIELDS.map((f, i) => <span key={f}>{i > 0 && ', '}<code className={CODE}>{f}</code></span>)}
                {RESPONSE_OPTIONAL_FIELDS.map((f) => <span key={f}>, <code className={CODE}>{f}</code> {t(optionalFieldText(f))}</span>)}
              </p>
              <ul className={LIST}>
                {GUIDE_RESPONSES.map((row) => (
                  <li key={`${row.status}-${row.code || 'OK'}`} data-slot="hbm-guide-resp" data-status={row.status} data-code={row.code || 'OK'}
                    className="flex min-w-0 flex-col gap-1 rounded-md border px-3 py-2 text-sm">
                    <span className="flex min-w-0 flex-wrap items-center gap-2">
                      <Badge variant={row.status === 200 ? 'default' : 'outline'} className="h-auto rounded-md px-1.5 py-0.5 font-mono text-xs whitespace-normal">
                        {row.status}
                      </Badge>
                      {row.code && <code className={CODE}>{row.code}</code>}
                    </span>
                    <span className="text-muted-foreground [overflow-wrap:anywhere]">{t(guideResponseKey(row))}</span>
                  </li>
                ))}
              </ul>
              <p className={MUTED}>{t('hbm.guide.resp.errorBody')}</p>
            </>
          ))}

          {sec('examples', t('hbm.guide.sec.examples'), <HeartbeatExamples pingUrl={url || null} />)}

          {sec('test', t('hbm.guide.sec.test'), (
            <>
              <p className={P}>{t('hbm.guide.test.intro')}</p>
              <CodeBlock slot="hbm-guide-test-code" code={firstSignalTest(url || null)} copyLabel={t('hbm.ex.copy')} />
              <p className={MUTED}>{t('hbm.guide.test.expect')}</p>
              <p className={MUTED}>{t('hbm.guide.test.history')}</p>
            </>
          ))}

          {sec('trouble', t('hbm.guide.sec.trouble'), (
            <ul className={LIST}>
              <Item term={t('hbm.guide.trouble.proxyTerm')}>{t('hbm.guide.trouble.proxy')}</Item>
              <Item term={t('hbm.guide.trouble.caTerm')}>{t('hbm.guide.trouble.ca')}</Item>
              <Item term={t('hbm.guide.trouble.egressTerm')}>{t('hbm.guide.trouble.egress')}</Item>
              <Item term={t('hbm.guide.trouble.codesTerm')}>{t('hbm.guide.trouble.codes')}</Item>
              <Item term={t('hbm.guide.trouble.clockTerm')}>{t('hbm.guide.trouble.clock')}</Item>
              <Item term={t('hbm.guide.trouble.nonblockingTerm')}>{t('hbm.guide.trouble.nonblocking')}</Item>
              <Item term={t('hbm.guide.trouble.timeoutTerm')}>{t('hbm.guide.trouble.timeout')}</Item>
            </ul>
          ))}

          {sec('security', t('hbm.guide.sec.security'), (
            <ul className={LIST}>
              <Item term={t('hbm.guide.security.keyTerm')}>{t('hbm.guide.security.key')}</Item>
              <Item term={t('hbm.guide.security.revealTerm')}>{t('hbm.guide.security.reveal')}</Item>
              <Item term={t('hbm.guide.security.rotateTerm')}>{t('hbm.guide.security.rotate')}</Item>
              <Item term={t('hbm.guide.security.sourcesTerm')}>{t('hbm.guide.security.sources')}</Item>
              <Item term={t('hbm.guide.security.noUrlTerm')}>{t('hbm.guide.security.noUrl')}</Item>
            </ul>
          ))}
        </Accordion>
      </div>
    </ModalShell>
  )
}
