import { Database, Eye, KeyRound, Share2, ShieldCheck, Siren, UserCog } from 'lucide-react'
import { useT } from '../../../i18n/index.jsx'
import { SectionCard, SectionError, SectionSkeleton } from '../userdetail/parts.jsx'
import { Badge } from '@/components/shadcn/badge'
import { shortDay } from './privilegedModel.js'

const WRAP_BADGE = 'h-auto max-w-full justify-start rounded-md text-left font-normal whitespace-normal [overflow-wrap:anywhere] overflow-visible'

/** Takım kaynak kodları (sunucu `DirectoryModel.viewSources`): primary | member | leader | subordinate | manager. */
function sourceText(t, s) {
  const k = `eacc.src.${s}`
  const v = t(k)
  return v === k ? s : v
}

/**
 * Kullanıcı ayrıntısı → "Etkin erişim" (Y2 §11, 2026-12-03): kişinin BUGÜN neye eriştiğini kaynak kaynak açıklar — rol
 * matrisi, görüş / yönetim kapsamı (hangi takım, neden), erişim paylaşımları (kişiye / takımına), 7/24 operatörlüğü, gizli
 * değer gösterme, SQL Playground. Sunucu: `GET /admin/users/{id}/effective-access` (kapsam dışı kişi 404). Okunamayan
 * parça "yok" DEĞİL — "okunamadı" yazar.
 */
export default function EffectiveAccessTab({ section }) {
  const t = useT()
  if (section.status === 'error' && !section.data) return <SectionError title={t('eacc.err')} error={section.error} onRetry={section.reload} />
  const d = section.data
  if (!d) return <SectionCard icon={ShieldCheck} title={t('eacc.title')}><SectionSkeleton rows={4} /></SectionCard>

  const perms = d.permissions || {}
  const grants = Array.isArray(d.grants) ? d.grants : null
  const noc = Array.isArray(d.noc_operator_teams) ? d.noc_operator_teams : null
  const reveal = d.secret_reveal || {}
  const revealTeams = Array.isArray(reveal.teams) ? reveal.teams : []

  return (
    <div data-slot="ud-effective-access" className="flex min-w-0 flex-col gap-3">
      <SectionCard icon={ShieldCheck} title={t('eacc.title')} description={t('eacc.desc')}>
        <ul className="m-0 flex min-w-0 list-none flex-col gap-1.5 p-0 text-sm">
          <li data-slot="eacc-role" className="flex min-w-0 flex-wrap items-center gap-1.5">
            <Badge variant="outline">{perms.role || '—'}</Badge>
            <span className="[overflow-wrap:anywhere]">{t('eacc.roleLine', perms.allowed_actions ?? 0)}</span>
          </li>
          {d.global_admin && <li data-slot="eacc-global" className="text-destructive">{t('eacc.globalAdmin')}</li>}
          {!d.global_admin && d.global_viewer && <li data-slot="eacc-audit">{t('eacc.globalViewer')}</li>}
          {d.bootstrap && <li data-slot="eacc-bootstrap">{t('eacc.bootstrap')}</li>}
          {d.can_sign_in === false && <li className="text-muted-foreground">{t('eacc.cannotSignIn')}</li>}
          {Array.isArray(perms.sensitive) && perms.sensitive.length > 0 && (
            <li data-slot="eacc-sensitive" className="flex min-w-0 flex-wrap items-center gap-1">
              <span className="text-muted-foreground">{t('eacc.sensitive')}</span>
              {perms.sensitive.map((p) => <Badge key={p} variant="outline" className={`${WRAP_BADGE} font-mono`}>{p}</Badge>)}
            </li>
          )}
        </ul>
      </SectionCard>

      <ScopeCard icon={Eye} title={t('eacc.view')} all={d.view_all} allText={t('eacc.viewAll')} teams={d.view_teams} t={t} slot="eacc-view" />
      <ScopeCard icon={UserCog} title={t('eacc.manage')} all={d.manage_all} allText={t('eacc.manageAll')} teams={d.manage_teams} t={t} slot="eacc-manage" />

      <SectionCard icon={Share2} title={t('eacc.grants')}>
        {grants == null ? (
          <p className="m-0 text-sm text-amber-700 dark:text-amber-300" data-slot="eacc-grants-unreadable">{t('eacc.unreadable')}</p>
        ) : grants.length === 0 ? (
          <p className="m-0 text-sm text-muted-foreground">{t('eacc.noGrants')}</p>
        ) : (
          <ul className="m-0 flex min-w-0 list-none flex-col gap-1.5 p-0 text-sm" data-slot="eacc-grants">
            {grants.map((g) => (
              <li key={g.grant_id} data-applies={g.applies ? 'true' : 'false'} className="flex min-w-0 flex-wrap items-center gap-1.5">
                <span className="font-medium [overflow-wrap:anywhere]">{g.owner_team_name || t('priv.unknownTeam')}</span>
                <Badge variant="outline" className="font-normal">{t(`access.level.${g.level}`)}</Badge>
                <span className="text-muted-foreground [overflow-wrap:anywhere]">
                  {g.via === 'user' ? t('eacc.viaUser') : t('eacc.viaTeam', g.via_team_name || t('priv.unknownTeam'))}
                </span>
                {g.expires_at
                  ? <span className="text-xs text-muted-foreground">{t('priv.expiresOn', shortDay(g.expires_at))}</span>
                  : <Badge variant="outline" className="border-amber-500/50 font-normal text-amber-800 dark:text-amber-200">{t('priv.noExpiry')}</Badge>}
                {!g.applies && <Badge variant="secondary">{g.expired ? t('eacc.expired') : t('eacc.notApplied')}</Badge>}
              </li>
            ))}
          </ul>
        )}
      </SectionCard>

      <SectionCard icon={Siren} title={t('eacc.noc')}>
        {noc == null ? <p className="m-0 text-sm text-amber-700 dark:text-amber-300">{t('eacc.unreadable')}</p>
          : noc.length === 0 ? <p className="m-0 text-sm text-muted-foreground">{t('eacc.noNoc')}</p>
            : (
              <div className="flex min-w-0 flex-wrap gap-1" data-slot="eacc-noc">
                {noc.map((x) => <Badge key={x.team_id} variant="secondary" className={WRAP_BADGE}>{x.team_name || t('priv.unknownTeam')}</Badge>)}
              </div>
            )}
      </SectionCard>

      <SectionCard icon={KeyRound} title={t('eacc.secrets')}>
        <p className="m-0 text-sm" data-slot="eacc-reveal">
          {reveal.all_teams ? t('eacc.revealAll') : revealTeams.length > 0 ? t('eacc.revealTeams') : t('eacc.revealNone')}
        </p>
        {!reveal.all_teams && revealTeams.length > 0 && (
          <div className="mt-1.5 flex min-w-0 flex-wrap gap-1">
            {revealTeams.map((x) => <Badge key={x.team_id} variant="secondary" className={WRAP_BADGE}>{x.team_name || t('priv.unknownTeam')}</Badge>)}
          </div>
        )}
      </SectionCard>

      <SectionCard icon={Database} title={t('eacc.sql')}>
        <p className="m-0 text-sm" data-slot="eacc-sql">{d.sql_playground ? t('eacc.sqlYes') : t('eacc.sqlNo')}</p>
      </SectionCard>
    </div>
  )
}

function ScopeCard({ icon, title, all, allText, teams, t, slot }) {
  const list = Array.isArray(teams) ? teams : []
  return (
    <SectionCard icon={icon} title={title}>
      {all ? <p className="m-0 text-sm" data-slot={slot} data-all="true">{allText}</p>
        : list.length === 0 ? <p className="m-0 text-sm text-muted-foreground" data-slot={slot}>{t('eacc.noTeams')}</p>
          : (
            <ul className="m-0 flex min-w-0 list-none flex-col gap-1 p-0 text-sm" data-slot={slot}>
              {list.map((x) => (
                <li key={x.team_id} className="flex min-w-0 flex-wrap items-center gap-1.5">
                  <span className="font-medium [overflow-wrap:anywhere]">{x.team_name || t('priv.unknownTeam')}</span>
                  {(Array.isArray(x.sources) ? x.sources : []).map((s) => (
                    <Badge key={s} variant="outline" className="font-normal text-muted-foreground">{sourceText(t, s)}</Badge>
                  ))}
                </li>
              ))}
            </ul>
          )}
    </SectionCard>
  )
}
