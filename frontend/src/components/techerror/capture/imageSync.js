/**
 * PENCERELER ARASI GÖRSEL EŞİTLEMESİ (2026-10-18): rapor düzenleyicisi ile ayrı "Görsel paneli" penceresi aynı
 * raporun görsellerini gösterir. Bir pencerede yükleme / değiştirme / silme olunca `images-changed`, şablon
 * uygulanınca ya da rapor silinince `report-changed` yayınlanır; öteki pencere YALNIZ görsel listesini (panel: raporu)
 * yeniden okur — düzenleyicinin taslağı, otomatik kaydı ve sürümü etkilenmez (görseller ayrı yazımlardır).
 *
 * <p>Kanal `BroadcastChannel('sm-te-images')`; yoksa localStorage damgası + `storage` olayı. Kendi iletisi yok sayılır
 * (pencere kimliği). İleti yalnız rapor kimliği ve türü taşır — görsel / kişi verisi yok.
 *
 * <p>2026-12-03: kanal kurulumu {@link createSyncChannel} fabrikasına alındı — Nöbet rutini sorun görselleri kendi kanalını
 * (`sm-or-images`, takım kimliğiyle) aynı kodla kurar. Kanal raporunun iletisi ve davranışı birebir aynıdır.
 */

export const IMAGES_CHANNEL = 'sm-te-images'
export const IMAGES_SYNC_KEY = 'sm.te.images.sync'
export const KIND_IMAGES = 'images-changed'
export const KIND_REPORT = 'report-changed'

const SELF = `w-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 10)}`

/**
 * Pencereler arası bir eşitleme kanalı. `channelName` = BroadcastChannel adı, `storageKey` = yedek localStorage damgası,
 * `idField` = iletideki kimlik alanının adı (kanal raporu: `reportId`). Dönüş `{ post(id, kind), on(id, cb, kinds) }`:
 * `post` öteki pencerelere duyurur (kendi pencereye değil), `on` abone olur ve aboneliği kaldıran işlevi döner.
 */
export function createSyncChannel({ channelName, storageKey, idField = 'reportId' }) {
  const listeners = new Set()
  let channel
  let storageBound = false

  function deliver(msg) {
    if (!msg || typeof msg !== 'object' || msg.from === SELF || msg[idField] == null) return
    for (const fn of [...listeners]) {
      try { fn(msg) } catch { /* dinleyici hatası diğerlerini durdurmaz */ }
    }
  }

  function ensureChannel() {
    if (channel !== undefined) return channel
    channel = null
    try {
      if (typeof globalThis.BroadcastChannel === 'function') {
        channel = new globalThis.BroadcastChannel(channelName)
        channel.onmessage = (e) => deliver(e?.data)
        // Node (testler): açık kanal süreci ayakta tutmasın
        channel.unref?.()
      }
    } catch {
      channel = null
    }
    if (!channel && !storageBound) {
      storageBound = true
      try {
        globalThis.addEventListener?.('storage', (e) => {
          if (e?.key !== storageKey || !e.newValue) return
          try { deliver(JSON.parse(e.newValue)) } catch { /* bozuk damga */ }
        })
      } catch { /* yok */ }
    }
    return channel
  }

  function post(id, kind) {
    if (id == null) return
    const msg = { [idField]: String(id), kind, from: SELF, at: Date.now() }
    const ch = ensureChannel()
    if (ch) {
      try { ch.postMessage(msg); return } catch { /* depolamaya düş */ }
    }
    try { globalThis.localStorage?.setItem(storageKey, JSON.stringify(msg)) } catch { /* depolama yok */ }
  }

  function on(id, cb, kinds = null) {
    ensureChannel()
    const want = String(id)
    const fn = (msg) => {
      if (String(msg[idField]) !== want) return
      if (kinds && !kinds.includes(msg.kind)) return
      cb(msg)
    }
    listeners.add(fn)
    return () => { listeners.delete(fn) }
  }

  return { post, on }
}

const reportImages = createSyncChannel({ channelName: IMAGES_CHANNEL, storageKey: IMAGES_SYNC_KEY, idField: 'reportId' })

/** Bu pencerede raporun görselleri (ya da raporun kendisi) değişti — öteki pencerelere duyurulur. */
export function postImagesChanged(reportId, kind = KIND_IMAGES) {
  reportImages.post(reportId, kind)
}

/** Raporun eşitleme iletilerine abone olur (`kinds` boşsa hepsi); dönen işlev aboneliği kaldırır. */
export function onImagesChanged(reportId, cb, kinds = null) {
  return reportImages.on(reportId, cb, kinds)
}

/**
 * İki görsel listesi aynı mı (yuva → görsel kimliği; sıra önemsiz)? Eşitleme okuması değişmeyen listeyi uygulamaz —
 * gereksiz yeniden çizim ve "gönderimden sonra değişti" tahmini olmaz (inceleme 2026-10-18).
 */
export function sameImageList(a, b) {
  const key = (list) => (Array.isArray(list) ? list : [])
    .map((i) => `${i?.slot_id ?? ''}\u0000${i?.id ?? ''}`).sort().join('\u0001')
  return key(a) === key(b)
}

/** Testler: bu pencerenin kimliği. */
export const IMAGES_SYNC_SELF = SELF
