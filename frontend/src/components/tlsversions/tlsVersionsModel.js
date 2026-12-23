/**
 * Desteklenen TLS sürümleri — saf model (2026-12-24). VERİ SUNUCUDAN gelir: satır alanı `tls_versions`
 * (`TlsVersionsView.of`: "1.0".."1.3" → on | off | unknown, `status`, `probed_at`, `via`, `ocsp`, `weak_cipher`,
 * `weak_cipher_suite`, `preferred_cipher`), `tls_negotiated` ("1.0".."1.3") ve `tls_negotiated_cipher`.
 *
 * <p>Kural (sunucu `TlsVersionsView` ile AYNI; ortak doğruluk tablosu `TlsVersionsViewTest.TABLE`):
 * <ul>
 *   <li>Alan yoksa (elle yüklenen sertifika, profil okunamadı, eski sunucu) satır için hiçbir şey çizilmez —
 *       "kapalı" DEĞİL, bilinmiyor. Elle yüklenen satır hiçbir süzgece uymaz.</li>
 *   <li>Bilinmeyen sürüm ASLA yeşil boyanmaz; tahmin yok (anlaşılan sürümden "açık" çıkarımı SUNUCUDA yapılır).</li>
 * </ul>
 */

/** Sürüm sırası (eskiden yeniye) — Java `TlsVersionsView.VERSIONS` ile AYNI. */
export const TLS_VERSIONS = ['1.0', '1.1', '1.2', '1.3']
/** Eski (kapatılması gereken) sürümler. */
export const LEGACY_VERSIONS = ['1.0', '1.1']
/** Sunucu `filter_tls` değerleri — Java `TlsVersionsView.FILTERS` ile AYNI sıra (test Java kaynağını okur). */
export const TLS_FILTERS = ['legacy_on', 'no_tls13', 'tls13_only', 'unknown']

export const ON = 'on'
export const OFF = 'off'
export const UNKNOWN = 'unknown'

/** Profil hiç ölçülmedi. */
export const STATUS_PENDING = 'PENDING'

export function isManualRow(cert) {
  return String(cert?.cert_source || '').toUpperCase() === 'MANUAL'
}

/** Sürümün durumu; alan yoksa ya da tanınmayan değer → unknown. */
export function versionState(map, version) {
  const v = map && typeof map === 'object' ? map[version] : undefined
  return v === ON || v === OFF ? v : UNKNOWN
}

function mapOf(cert) {
  const m = cert?.tls_versions
  return m && typeof m === 'object' && !Array.isArray(m) ? m : null
}

/** Ağ satırında hiçbir sürümün durumu bilinmiyor (alan yok, ölçülmedi ya da ölçüm başarısız). Elle yüklenen: false. */
export function isUnknown(cert) {
  if (!cert || isManualRow(cert)) return false
  const m = mapOf(cert)
  return TLS_VERSIONS.every((v) => versionState(m, v) === UNKNOWN)
}

export function legacyOn(cert) {
  if (!cert || isManualRow(cert)) return false
  const m = mapOf(cert)
  return versionState(m, '1.0') === ON || versionState(m, '1.1') === ON
}

export function noTls13(cert) {
  return !!cert && !isManualRow(cert) && versionState(mapOf(cert), '1.3') === OFF
}

export function tls13Only(cert) {
  if (!cert || isManualRow(cert)) return false
  const m = mapOf(cert)
  return versionState(m, '1.2') === OFF && versionState(m, '1.3') === ON
}

/** Süzgeç: boş / tanınmayan değer = süzgeç yok. Sunucu `TlsVersionsView.matches` ile aynı. */
export function matchesTlsFilter(cert, filter) {
  const f = String(filter ?? '').trim().toLowerCase()
  if (!f || !TLS_FILTERS.includes(f)) return true
  if (f === 'legacy_on') return legacyOn(cert)
  if (f === 'no_tls13') return noTls13(cert)
  if (f === 'tls13_only') return tls13Only(cert)
  return isUnknown(cert)
}

/** Sıralama anahtarı (artan = sorunlu önce): eski açık 0, 1.3 kapalı 1, ölçülmüş 2, bilinmiyor 3, elle 4. */
export function tlsVersionsRank(cert) {
  if (!cert || isManualRow(cert)) return 4
  if (legacyOn(cert)) return 0
  if (noTls13(cert)) return 1
  if (isUnknown(cert)) return 3
  return 2
}

/** "TLSv1.2" / "1.2" → "1.2"; tanınmayan → null. */
export function normalizeVersion(v) {
  if (v == null) return null
  const s = String(v).trim().toUpperCase().replace(/\s+/g, '').replace(/^TLSV?/, '')
  if (s === '1' || s === '1.0') return '1.0'
  return TLS_VERSIONS.includes(s) ? s : null
}

/**
 * Segment tonu: eski açık = warning, modern açık = success, kapalı = muted (üstü çizili), bilinmiyor = nötr kesikli.
 * Renk tek sinyal değil: açık dolu zemin, kapalı üstü çizili, bilinmiyor kesikli kenar + "?".
 */
export function segmentTone(version, state) {
  if (state === ON) return LEGACY_VERSIONS.includes(version) ? 'legacyOn' : 'modernOn'
  if (state === OFF) return 'off'
  return 'unknown'
}

/**
 * Satırın şerit özeti — çizilmeyecekse null (elle yüklenen, alan yok, ya da eski sunucu yanıtı).
 *
 * <p>`mode`: `pending` (profil hiç ölçülmedi — tek nötr segment), `failed` / `blocked` (ölçüm başarısız / SSRF
 * engeli ve hiçbir sürüm bilinmiyor — tek nötr segment), `measured` (dört segment; kısmi ölçümde bazıları bilinmiyor).
 */
export function tlsVersionsOfRow(cert) {
  if (!cert || isManualRow(cert)) return null
  const m = mapOf(cert)
  if (!m) return null
  const status = typeof m.status === 'string' && m.status ? m.status.toUpperCase() : STATUS_PENDING
  const negotiated = normalizeVersion(cert.tls_negotiated)
  const allUnknown = TLS_VERSIONS.every((v) => versionState(m, v) === UNKNOWN)
  let mode = 'measured'
  if (status === STATUS_PENDING && allUnknown) mode = 'pending'
  else if (status === 'BLOCKED' && allUnknown) mode = 'blocked'
  else if (status === 'FAILED' && allUnknown) mode = 'failed'
  const versions = TLS_VERSIONS.map((v) => {
    const state = versionState(m, v)
    return { version: v, state, legacy: LEGACY_VERSIONS.includes(v), negotiated: v === negotiated, tone: segmentTone(v, state) }
  })
  const tri = (x) => (x === ON || x === OFF ? x : UNKNOWN)
  const str = (x) => (typeof x === 'string' && x.trim() ? x.trim() : null)
  return {
    mode,
    status,
    versions,
    negotiated,
    cipher: negotiated ? str(cert.tls_negotiated_cipher) : null,
    ocsp: tri(m.ocsp),
    weak: tri(m.weak_cipher),
    weakSuite: tri(m.weak_cipher) === ON ? str(m.weak_cipher_suite) : null,
    preferred: str(m.preferred_cipher),
    probedAt: str(m.probed_at),
    via: m.via === 'proxy' ? 'proxy' : (str(m.via) ? 'direct' : null),
    legacyOn: versions.some((x) => x.legacy && x.state === ON),
  }
}

/** Ölçülmemiş şerit kipinin metin anahtarı (anahtar adında "failed" yok — hata iletisi kapısı onu hata metni okur). */
export const MODE_KEY = { pending: 'tlsv.mode.pending', failed: 'tlsv.mode.unmeasured', blocked: 'tlsv.mode.blocked' }
/** Ölçülmemiş şerit kipinin açıklama anahtarı (açılır kutuda). */
export const MODE_HINT_KEY = { pending: 'tlsv.mode.pendingHint', failed: 'tlsv.mode.unmeasuredHint', blocked: 'tlsv.mode.blockedHint' }

/** Sürüm durumunun sözcük anahtarı (ekran okuyucu + açıklama). */
export function stateKey(state) {
  return state === ON ? 'tlsv.state.on' : state === OFF ? 'tlsv.state.off' : 'tlsv.state.unknown'
}

/** Sürüme dair öneri notu: eski açık → "eski — kapatın", 1.3 açık → "önerilen", 1.3 kapalı → "açın". */
export function versionNoteKey(version, state) {
  if (LEGACY_VERSIONS.includes(version) && state === ON) return 'tlsv.note.legacyOn'
  if (version === '1.3' && state === ON) return 'tlsv.note.recommended'
  if (version === '1.3' && state === OFF) return 'tlsv.note.enable13'
  return null
}

/**
 * Açılır kutunun tek cümlelik özeti (ölçülmüş şerit): eski açık > 1.3 kapalı > bazı sürümler bilinmiyor > iyi.
 * "İyi" yalnız hiçbir sürüm bilinmezken değil, eski sürümler kapalı ve 1.3 açıkken söylenir.
 */
export function summaryKey(view) {
  if (!view || view.mode !== 'measured') return null
  if (view.legacyOn) return 'tlsv.summary.legacy'
  if (view.versions.some((x) => x.version === '1.3' && x.state === OFF)) return 'tlsv.summary.no13'
  if (view.versions.some((x) => x.state === UNKNOWN)) return 'tlsv.summary.partial'
  return 'tlsv.summary.good'
}

/**
 * Şeridin erişilebilir adı: "TLS sürümleri, example.com: TLS 1.0 kapalı, … TLS 1.2 açık (son bağlantı) …". Bekleyen /
 * başarısız ölçümde durum cümlesi.
 */
export function stripAria(t, label, view) {
  if (!view) return ''
  if (view.mode !== 'measured') return t('tlsv.aria.mode', label, t(MODE_KEY[view.mode]))
  const parts = view.versions.map((x) => `TLS ${x.version} ${t(stateKey(x.state))}${x.negotiated ? ` (${t('tlsv.negotiatedShort')})` : ''}`)
  return t('tlsv.aria.strip', label, parts.join(', '))
}

/** Süzgeç seçenekleri (facet `tls_versions` sayılı). Sunucu `filter_tls` ile aynı değerler. */
export function tlsFilterOptions(t, facets) {
  const n = (k) => (facets?.tls_versions?.[k] != null ? ` (${facets.tls_versions[k]})` : '')
  return TLS_FILTERS.map((k) => ({ value: k, label: `${t(`tlsv.filter.${k}`)}${n(k)}` }))
}

/** Tablo / CSV hücresi metni: "1.2, 1.3" (açıklar); elle yüklenen / alan yok → "". Bilinmeyen sürüm yazılmaz. */
export function onVersionsText(cert) {
  const view = tlsVersionsOfRow(cert)
  if (!view) return ''
  if (view.mode !== 'measured') return view.mode
  return view.versions.filter((x) => x.state === ON).map((x) => x.version).join(', ')
}

/**
 * Pano kısayolu: eski TLS açık kart sayısı, ölçülmemiş ağ kartı sayısı ve sürüm durumu bilinen kart sayısı.
 * Alanı HİÇ olmayan satır (eski sunucu, profil okunamadı) "ölçülmedi" sayılmaz — sunucu bir şey söylemedi; yalnız
 * alanı gelen ama hiçbir sürümü bilinmeyen satır `unknown`'a girer. `known` = en az bir sürümü bilinen satır.
 */
export function legacyQuickState(rows) {
  let count = 0
  let unknown = 0
  let known = 0
  for (const c of Array.isArray(rows) ? rows : []) {
    if (!c || isManualRow(c) || !mapOf(c)) continue
    if (legacyOn(c)) count++
    if (isUnknown(c)) unknown++
    else known++
  }
  return { count, unknown, known }
}
