import { createSyncChannel } from '../techerror/capture/imageSync.js'

/**
 * NÖBET RUTİNİ — PENCERELER ARASI SORUN GÖRSELİ EŞİTLEMESİ (2026-12-03). Gün sayfası ile ayrı "Görsel paneli" penceresi
 * aynı takımın açık sorunlarını gösterir; bir pencerede görsel yüklenince / silinince ya da sorun eklenince / çözülünce /
 * silinince öteki pencere sorunları SESSİZCE yeniden okur. Kanal raporu eşitlemesinin aynı kanal kodu
 * (`createSyncChannel`: BroadcastChannel, yoksa localStorage damgası; kendi iletisi yok sayılır). İleti yalnız takım
 * kimliği ve türü taşır — görsel / kişi verisi yok. Damga anahtarı `sm.or.` ile başlar (kişisel depolama: çıkışta silinir).
 */

export const ROUTINE_IMAGES_CHANNEL = 'sm-or-images'
export const ROUTINE_IMAGES_SYNC_KEY = 'sm.or.images.sync'
export const KIND_PROBLEMS = 'problems-changed'

const channel = createSyncChannel({ channelName: ROUTINE_IMAGES_CHANNEL, storageKey: ROUTINE_IMAGES_SYNC_KEY, idField: 'teamId' })

/** Bu pencerede takımın sorunları ya da sorun görselleri değişti — öteki pencerelere duyurulur. */
export function postProblemsChanged(teamId) {
  if (teamId == null || teamId === '') return
  channel.post(teamId, KIND_PROBLEMS)
}

/** Takımın eşitleme iletilerine abone olur; dönen işlev aboneliği kaldırır. */
export function onProblemsChanged(teamId, cb) {
  if (teamId == null || teamId === '') return () => {}
  return channel.on(teamId, cb, [KIND_PROBLEMS])
}
