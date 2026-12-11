// Hatırlatmalar (2026-12-11) — `/api/reminders/**` uç mock'u. Gerçek uzunlukta AD takım adı, uzun başlıklar, her durumdan
// (geciken, bugün, yaklaşan, tarihsiz, tamamlanmış, geçerlilik sorusu) kart; istekler `st.requests` içine yazılır.
// `mockApi` (monitorMocks) SONRA çağrılır: Playwright son kaydedilen yolu önce dener.
import { orPng } from './oncallRoutineMocks.js'

export const RM_TEAM_ID = 41
export const RM_TEAM_NAME = 'Dijital Kanallar Uygulama Destek Takımı (7/24 Nöbet Grubu)'
export const RM_NOW = '2026-12-11T07:30:00Z'   // İstanbul 10:30, Perşembe

const LIMITS = {
  max_title: 200, max_notes: 4000, max_url: 2000, max_tags: 20, max_tag_len: 50, max_subtasks: 50,
  max_subtask_title: 200, max_lead_values: 6, max_lead_days: 3650, max_images: 8, max_image_bytes: 5242880,
  max_lists: 50, max_list_name: 80, max_per_team: 500, max_per_user: 200, max_every_months: 120, max_every_years: 50,
  colors: ['blue', 'green', 'amber', 'red', 'violet', 'teal', 'pink', 'slate'],
}

function row(over) {
  return {
    id: 0, owner_type: 'TEAM', team_id: RM_TEAM_ID, team_name: RM_TEAM_NAME, list_id: null,
    title: '', notes: '', url: '', flagged: false, priority: 'NONE', tags: [],
    due_date: null, due_time: null, due_at: null,
    repeat_unit: 'NONE', repeat_every: 1, lead_days: [30, 7, 1], notify_mail: true, notify_push: true,
    responsible_user_id: null, responsible_name: null, responsible_state: null,
    status: 'ACTIVE', state: 'upcoming', done_at: null, done_by_name: null, done_note: null, validity_due: false,
    subtasks_total: 0, subtasks_done: 0, image_count: 0,
    created_at: '2026-11-01T08:00:00Z', created_by_name: 'Ayşe Yılmaz Karaca (Dijital Kanallar / Uygulama Destek Uzmanı)',
    updated_at: '2026-11-02T08:00:00Z', updated_by_name: 'Ayşe Yılmaz Karaca (Dijital Kanallar / Uygulama Destek Uzmanı)',
    version: 1, can_edit: true, ...over,
  }
}

export function reminderState() {
  const lists = [
    { id: 1, owner_type: 'TEAM', team_id: RM_TEAM_ID, team_name: RM_TEAM_NAME, name: 'Sözleşmeler ve tedarikçi yenilemeleri', color: 'blue', active_count: 2, version: 1, can_edit: true },
    { id: 2, owner_type: 'TEAM', team_id: RM_TEAM_ID, team_name: RM_TEAM_NAME, name: 'Lisanslar', color: 'green', active_count: 1, version: 1, can_edit: true },
    { id: 3, owner_type: 'USER', team_id: null, team_name: null, name: 'Kişisel işlerim', color: 'violet', active_count: 1, version: 1, can_edit: true },
  ]
  const items = [
    row({
      id: 101, list_id: 1, title: 'Kurumsal ödeme altyapısı tedarikçi sözleşmesinin yıllık yenilemesi ve hukuk onayının alınması',
      notes: 'Hukuk biriminden onay alınmalı; satın alma talebi en geç iki hafta önce açılmalı.\nEk: geçen yılın sözleşmesi ortak klasörde.',
      url: 'https://intranet.example.com/sozlesmeler/odeme-altyapisi?yil=2026', flagged: true, priority: 'HIGH',
      tags: ['sözleşme', 'hukuk', 'satın-alma'], due_date: '2026-12-08', due_time: '17:00', due_at: '2026-12-08T14:00:00',
      repeat_unit: 'YEAR', repeat_every: 1, state: 'overdue', subtasks_total: 5, subtasks_done: 3, image_count: 2,
      responsible_user_id: 'u-1', responsible_name: 'Mehmet Can Öztürk (Ödeme Sistemleri / Kıdemli Analist)', responsible_state: 'left',
    }),
    row({ id: 102, list_id: 2, title: 'Veritabanı lisans yenilemesi', due_date: '2026-12-11', due_time: null, due_at: '2026-12-11T00:00:00',
      priority: 'MEDIUM', tags: ['lisans'], state: 'due_today', repeat_unit: 'MONTH', repeat_every: 12 }),
    row({ id: 103, list_id: 1, title: 'SSL sertifika tedarikçisi ile yıllık fiyat görüşmesi', due_date: '2026-12-24', due_time: '10:00',
      due_at: '2026-12-24T07:00:00', priority: 'LOW', state: 'upcoming', validity_due: true }),
    row({ id: 104, owner_type: 'USER', team_id: null, team_name: null, list_id: 3, title: 'Yıllık izin planını yöneticiye gönder',
      due_date: null, due_time: null, due_at: null, state: 'undated', lead_days: [] }),
    row({ id: 105, list_id: null, title: 'Felaket kurtarma tatbikatı raporu', due_date: '2026-11-30', due_time: null, due_at: '2026-11-30T00:00:00',
      status: 'DONE', state: 'done', done_at: '2026-11-30T12:10:00Z', done_by_name: 'Ayşe Yılmaz Karaca (Dijital Kanallar / Uygulama Destek Uzmanı)', done_note: 'Rapor paylaşıldı.' }),
    row({ id: 106, list_id: 2, title: 'İzleme ajanları lisans sayısını gözden geçir', due_date: '2027-01-15', due_time: '09:00',
      due_at: '2027-01-15T06:00:00', state: 'upcoming', flagged: true }),
  ]
  const details = {
    101: {
      subtasks: [
        { id: 1, title: 'Hukuk biriminden görüş al', done: true, done_at: '2026-11-20T09:00:00Z', done_by_name: 'Ayşe Yılmaz Karaca' },
        { id: 2, title: 'Satın alma talebini aç', done: true, done_at: '2026-11-21T09:00:00Z', done_by_name: 'Ayşe Yılmaz Karaca' },
        { id: 3, title: 'Tedarikçiden teklif iste', done: true, done_at: '2026-11-22T09:00:00Z', done_by_name: 'Ayşe Yılmaz Karaca' },
        { id: 4, title: 'Bütçe onayını al', done: false, done_at: null, done_by_name: null },
        { id: 5, title: 'İmzalı sözleşmeyi arşive yükle', done: false, done_at: null, done_by_name: null },
      ],
      images: [
        { id: 901, file_name: 'teklif.png', content_type: 'image/png', size_bytes: 1200, width: 64, height: 48, created_at: '2026-11-22T09:00:00Z', created_by_name: 'Ayşe Yılmaz Karaca' },
        { id: 902, file_name: 'onay.png', content_type: 'image/png', size_bytes: 1200, width: 64, height: 48, created_at: '2026-11-22T09:05:00Z', created_by_name: 'Ayşe Yılmaz Karaca' },
      ],
      completions: [{ target_date: '2025-12-08', done_at: '2025-12-05T10:00:00Z', done_by_name: 'Ayşe Yılmaz Karaca', note: 'Geçen yıl yenilendi.' }],
    },
  }
  return {
    lists, items, details, nextId: 200, nextImg: 950, nextList: 10,
    teams: [{ id: RM_TEAM_ID, name: RM_TEAM_NAME, can_write: true }],
    members: [
      { user_id: 'u-2', name: 'Ayşe Yılmaz Karaca (Dijital Kanallar / Uygulama Destek Uzmanı)', active: true },
      { user_id: 'u-3', name: 'Zeynep Arslan (Dijital Kanallar / Takım Lideri)', active: true },
    ],
    requests: [],
  }
}

function detailOf(st, id) {
  const it = st.items.find((x) => String(x.id) === String(id))
  if (!it) return null
  const d = st.details[it.id] || { subtasks: [], images: [], completions: [] }
  st.details[it.id] = d
  return { ...it, subtasks: d.subtasks, images: d.images, completions: d.completions }
}

const json = (body, status = 200) => ({ status, contentType: 'application/json', body: JSON.stringify(body) })

/** @param opts.state hazır durum (varsayılan {@link reminderState}); @param opts.unsupported eski sunucu (404) */
export async function mockReminders(page, opts = {}) {
  const st = opts.state || reminderState()
  await page.route((u) => new URL(u).pathname.startsWith('/api/reminders'), async (route) => {
    const req = route.request()
    const u = new URL(req.url())
    const p = u.pathname
    const m = req.method()
    let body = null
    try { body = req.postDataJSON() } catch { body = null }
    st.requests.push({ method: m, path: p, body })
    if (opts.unsupported) return route.fulfill(json({ success: false, error: 'Not found' }, 404))
    if (p === '/api/reminders' && m === 'GET') {
      return route.fulfill(json({ success: true, data: {
        items: st.items, lists: st.lists, teams: st.teams, can_personal: true, server_now: RM_NOW,
        truncated: false, settings: { enabled: true, send_time: '09:00' }, limits: LIMITS,
      } }))
    }
    if (p === '/api/reminders/team-members') return route.fulfill(json({ success: true, data: st.members }))
    let mm = /^\/api\/reminders\/images\/(\d+)$/.exec(p)
    if (mm) return route.fulfill({ status: 200, contentType: 'image/png', body: orPng(64, 48) })
    if (p === '/api/reminders' && m === 'POST') {
      const id = st.nextId++
      const subs = (body?.subtasks || []).map((s, i) => ({ id: i + 1, title: s.title, done: !!s.done, done_at: null, done_by_name: null }))
      const r = row({ ...body, id, version: 1, state: body?.due_date ? 'upcoming' : 'undated',
        team_name: body?.owner_type === 'TEAM' ? RM_TEAM_NAME : null, subtasks_total: subs.length, subtasks_done: subs.filter((s) => s.done).length })
      delete r.new_list; delete r.subtasks
      st.items.unshift(r)
      st.details[id] = { subtasks: subs, images: [], completions: [] }
      return route.fulfill(json({ success: true, data: detailOf(st, id) }))
    }
    if (p === '/api/reminders/lists' && m === 'POST') {
      const l = { id: st.nextList++, owner_type: body?.owner_type || 'TEAM', team_id: body?.team_id ?? null, team_name: body?.team_id ? RM_TEAM_NAME : null,
        name: body?.name || '', color: body?.color || 'blue', active_count: 0, version: 1, can_edit: true }
      st.lists.push(l)
      return route.fulfill(json({ success: true, data: l }))
    }
    mm = /^\/api\/reminders\/lists\/(\d+)$/.exec(p)
    if (mm) {
      const l = st.lists.find((x) => x.id === Number(mm[1]))
      if (m === 'DELETE') {
        st.lists = st.lists.filter((x) => x.id !== Number(mm[1]))
        let moved = 0
        for (const it of st.items) if (it.list_id === Number(mm[1])) { it.list_id = null; moved++ }
        return route.fulfill(json({ success: true, data: { moved } }))
      }
      Object.assign(l, body, { version: l.version + 1 })
      return route.fulfill(json({ success: true, data: l }))
    }
    mm = /^\/api\/reminders\/(\d+)\/subtasks\/(\d+)\/toggle$/.exec(p)
    if (mm) {
      const d = detailOf(st, mm[1])
      const s = d.subtasks.find((x) => x.id === Number(mm[2]))
      s.done = !!body?.done
      const it = st.items.find((x) => x.id === Number(mm[1]))
      it.subtasks_done = d.subtasks.filter((x) => x.done).length
      it.version++
      return route.fulfill(json({ success: true, data: detailOf(st, mm[1]) }))
    }
    mm = /^\/api\/reminders\/(\d+)\/images$/.exec(p)
    if (mm) {
      const d = detailOf(st, mm[1])
      const img = { id: st.nextImg++, file_name: 'yuklenen.png', content_type: 'image/png', size_bytes: 1200, width: 64, height: 48,
        created_at: RM_NOW, created_by_name: 'demo' }
      st.details[Number(mm[1])].images.push(img)
      const it = st.items.find((x) => x.id === Number(mm[1]))
      it.image_count = d.images.length + 1
      return route.fulfill(json({ success: true, data: { image: img } }))
    }
    mm = /^\/api\/reminders\/(\d+)\/images\/(\d+)$/.exec(p)
    if (mm && m === 'DELETE') {
      const d = st.details[Number(mm[1])]
      d.images = d.images.filter((x) => x.id !== Number(mm[2]))
      return route.fulfill(json({ success: true, data: { deleted: true } }))
    }
    mm = /^\/api\/reminders\/(\d+)\/(complete|reopen|validity)$/.exec(p)
    if (mm) {
      const it = st.items.find((x) => x.id === Number(mm[1]))
      it.version++
      if (mm[2] === 'complete') {
        if (it.repeat_unit !== 'NONE') {
          it.due_date = '2027-12-08'; it.due_at = '2027-12-08T14:00:00'; it.state = 'upcoming'
          return route.fulfill(json({ success: true, data: { reminder: it, advanced: true, next_due_date: '2027-12-08' } }))
        }
        Object.assign(it, { status: 'DONE', state: 'done', done_at: RM_NOW, done_by_name: 'demo', done_note: body?.note || null })
        return route.fulfill(json({ success: true, data: { reminder: it, advanced: false, next_due_date: null } }))
      }
      if (mm[2] === 'reopen') {
        Object.assign(it, { status: 'ACTIVE', state: 'upcoming', done_at: null, done_by_name: null })
        return route.fulfill(json({ success: true, data: { reminder: it } }))
      }
      if (body?.action === 'remove') {
        st.items = st.items.filter((x) => x.id !== it.id)
        return route.fulfill(json({ success: true, data: { deleted: true } }))
      }
      it.validity_due = false
      return route.fulfill(json({ success: true, data: { reminder: it } }))
    }
    mm = /^\/api\/reminders\/(\d+)$/.exec(p)
    if (mm) {
      const d = detailOf(st, mm[1])
      if (!d) return route.fulfill(json({ success: false, code: 'NOT_FOUND', error: 'Hatırlatma bulunamadı.' }, 404))
      if (m === 'GET') return route.fulfill(json({ success: true, data: d }))
      if (m === 'DELETE') {
        st.items = st.items.filter((x) => x.id !== Number(mm[1]))
        return route.fulfill(json({ success: true, data: { deleted: true } }))
      }
      const it = st.items.find((x) => x.id === Number(mm[1]))
      const { version, subtasks, new_list, ...rest } = body || {}
      Object.assign(it, rest, { version: it.version + 1 })
      if (subtasks) {
        st.details[it.id].subtasks = subtasks.map((s, i) => ({ id: s.id ?? 100 + i, title: s.title, done: !!s.done, done_at: null, done_by_name: null }))
        it.subtasks_total = subtasks.length
        it.subtasks_done = subtasks.filter((s) => s.done).length
      }
      return route.fulfill(json({ success: true, data: detailOf(st, it.id) }))
    }
    return route.fulfill(json({ success: false, code: 'NOT_FOUND' }, 404))
  })
  return st
}
