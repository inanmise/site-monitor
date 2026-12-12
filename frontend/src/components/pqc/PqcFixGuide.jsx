import { useState } from 'react'
import { ArrowRight, Building2, ListChecks, ServerCog, TriangleAlert } from 'lucide-react'
import { useT } from '../../i18n/index.jsx'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/shadcn/tabs'
import { cn } from '@/lib/utils'
import AlertBanner from '../ui/AlertBanner.jsx'
import CopyButton from '../ui/CopyButton.jsx'
import SegmentedControl from '../ui/SegmentedControl.jsx'
import { CONFIG_PARTS, CONFIG_SERVERS, serverById, verifyCommands } from './configExamples.js'
import { matchCa } from './caGuide.js'
import { caLabels, caNameParts, fixTabs, hostForCommand, stepsOf } from './pqcFixModel.js'
import { PQC_TONE } from './pqcModel.js'

const TAB_ICON = { steps: ListChecks, config: ServerCog, ca: Building2 }

/**
 * "Nasıl düzeltilir" rehberinin içeriği (2026-12-12, kuantum geçişi paket F1) — TEMBEL parça: yapılandırma örnekleri
 * (`configExamples.js`) ve CA rehberi (`caGuide.js`) yalnız bu dosyayla yüklenir. Üç bölüm: Adımlar (nedenler → neden önemli
 * / ne yapmalı), Yapılandırma (nginx / Apache / IIS / F5 / NetScaler), CA rehberi (zincirdeki CA'ya göre genel yönlendirme).
 * Dış istek YOK; kodlar kopyalanır, çalıştırılmaz.
 *
 * <p>Test kancaları: `pqc-fix-guide` (+ `data-tab`), `pqc-fix-step` (+ `data-code`), `pqc-fix-goto`, `pqc-fix-server`,
 * `pqc-fix-part` (+ `data-part`, `data-vendor`), `pqc-fix-code`, `pqc-fix-verify`, `pqc-fix-ca` (+ `data-kind`,
 * `data-matched`), `pqc-fix-private`, `pqc-fix-ring`.
 */
export default function PqcFixGuide({ input, initialTab = 'steps' }) {
  const t = useT()
  const tabs = fixTabs(input)
  const [tab, setTab] = useState(tabs.includes(initialTab) ? initialTab : 'steps')
  return (
    <Tabs value={tab} onValueChange={setTab} data-slot="pqc-fix-guide" data-tab={tab} className="min-w-0 gap-4">
      <TabsList className="grid h-auto w-full grid-flow-col auto-cols-fr group-data-[orientation=horizontal]/tabs:h-auto">
        {tabs.map((v) => {
          const Icon = TAB_ICON[v]
          return (
            <TabsTrigger key={v} value={v} data-slot="pqc-fix-tab" data-tab={v}
              className="min-h-8 gap-1.5 whitespace-normal px-2 py-1.5 text-center leading-tight pointer-coarse:min-h-10">
              <Icon aria-hidden="true" className="size-4 max-sm:hidden" />
              <span className="[overflow-wrap:break-word]">{t(`pqc.fix.tab.${v}`)}</span>
            </TabsTrigger>
          )
        })}
      </TabsList>
      <TabsContent value="steps" className="min-w-0">
        <StepsPanel input={input} tabs={tabs} onGo={setTab} t={t} />
      </TabsContent>
      {tabs.includes('config') && (
        <TabsContent value="config" className="min-w-0">
          <ConfigPanel input={input} t={t} />
        </TabsContent>
      )}
      <TabsContent value="ca" className="min-w-0">
        <CaPanel input={input} t={t} />
      </TabsContent>
    </Tabs>
  )
}

function RingNote({ input, t }) {
  if (!input?.reasons?.includes('CHROME_P256_CA')) return null
  const labels = caLabels(input.subjects)
  return (
    <div data-slot="pqc-fix-ring" data-ring={input.ring || 'unknown'}
      className="flex min-w-0 flex-col gap-1 rounded-md border border-destructive/40 bg-destructive/5 px-3 py-2 text-xs leading-relaxed">
      <span className="font-semibold">{t('pqc.fix.ring.title')}</span>
      <span className="[overflow-wrap:anywhere]">{t(input.ring ? `pqc.fix.ring.${input.ring}` : 'pqc.fix.ring.unknown')}</span>
      {labels.length > 0 && (
        <span className="text-muted-foreground [overflow-wrap:anywhere]">{t('pqc.fix.ring.cas', labels.join(', '))}</span>
      )}
    </div>
  )
}

function StepsPanel({ input, tabs, onGo, t }) {
  const steps = stepsOf(input)
  return (
    <div className="flex min-w-0 flex-col gap-3">
      <div className="flex min-w-0 flex-wrap items-center gap-2">
        <Badge variant="outline" className={cn('whitespace-normal', PQC_TONE[input.level])}>{t(`pqc.level.${input.level}`)}</Badge>
      </div>
      <p className="m-0 text-sm leading-relaxed text-muted-foreground [overflow-wrap:anywhere]">{t(`pqc.desc.${input.level}`)}</p>
      <RingNote input={input} t={t} />
      {steps.length === 0 ? (
        <p data-slot="pqc-fix-steps-none" className="m-0 text-sm text-muted-foreground">{t('pqc.fix.stepsNone')}</p>
      ) : (
        <ol className="m-0 flex list-none flex-col gap-3 p-0">
          {steps.map(({ code, target }, i) => (
            <li key={code} data-slot="pqc-fix-step" data-code={code}
              className="flex min-w-0 flex-col gap-1.5 rounded-lg border px-3 py-2.5">
              <p className="m-0 text-sm font-semibold [overflow-wrap:anywhere]">{i + 1}. {t(`pqc.reason.${code}`)}</p>
              <p className="m-0 text-xs leading-relaxed [overflow-wrap:anywhere]">
                <span className="font-semibold">{t('pqc.fix.why')}: </span>{t(`pqc.fix.reason.${code}.why`)}
              </p>
              <p className="m-0 text-xs leading-relaxed [overflow-wrap:anywhere]">
                <span className="font-semibold">{t('pqc.fix.do')}: </span>{t(`pqc.fix.reason.${code}.do`)}
              </p>
              {tabs.includes(target) && (
                <div>
                  <Button type="button" variant="outline" size="sm" data-slot="pqc-fix-goto" data-target={target}
                    className="h-auto min-h-8 whitespace-normal text-left pointer-coarse:min-h-10" onClick={() => onGo(target)}>
                    {t(target === 'config' ? 'pqc.fix.gotoConfig' : 'pqc.fix.gotoCa')}<ArrowRight aria-hidden="true" />
                  </Button>
                </div>
              )}
            </li>
          ))}
        </ol>
      )}
      <p className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('pqc.fix.recheck')}</p>
    </div>
  )
}

function CodeBlock({ code, label, t }) {
  return (
    <div className="flex min-w-0 items-start gap-2">
      <pre data-slot="pqc-fix-code" tabIndex={0} aria-label={label}
        className="m-0 min-w-0 flex-1 rounded-md border bg-muted/50 px-3 py-2 font-mono text-xs leading-5 whitespace-pre-wrap text-foreground outline-none [overflow-wrap:anywhere] focus-visible:ring-2 focus-visible:ring-ring">
        {code}
      </pre>
      <CopyButton value={code} label={t('pqc.fix.copy', label)} copiedLabel={t('pqc.fix.copied')}
        className="shrink-0 pointer-coarse:size-10" />
    </div>
  )
}

function ConfigPanel({ input, t }) {
  const [serverId, setServerId] = useState(CONFIG_SERVERS[0].id)
  const server = serverById(serverId)
  const host = hostForCommand(input.domain)
  const verify = verifyCommands(host, input.port)
  return (
    <div className="flex min-w-0 flex-col gap-4">
      <p className="m-0 text-xs leading-relaxed text-muted-foreground [overflow-wrap:anywhere]">{t('pqc.fix.cfg.intro')}</p>
      <div className="flex min-w-0 flex-col gap-1.5" data-slot="pqc-fix-server" data-server={server.id}>
        <span className="text-xs font-semibold">{t('pqc.fix.cfg.serverLabel')}</span>
        <SegmentedControl value={serverId} onChange={setServerId} ariaLabel={t('pqc.fix.cfg.serverLabel')}
          className="max-w-full flex-wrap" options={CONFIG_SERVERS.map((s) => ({ value: s.id, label: s.name }))} />
      </div>
      {CONFIG_PARTS.map((part) => {
        const p = server.parts[part]
        const title = t(`pqc.fix.cfg.part.${part}`)
        return (
          <section key={part} data-slot="pqc-fix-part" data-part={part} data-vendor={p.vendorCheck ? 'true' : 'false'}
            className="flex min-w-0 flex-col gap-2 rounded-lg border px-3 py-2.5">
            <h4 className="m-0 text-sm font-semibold [overflow-wrap:anywhere]">{title}</h4>
            <p className="m-0 text-xs leading-relaxed [overflow-wrap:anywhere]">{t(`pqc.fix.cfg.${server.id}.${part}`)}</p>
            {p.code
              ? <CodeBlock code={p.code} label={`${server.name} — ${title}`} t={t} />
              : <p data-slot="pqc-fix-nocode" className="m-0 text-xs italic text-muted-foreground">{t('pqc.fix.cfg.noCommand')}</p>}
            {p.vendorCheck && (
              <p data-slot="pqc-fix-vendor" className="m-0 flex min-w-0 items-start gap-1.5 text-xs text-warning">
                <TriangleAlert aria-hidden="true" className="mt-0.5 size-3.5 shrink-0" />
                <span className="[overflow-wrap:anywhere]">{t('pqc.fix.cfg.vendorCheck')}</span>
              </p>
            )}
          </section>
        )
      })}
      <section data-slot="pqc-fix-verify" className="flex min-w-0 flex-col gap-2 rounded-lg border px-3 py-2.5">
        <h4 className="m-0 text-sm font-semibold">{t('pqc.fix.cfg.part.verify')}</h4>
        <p className="m-0 text-xs leading-relaxed [overflow-wrap:anywhere]">{t('pqc.fix.cfg.verify.pq')}</p>
        <CodeBlock code={verify.pq} label={t('pqc.fix.cfg.verify.pqLabel')} t={t} />
        <p className="m-0 text-xs leading-relaxed [overflow-wrap:anywhere]">{t('pqc.fix.cfg.verify.chain')}</p>
        <CodeBlock code={verify.chain} label={t('pqc.fix.cfg.verify.chainLabel')} t={t} />
      </section>
      <p className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('pqc.fix.recheck')}</p>
    </div>
  )
}

function CaPanel({ input, t }) {
  const ca = matchCa(caNameParts(input))
  const isPrivate = input.reasons.includes('PRIVATE_PKI')
  const affected = input.reasons.includes('CHROME_P256_CA')
  return (
    <div data-slot="pqc-fix-ca" data-kind={ca.kind} data-matched={ca.matched ? 'true' : 'false'}
      className="flex min-w-0 flex-col gap-3">
      {isPrivate && (
        <div data-slot="pqc-fix-private">
          <AlertBanner tone="info" title={t('pqc.fix.ca.privateTitle')} className="mb-0">{t('pqc.fix.ca.private')}</AlertBanner>
        </div>
      )}
      <p data-slot="pqc-fix-ca-name" className="m-0 text-sm [overflow-wrap:anywhere]">
        {ca.matched ? t('pqc.fix.ca.matched', ca.name)
          : ca.known ? t('pqc.fix.ca.unmatched', ca.name) : t('pqc.fix.ca.noName')}
      </p>
      <RingNote input={input} t={t} />
      <p className="m-0 text-sm leading-relaxed [overflow-wrap:anywhere]">{t(`pqc.fix.ca.kind.${ca.kind}`)}</p>
      {!affected && !isPrivate && (
        <p data-slot="pqc-fix-ca-notneeded" className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('pqc.fix.ca.notAffected')}</p>
      )}
      <section className="flex min-w-0 flex-col gap-1.5 rounded-lg border px-3 py-2.5">
        <h4 className="m-0 text-sm font-semibold">{t('pqc.fix.ca.ask.title')}</h4>
        <ul className="m-0 flex list-disc flex-col gap-1 pl-5 text-xs leading-relaxed">
          {[1, 2, 3].map((n) => <li key={n} className="[overflow-wrap:anywhere]">{t(`pqc.fix.ca.ask.${n}`)}</li>)}
        </ul>
      </section>
      <section className="flex min-w-0 flex-col gap-1.5 rounded-lg border px-3 py-2.5">
        <h4 className="m-0 text-sm font-semibold">{t('pqc.fix.ca.steps.title')}</h4>
        <ol className="m-0 flex list-decimal flex-col gap-1 pl-5 text-xs leading-relaxed">
          {[1, 2, 3, 4].map((n) => <li key={n} className="[overflow-wrap:anywhere]">{t(`pqc.fix.ca.step.${n}`)}</li>)}
        </ol>
      </section>
      {input.reasons.includes('LEAF_P256') && (
        <p data-slot="pqc-fix-leaf" className="m-0 text-xs leading-relaxed [overflow-wrap:anywhere]">{t('pqc.fix.ca.leaf')}</p>
      )}
      <p className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('pqc.fix.ca.verifyNote')}</p>
    </div>
  )
}
