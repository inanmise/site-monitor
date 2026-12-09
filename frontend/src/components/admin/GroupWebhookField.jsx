import { MessageSquare, Trash2, Undo2 } from 'lucide-react'
import { useT } from '../../i18n/index.jsx'
import Field from '../ui/Field.jsx'
import SearchableSelect from '../ui/SearchableSelect.jsx'
import AlertBanner from '../ui/AlertBanner.jsx'
import ToneBadge from './ToneBadge.jsx'
import { Input } from '@/components/shadcn/input'
import { Button } from '@/components/shadcn/button'
import { webhookTypeLabel, webhookTypeOptions } from './webhookTypes.jsx'
import { inferWebhookType, urlChangePatch, webhookTypeConflict, webhookUrlProblem, workflowTypeMismatch } from './groupWebhookModel.js'

/**
 * Bildirim grubu formunun "Teams / Slack kanalı" bölümü (İ3 §9). Adres yalnız YAZILIR (sunucu geri döndürmez); kayıtlı kanal
 * tür + ana makine ile gösterilir. `error` sunucunun alan hatası (webhook_url / webhook_type) — alanın altında çizilir.
 * Test kancaları: `data-slot="ng-webhook|ng-webhook-saved|ng-webhook-url|ng-webhook-clear|ng-webhook-undo|ng-webhook-workflow-hint"`.
 */
export default function GroupWebhookField({ form, setForm, group, error, onClearError }) {
  const t = useT()
  const had = !!group?.has_webhook
  const clientProblem = webhookUrlProblem(form.webhook_url)
  const urlError = clientProblem ? t(clientProblem) : error?.field === 'webhook_url' ? error.message : undefined
  // İstemci çelişki kuralı = sunucunun (`requireTypeFitsHost`): Slack adresine Teams, Teams adresine Slack türü kaydedilmez
  const conflict = webhookTypeConflict(form, group)
  const typeError = conflict ? t(conflict) : error?.field === 'webhook_type' ? error.message : undefined
  const inferred = inferWebhookType(form.webhook_url)
  const typeOptions = [
    { value: '', label: inferred ? t('ng.webhook.typeAutoIs', webhookTypeLabel(t, inferred)) : t('ng.webhook.typeAuto') },
    ...webhookTypeOptions(t),
  ]
  const set = (patch) => { setForm((f) => ({ ...f, ...patch })); onClearError?.() }

  return (
    <section data-slot="ng-webhook" className="flex min-w-0 flex-col gap-3 rounded-md border p-3">
      <div className="flex min-w-0 items-start gap-2">
        <MessageSquare aria-hidden="true" className="mt-0.5 size-4 shrink-0 text-muted-foreground" />
        <div className="min-w-0">
          <h4 className="text-sm font-semibold">{t('ng.webhook.title')}</h4>
          <p className="text-xs text-muted-foreground">{t('ng.webhook.hint')}</p>
        </div>
      </div>

      {had && (
        <div data-slot="ng-webhook-saved" data-cleared={form.webhook_clear ? 'true' : 'false'}
          className="flex min-w-0 flex-wrap items-center gap-2 text-sm">
          {form.webhook_clear ? (
            <>
              <span className="text-muted-foreground">{t('ng.webhook.willClear')}</span>
              <Button type="button" variant="outline" size="sm" data-slot="ng-webhook-undo" className="pointer-coarse:h-10"
                onClick={() => set({ webhook_clear: false })}>
                <Undo2 aria-hidden="true" /> {t('ng.webhook.undoClear')}
              </Button>
            </>
          ) : (
            <>
              <span className="text-muted-foreground">{t('ng.webhook.saved')}</span>
              <ToneBadge tone="info" className="h-auto whitespace-normal">{webhookTypeLabel(t, group.webhook_type)}</ToneBadge>
              {group.webhook_host && <span className="min-w-0 font-mono text-xs [overflow-wrap:anywhere]">{group.webhook_host}</span>}
              <Button type="button" variant="outline" size="sm" data-slot="ng-webhook-clear" className="pointer-coarse:h-10"
                onClick={() => set({ webhook_clear: true, webhook_url: '' })}>
                <Trash2 aria-hidden="true" /> {t('ng.webhook.clear')}
              </Button>
            </>
          )}
        </div>
      )}

      {!form.webhook_clear && (
        <>
          <Field label={had ? t('ng.webhook.urlReplace') : t('ng.webhook.url')} name="webhook_url"
            hint={had ? t('ng.webhook.urlReplaceHint') : t('ng.webhook.urlHint')} error={urlError}>
            {({ id, describedBy, invalid }) => (
              <Input id={id} type="url" inputMode="url" autoComplete="off" spellCheck={false} data-slot="ng-webhook-url"
                aria-describedby={describedBy} aria-invalid={invalid} value={form.webhook_url}
                placeholder="https://…" onChange={(e) => { const v = e.target.value; setForm((f) => ({ ...f, ...urlChangePatch(f, v) })); onClearError?.() }} />
            )}
          </Field>
          <Field label={t('ng.webhook.type')} name="webhook_type" error={typeError}>
            {({ id }) => (
              <SearchableSelect id={id} ariaLabel={t('ng.webhook.type')} value={form.webhook_type} wrapLabels
                onChange={(v) => set({ webhook_type: v, webhook_type_touched: true })} options={had ? webhookTypeOptions(t) : typeOptions} />
            )}
          </Field>
          {workflowTypeMismatch(form, group) && (
            <div data-slot="ng-webhook-workflow-hint" className="min-w-0">
              <AlertBanner tone="info" className="mb-0" title={t('webhook.workflowHintTitle')}
                actions={<Button type="button" variant="outline" size="sm" className="pointer-coarse:h-10"
                  onClick={() => set({ webhook_type: 'TEAMS_WORKFLOW' })}>{t('webhook.workflowHintAction')}</Button>}>
                {t('webhook.workflowHintBody')}
              </AlertBanner>
            </div>
          )}
        </>
      )}
    </section>
  )
}

/** Liste satırındaki kanal rozeti (adres değil, tür). */
export function GroupWebhookBadge({ group }) {
  const t = useT()
  if (!group?.has_webhook) return null
  return (
    <ToneBadge tone="info" data-slot="ng-webhook-badge" data-type={group.webhook_type || 'TEAMS'}
      title={group.webhook_host || ''} className="h-auto whitespace-normal">
      <MessageSquare aria-hidden="true" /> {t('ng.webhook.badge', webhookTypeLabel(t, group.webhook_type))}
    </ToneBadge>
  )
}
