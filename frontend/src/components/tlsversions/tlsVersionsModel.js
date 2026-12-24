/**
 * Desteklenen TLS sürümleri — saf model (2026-12-24). VERİ SUNUCUDAN gelir: satır alanı `tls_versions`
 * (`TlsVersionsView.of`: "1.0".."1.3" → on | off | unknown, `status`, `probed_at`, `via`, `ocsp`, `weak_cipher`,
 * `weak_cipher_suite`, `preferred_cipher`, `conflict`), `tls_negotiated` ("1.0".."1.3") ve profil okuması hata verdiyse
 * `tls_versions_unreadable`. Şifre takımı liste satırında YOK (pencere ayrıntısı `negotiated.cipher_suite` okur).
 *
 * <p>Kural (sunucu `TlsVersionsView` ile AYNI; ortak doğruluk tablosu `TlsVersionsViewTest.TABLE`):
 * <ul>
 *   <li>Alan yoksa (elle yüklenen sertifika, eski sunucu) satır için hiçbir şey çizilmez — "kapalı" DEĞİL, bilinmiyor;
 *       profil OKUNAMADIYSA (`tls_versions_unreadable`) tek nötr "okunamadı" segmenti. Alanı olmayan satır hiçbir
 *       süzgece (bilinmiyor dahil) uymaz.</li>
 *   <li>Bilinmeyen sürüm ASLA yeşil boyanmaz; tahmin yok (anlaşılan sürümden "açık" çıkarımı SUNUCUDA yapılır).</li>
 *   <li>Profil "kapalı" dediği hâlde son bağlantı o sürümü kullandıysa sunucu sürümü `unknown` + `conflict` yazar:
 *       arayüz "profil ile son bağlantı çelişiyor — yeniden ölçün" der.</li>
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
/** Satır alanında profil ile son bağlantının çeliştiği sürümler — Java `TlsVersionsView.CONFLICT`. */
export const CONFLICT = 'conflict'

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

/** Profil ile son bağlantının çeliştiği sürümler (yalnız tanınan sürümler; yoksa boş dizi). */
export function conflictsOf(map) {
  const l = map && typeof map === 'object' ? map[CONFLICT] : null
  return Array.isArray(l) ? TLS_VERSIONS.filter((v) => l.includes(v)) : []
}

/**
 * Ağ satırının alanı VAR ve hiçbir sürümün durumu bilinmiyor (henüz ölçülmedi ya da ölçüm başarısız). Alanı olmayan
 * satır (profil okunamadı, eski sunucu) "ölçülmedi" DEĞİLDİR → false. Elle yüklenen: false.
 */
export function isUnknown(cert) {
  if (!cert || isManualRow(cert)) return false
  const m = mapOf(cert)
  if (!m) return false
  return TLS_VERSIONS.every((v) => versionState(m, v) === UNKNOWN)
}

/** Profil okuması hata verdiği için sürümleri okunamayan ağ satırı (sunucu `tls_versions_unreadable`). */
export function isUnreadable(cert) {
  return !!cert && !isManualRow(cert) && !mapOf(cert) && cert.tls_versions_unreadable === true
}

export function legacyOn(cert) {
  if (!cert || isManualRow(cert)) return false
  const m = mapOf(cert)
  return versionState(m, '1.0') === ON || versionState(m, '1.1') === ON
}

export function noTls13(cert) {
  return !!cert && !isManualRow(cert) && versionState(mapOf(cert), '1.3') === OFF
}

/** Yalnız TLS 1.3: 1.0, 1.1 ve 1.2 KAPALI (ölçülmüş), 1.3 açık. Bilinmeyen eski sürüm "yalnız 1.3" sayılmaz. */
export function tls13Only(cert) {
  if (!cert || isManualRow(cert)) return false
  const m = mapOf(cert)
  return versionState(m, '1.0') === OFF && versionState(m, '1.1') === OFF && versionState(m, '1.2') === OFF
    && versionState(m, '1.3') === ON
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

/** Sıralama anahtarı (artan = sorunlu önce): eski açık 0, 1.3 kapalı 1, ölçülmüş 2, bilinmiyor / alan yok 3, elle 4. */
export function tlsVersionsRank(cert) {
  if (!cert || isManualRow(cert)) return 4
  if (!mapOf(cert)) return 3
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
 * engeli ve hiçbir sürüm bilinmiyor — tek nötr segment), `unreadable` (profil okunamadı — tek nötr segment),
 * `measured` (dört segment; kısmi ölçümde bazıları bilinmiyor). `conflicts`: profil ile son bağlantının çeliştiği
 * sürümler (her sürümde `conflict` bayrağı da var).
 */
export function tlsVersionsOfRow(cert) {
  if (!cert || isManualRow(cert)) return null
  const m = mapOf(cert)
  const negotiated = normalizeVersion(cert.tls_negotiated)
  if (!m) {
    if (!isUnreadable(cert)) return null
    return {
      mode: 'unreadable', status: null, negotiated, conflicts: [], legacyOn: false,
      versions: TLS_VERSIONS.map((v) => ({ version: v, state: UNKNOWN, legacy: LEGACY_VERSIONS.includes(v), negotiated: v === negotiated, conflict: false, tone: 'unknown' })),
      ocsp: UNKNOWN, weak: UNKNOWN, weakSuite: null, preferred: null, probedAt: null, via: null,
    }
  }
  const status = typeof m.status === 'string' && m.status ? m.status.toUpperCase() : STATUS_PENDING
  const allUnknown = TLS_VERSIONS.every((v) => versionState(m, v) === UNKNOWN)
  const conflicts = conflictsOf(m)
  let mode = 'measured'
  if (status === STATUS_PENDING && allUnknown) mode = 'pending'
  else if (status === 'BLOCKED' && allUnknown && !conflicts.length) mode = 'blocked'
  else if (status === 'FAILED' && allUnknown && !conflicts.length) mode = 'failed'
  const versions = TLS_VERSIONS.map((v) => {
    const state = versionState(m, v)
    return {
      version: v, state, legacy: LEGACY_VERSIONS.includes(v), negotiated: v === negotiated,
      conflict: conflicts.includes(v), tone: segmentTone(v, state),
    }
  })
  const tri = (x) => (x === ON || x === OFF ? x : UNKNOWN)
  const str = (x) => (typeof x === 'string' && x.trim() ? x.trim() : null)
  return {
    mode,
    status,
    versions,
    negotiated,
    conflicts,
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
export const MODE_KEY = {
  pending: 'tlsv.mode.pending', failed: 'tlsv.mode.unmeasured', blocked: 'tlsv.mode.blocked', unreadable: 'tlsv.mode.unreadable',
}
/** Ölçülmemiş şerit kipinin açıklama anahtarı (açılır kutuda). */
export const MODE_HINT_KEY = {
  pending: 'tlsv.mode.pendingHint', failed: 'tlsv.mode.unmeasuredHint', blocked: 'tlsv.mode.blockedHint',
  unreadable: 'tlsv.mode.unreadableHint',
}

/** Sürüm durumunun sözcük anahtarı (ekran okuyucu + açıklama). */
export function stateKey(state) {
  return state === ON ? 'tlsv.state.on' : state === OFF ? 'tlsv.state.off' : 'tlsv.state.unknown'
}

/**
 * Sürüme dair öneri notu: profil ile son bağlantı çelişiyor → "yeniden ölçün"; eski açık → "eski — kapatın", 1.3 açık →
 * "önerilen", 1.3 kapalı → "açın".
 */
export function versionNoteKey(version, state, conflict = false) {
  if (conflict) return 'tlsv.note.conflict'
  if (LEGACY_VERSIONS.includes(version) && state === ON) return 'tlsv.note.legacyOn'
  if (version === '1.3' && state === ON) return 'tlsv.note.recommended'
  if (version === '1.3' && state === OFF) return 'tlsv.note.enable13'
  return null
}

/**
 * Açılır kutunun tek cümlelik özeti (ölçülmüş şerit): eski açık > profil ile son bağlantı çelişiyor > 1.3 kapalı >
 * bazı sürümler bilinmiyor > iyi. "İyi" yalnız eski sürümler kapalı, 1.3 açık ve hiçbir sürüm bilinmezken değilken
 * söylenir. Çelişki anahtarı `{0}` = çelişen sürümler (`summaryText`).
 */
export function summaryKey(view) {
  if (!view || view.mode !== 'measured') return null
  if (view.legacyOn) return 'tlsv.summary.legacy'
  if (view.conflicts?.length) return 'tlsv.summary.conflict'
  if (view.versions.some((x) => x.version === '1.3' && x.state === OFF)) return 'tlsv.summary.no13'
  if (view.versions.some((x) => x.state === UNKNOWN)) return 'tlsv.summary.partial'
  return 'tlsv.summary.good'
}

/** Özet cümlesinin metni (çelişki cümlesi sürüm listesini alır). */
export function summaryText(t, view) {
  const key = summaryKey(view)
  if (!key) return ''
  return key === 'tlsv.summary.conflict' ? t(key, versionList(view.conflicts)) : t(key)
}

/**
 * Açık sürümlerin aralık metni: ardışık sürümler "1.2–1.3", tek sürüm "1.3", kopuk olanlar "1.0, 1.2–1.3"; açık sürüm
 * yoksa "".
 */
export function onRangeText(versions) {
  const idx = (versions || [])
    .filter((x) => x.state === ON)
    .map((x) => TLS_VERSIONS.indexOf(x.version))
    .filter((i) => i >= 0)
    .sort((a, b) => a - b)
  const runs = []
  for (const i of idx) {
    const last = runs[runs.length - 1]
    if (last && i === last[1] + 1) last[1] = i
    else if (!last || i !== last[1]) runs.push([i, i])
  }
  return runs.map(([a, b]) => (a === b ? TLS_VERSIONS[a] : `${TLS_VERSIONS[a]}–${TLS_VERSIONS[b]}`)).join(', ')
}

/**
 * Kart rozetinin özeti (2026-12-24, kullanıcı: "kartta TLS şeridini küçültelim, TLS'e tıklayınca ayrıntı açılsın").
 *
 * <p>`text`: açık sürümlerin aralığı ("1.2–1.3"); hiç açık sürüm yok ama bazıları bilinmiyor → "?", hepsi kapalı →
 * "—"; ölçülmemiş / okunamayan kip → "?". `mark`: profil ile son bağlantı çelişiyor → "!", bazı sürümler bilinmiyor →
 * "?" (metin zaten "?" değilse). `tone`: eski sürüm açık ya da çelişki → `warn`; yalnız özet "iyi" iken (eski kapalı,
 * 1.3 açık, hiçbir sürüm bilinmez değil) → `good`; ölçülmemiş → `unknown`; geri kalanı (1.3 kapalı, kısmi ölçüm) →
 * `neutral`. Bilinmeyen ASLA `good` olmaz.
 */
export function badgeView(view) {
  if (!view) return null
  if (view.mode !== 'measured') return { text: '?', mark: null, tone: 'unknown' }
  const range = onRangeText(view.versions)
  const anyUnknown = view.versions.some((x) => x.state === UNKNOWN)
  const text = range || (anyUnknown ? '?' : '—')
  const mark = view.conflicts.length ? '!' : (anyUnknown && text !== '?' ? '?' : null)
  let tone = 'neutral'
  if (view.legacyOn || view.conflicts.length) tone = 'warn'
  else if (summaryKey(view) === 'tlsv.summary.good') tone = 'good'
  return { text, mark, tone }
}

/** "TLS 1.2" / "TLS 1.2, TLS 1.3" */
function versionList(list) {
  return (list || []).map((v) => `TLS ${v}`).join(', ')
}

/**
 * Şeridin erişilebilir adı: "TLS sürümleri, example.com: TLS 1.0 kapalı, … TLS 1.2 açık (son bağlantı) …". Bekleyen /
 * başarısız / okunamayan ölçümde durum cümlesi. Çelişen sürüm "bilinmiyor (profil ile son bağlantı çelişiyor)" okunur.
 */
export function stripAria(t, label, view) {
  if (!view) return ''
  if (view.mode !== 'measured') return t('tlsv.aria.mode', label, t(MODE_KEY[view.mode]))
  const parts = view.versions.map((x) => {
    const marks = [x.conflict ? t('tlsv.conflictShort') : null, x.negotiated ? t('tlsv.negotiatedShort') : null].filter(Boolean)
    return `TLS ${x.version} ${t(stateKey(x.state))}${marks.length ? ` (${marks.join(', ')})` : ''}`
  })
  return t('tlsv.aria.strip', label, parts.join(', '))
}

/** Süzgeç seçenekleri (facet `tls_versions` sayılı). Sunucu `filter_tls` ile aynı değerler. */
export function tlsFilterOptions(t, facets) {
  const n = (k) => (facets?.tls_versions?.[k] != null ? ` (${facets.tls_versions[k]})` : '')
  return TLS_FILTERS.map((k) => ({ value: k, label: `${t(`tlsv.filter.${k}`)}${n(k)}` }))
}

/**
 * Seçim CSV'si hücre metni (ÇEVRİLMİŞ — ham kod yazılmaz): "1.2, 1.3" (açık sürümler); hiçbir sürüm açık değil ama
 * ölçülmüş → "Açık sürüm yok"; hiçbiri bilinmiyor → "Sürümler bilinmiyor"; bazıları bilinmiyor / çelişiyor → ek not;
 * ölçülmemiş / okunamayan → durum metni ("Henüz ölçülmedi", "Okunamadı" …). Elle yüklenen / alan yok → "".
 */
export function onVersionsText(cert, t) {
  const view = tlsVersionsOfRow(cert)
  if (!view) return ''
  if (view.mode !== 'measured') return t(MODE_KEY[view.mode])
  const on = view.versions.filter((x) => x.state === ON).map((x) => x.version)
  const unknownCount = view.versions.filter((x) => x.state === UNKNOWN).length
  const base = !on.length && unknownCount === TLS_VERSIONS.length
    ? t('tlsv.csv.allUnknown')
    : (on.length ? on.join(', ') : t('tlsv.csv.noneOn'))
  if (view.conflicts.length) return `${base} — ${t('tlsv.csv.conflict', versionList(view.conflicts))}`
  if (unknownCount > 0 && unknownCount < TLS_VERSIONS.length) return `${base} — ${t('tlsv.csv.someUnknown')}`
  return base
}

/**
 * Pano kısayolu: eski TLS açık kart sayısı, ölçülmemiş ağ kartı sayısı, sürüm durumu bilinen kart sayısı ve profili
 * OKUNAMAYAN kart sayısı. Alanı HİÇ olmayan satır "ölçülmedi" sayılmaz — sunucu bir şey söylemedi; yalnız alanı gelen
 * ama hiçbir sürümü bilinmeyen satır `unknown`'a girer, okuma hatası (`tls_versions_unreadable`) `unreadable`'a.
 * `known` = en az bir sürümü bilinen satır. Çağıran, kartların süzüldüğü listeyi verir (sayı gösterilenle aynı olsun).
 */
export function legacyQuickState(rows) {
  let count = 0
  let unknown = 0
  let known = 0
  let unreadable = 0
  for (const c of Array.isArray(rows) ? rows : []) {
    if (!c || isManualRow(c)) continue
    if (!mapOf(c)) {
      if (isUnreadable(c)) unreadable++
      continue
    }
    if (legacyOn(c)) count++
    if (isUnknown(c)) unknown++
    else known++
  }
  return { count, unknown, known, unreadable }
}
