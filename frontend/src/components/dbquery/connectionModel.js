// Veritabanı Sorgu İzleme — kayıtlı bağlantı formunun ve sağlık panelinin SAF modeli (2026-10-31). Tel biçimi
// dbquery-api.md §2. Kesin kurallar: parola ASLA gösterilmez / doldurulmaz (API yalnız `password_set` döner); boş parola
// "değişmez" demektir; bilinmeyen sağlık durumu asla yeşil değildir.

export const DB_TYPES = ['POSTGRESQL', 'MSSQL', 'ORACLE', 'MYSQL']
export const DEFAULT_PORT = { POSTGRESQL: 5432, MSSQL: 1433, ORACLE: 1521, MYSQL: 3306 }
/** Oracle TCPS (TLS) varsayılan portu (2.B). */
export const ORACLE_TCPS_PORT = 2484
export const PG_SSL_MODES = ['disable', 'prefer', 'require', 'verify-full']
/** Şifresiz bağlantıya düşebilen / şifresiz kipler (2.B uyarısı). YENİ bağlantının varsayılanı `require`. */
export const PG_WEAK_SSL = Object.freeze(['disable', 'prefer'])
/**
 * V-B (2026-12-25): MySQL / MariaDB TLS kipleri (sunucu `DbJdbcUrls.MYSQL_SSL_MODES`, aynı sıra) — MariaDB Connector/J
 * `sslMode`. `verify-full` (varsayılan) zinciri VE ana bilgisayar adını doğrular; `verify-ca` yalnız zinciri; `trust`
 * şifreler ama sertifikayı doğrulamaz; `disable` şifresiz.
 */
export const MYSQL_SSL_MODES = Object.freeze(['disable', 'trust', 'verify-ca', 'verify-full'])
export const MYSQL_DEFAULT_SSL = 'verify-full'
/** MySQL'de şifresiz / doğrulamasız kipler (formda uyarı). */
export const MYSQL_WEAK_SSL = Object.freeze(['disable', 'trust'])
/** Türün TLS kipleri (TLS kipi seçimi yalnız PostgreSQL ve MySQL'de var; diğerleri boş). */
export function sslModesOf(dbType) {
  if (dbType === 'MYSQL') return MYSQL_SSL_MODES
  if (dbType === 'POSTGRESQL') return PG_SSL_MODES
  return []
}
/** Türün yeni bağlantı varsayılan TLS kipi (PostgreSQL `require`, MySQL `verify-full`). */
export function defaultSslOf(dbType) {
  return dbType === 'MYSQL' ? MYSQL_DEFAULT_SSL : 'require'
}
/** Bu kip bu türde zayıf mı (şifresiz ya da doğrulamasız — uyarı gösterilir). */
export function weakSsl(dbType, mode) {
  if (dbType === 'MYSQL') return MYSQL_WEAK_SSL.includes(mode)
  if (dbType === 'POSTGRESQL') return PG_WEAK_SSL.includes(mode)
  return false
}
/** MySQL veritabanı adı üst sınırı (sunucu `DbJdbcUrls.MYSQL_MAX_DB`). */
export const MYSQL_MAX_DB = 64
const MYSQL_DB_NAME = /^[A-Za-z0-9_$-]{1,64}$/
/** Varsayılan veritabanı olamayan MySQL / MariaDB sistem şemaları (sunucu `DbJdbcUrls.MYSQL_SYSTEM_DATABASES`). */
export const MYSQL_SYSTEM_DATABASES = Object.freeze(['mysql', 'sys'])
export const ORACLE_MODES = ['SERVICE', 'SID']
export const HEALTH_STATES = ['ok', 'failing', 'untested', 'unused']
export const CONNECT_TIMEOUT = { min: 1000, max: 30000, def: 10000 }
/** V-A: PostgreSQL hedef sunucu türü (sunucu `DbConnectionHa.TARGET_SERVER_TYPES`, aynı sıra). Boş = sürücü varsayılanı (any). */
export const PG_TARGET_SERVER_TYPES = Object.freeze(['any', 'primary', 'preferSecondary', 'secondary'])
/** V-A: ek sunucu üst sınırı (sunucu `DbConnectionHa.MAX_EXTRA_HOSTS`) — PostgreSQL ve Oracle (servis adı kipi). */
export const MAX_EXTRA_HOSTS = 4
/** V-A: günlük çalıştırma sınırı üst değeri (sunucu `DbConnectionGuard.MAX_RUNS_PER_DAY`). */
export const MAX_RUNS_PER_DAY = 100000
/** V-A: parola süresi uyarı / tehlike eşiği (gün) — sunucunun bildirim eşikleri 14 / 3 / 1. */
export const PASSWORD_WARN_DAYS = 14
export const PASSWORD_DANGER_DAYS = 3
const DB_NAME = /^[A-Za-z0-9_.$#-]{1,128}$/

/** Sağlık durumu — sunucunun dört değerinden biri; başka her şey (yok, okunamadı) "unknown". */
export function healthState(profile) {
  const s = profile?.health?.state
  return HEALTH_STATES.includes(s) ? s : 'unknown'
}

/** Rozet tonu — yalnız sunucunun "ok" dediği yeşil; bilinmeyen nötr (asla yeşil değil). */
export const HEALTH_TONE = { ok: 'success', failing: 'danger', untested: 'warning', unused: 'muted', unknown: 'muted' }

/** "db.example.com:5432/orders" · MSSQL örneği "db\\SQL01:1433/orders" · Oracle SID "db:1521:ORCL" · MySQL veritabanısız "db:3306". */
export function serverLabel(p) {
  if (!p) return ''
  const host = p.host || '?'
  const inst = p.db_type === 'MSSQL' && p.mssql_instance ? `\\${p.mssql_instance}` : ''
  const port = p.port != null && p.port !== '' ? `:${p.port}` : ''
  const db = p.database_name ? p.database_name : ''
  if (p.db_type === 'ORACLE' && p.oracle_mode === 'SID') return `${host}${port}${db ? `:${db}` : ''}`
  return `${host}${inst}${port}${db ? `/${db}` : ''}`
}

/** Boş form — yeni bağlantı. */
export function emptyForm(teamId = null, dbType = 'POSTGRESQL') {
  return {
    id: null, team_id: teamId, name: '', db_type: dbType, host: '', port: String(DEFAULT_PORT[dbType]), database_name: '',
    oracle_mode: 'SERVICE', mssql_instance: '', username: '', password: '', password_set: false, password_clear: false,
    ssl_mode: defaultSslOf(dbType), mssql_encrypt: true, mssql_trust_server_certificate: false, oracle_tcps: false,
    connect_timeout_ms: String(CONNECT_TIMEOUT.def), description: '',
    extra_hosts: '', pg_target_server_type: '', mssql_read_only_intent: true, mssql_multi_subnet_failover: false,
    max_runs_per_day: '',
  }
}

/** Kayıtlı profil → düzenleme formu. Parola alanı BOŞ başlar (asla doldurulmaz). */
export function formFromProfile(p) {
  const f = emptyForm(p?.team_id ?? null, DB_TYPES.includes(p?.db_type) ? p.db_type : 'POSTGRESQL')
  return {
    ...f,
    id: p?.id ?? null,
    name: p?.name ?? '',
    host: p?.host ?? '',
    port: p?.port != null ? String(p.port) : f.port,
    database_name: p?.database_name ?? '',
    oracle_mode: ORACLE_MODES.includes(p?.oracle_mode) ? p.oracle_mode : 'SERVICE',
    mssql_instance: p?.mssql_instance ?? '',
    username: p?.username ?? '',
    password: '',
    password_set: p?.password_set === true,
    password_clear: false,
    ssl_mode: sslModesOf(f.db_type).includes(p?.ssl_mode) ? p.ssl_mode : f.ssl_mode,
    mssql_encrypt: p?.mssql_encrypt !== false,
    mssql_trust_server_certificate: p?.mssql_trust_server_certificate === true,
    oracle_tcps: p?.oracle_tcps === true,
    connect_timeout_ms: p?.connect_timeout_ms != null ? String(p.connect_timeout_ms) : f.connect_timeout_ms,
    description: p?.description ?? '',
    extra_hosts: typeof p?.extra_hosts === 'string' ? p.extra_hosts.split(',').map((h) => h.trim()).filter(Boolean).join(', ') : '',
    pg_target_server_type: PG_TARGET_SERVER_TYPES.includes(p?.pg_target_server_type) ? p.pg_target_server_type : '',
    mssql_read_only_intent: p?.mssql_read_only_intent !== false,
    mssql_multi_subnet_failover: p?.mssql_multi_subnet_failover === true,
    max_runs_per_day: p?.max_runs_per_day != null ? String(p.max_runs_per_day) : '',
  }
}

/** Sunucunun bağlantı adı üst sınırı (`DbConnectionProfileService.MAX_NAME`). */
export const CONNECTION_NAME_MAX = 120

/**
 * "Bu bağlantıdan yeni" (A2, 2026-11-05): kayıtlı profilin alanlarıyla YENİ bağlantı formu — kimlik yok, ad "… (kopya)"
 * (120 karaktere sığacak biçimde), parola BOŞ ve `password_set` false: kayıtlı parola asla kopyalanmaz / gönderilmez
 * (parolasız hesapta boş bırakılabilir). Takım kaynağınkidir (bağlantılar takım belgesi).
 */
export function copyFormFromProfile(p, suffix = ' (kopya)', writableTeamIds = null) {
  const f = formFromProfile(p)
  const base = String(f.name || '').trim()
  const room = Math.max(0, CONNECTION_NAME_MAX - suffix.length)
  // Kopyanın takımı YAZILABİLİR takımlardan biri (D2): kaynağın takımı yazılabilirse o, değilse ilk yazılabilir takım
  const ids = Array.isArray(writableTeamIds) ? writableTeamIds.map(Number).filter(Number.isFinite) : null
  const team = ids && ids.length && !ids.includes(Number(f.team_id)) ? ids[0] : f.team_id
  return { ...f, id: null, team_id: team, name: `${base.slice(0, room)}${suffix}`, password: '', password_set: false, password_clear: false }
}

/** Formun şu anki varsayılan portu (Oracle TCPS açıksa 2484). */
function defaultPortOf(form) {
  return form.db_type === 'ORACLE' && form.oracle_tcps ? ORACLE_TCPS_PORT : DEFAULT_PORT[form.db_type]
}

/**
 * DB türü değişimi: port, türün varsayılanıysa yeni türün varsayılanına geçer (elle yazılan port korunur). TLS kipi yeni
 * türde geçerli değilse (PostgreSQL `require` ↔ MySQL `verify-full`) yeni türün varsayılanına döner; iki türde de geçerli
 * kip (`disable`, `verify-full`) korunur.
 */
export function changeDbType(form, dbType) {
  if (form.db_type === dbType) return form
  const wasDefault = !form.port || form.port === String(defaultPortOf(form))
  const modes = sslModesOf(dbType)
  const ssl = modes.length && !modes.includes(form.ssl_mode) ? defaultSslOf(dbType) : form.ssl_mode
  const next = { ...form, db_type: dbType, ssl_mode: ssl }
  return { ...next, port: wasDefault ? String(defaultPortOf(next)) : form.port }
}

/**
 * SQL Server: örnek adı dolu ama port varsayılan 1433 mü (2026-11-05 hata avı O2) — sunucu sürücüye portu HER ZAMAN verir,
 * sürücü port verildiğinde örnek adıyla yönlendirmez; bu ayar büyük olasılıkla VARSAYILAN örneğe bağlanır (formda uyarı).
 */
export function instanceOnDefaultPort(form) {
  return form?.db_type === 'MSSQL' && String(form.mssql_instance ?? '').trim() !== ''
    && String(form.port ?? '').trim() === String(DEFAULT_PORT.MSSQL)
}

/** Oracle TCPS aç / kapat: port varsayılandaysa 1521 ↔ 2484 (elle yazılan port korunur). */
export function setOracleTcps(form, on) {
  if (!!form.oracle_tcps === !!on) return form
  const wasDefault = !form.port || form.port === String(defaultPortOf(form))
  const next = { ...form, oracle_tcps: !!on }
  return { ...next, port: wasDefault ? String(defaultPortOf(next)) : form.port }
}

// ── Hesap yetkisi denetimi (2.B — bağlantı testi yanıtı `privileges`) ──────────────────────────────────────────────

/** Sunucunun kalıcı bulgu kodları (`dbq.conn.priv.<KOD>`). */
export const PRIVILEGE_CODES = Object.freeze(['SUPERUSER', 'CAN_WRITE_TABLES', 'CAN_CREATE', 'DB_OWNER', 'DATA_WRITER', 'DDL_ADMIN',
  'CAN_EXECUTE', 'DBA_ROLE', 'ANY_PRIVILEGE', 'CHECK_FAILED', 'PUBLIC_SCHEMA_CREATE', 'FILE_ACCESS', 'ADMIN_PRIVILEGE', 'ROLE_GRANT'])
/** Yalnız BİLGİ olan yetki kodları (sunucu `INFO_CODES`): hesabı "yazabilen" yapmaz, BLOCK'ta engellemez. */
export const INFO_PRIVILEGE_CODES = Object.freeze(['PUBLIC_SCHEMA_CREATE', 'ROLE_GRANT'])
export const isInfoPrivilege = (code) => INFO_PRIVILEGE_CODES.includes(code)

/**
 * Yetki özeti → durum: `read_only` (denetlendi, yazma / yönetici yetkisi yok — yalnız o yeşil), `writable` (bulgu var),
 * `unknown` (denetlenemedi — okunamadı ya da `read_only: null`; asla yeşil değil), `absent` (alan yok — eski sunucu / test
 * edilmedi: hiçbir şey gösterilmez).
 */
export function privilegeState(priv) {
  if (!priv || typeof priv !== 'object') return 'absent'
  if (priv.checked !== true) return 'unknown'
  if (priv.read_only === true) return 'read_only'
  if (priv.read_only === false) return 'writable'
  return 'unknown'
}

/** Yetki bulguları — `[{code, detail}]`; bilinmeyen kod genel metne düşer (ham kod yalnız ayrıntı satırında). */
export function privilegeFindings(priv) {
  return (Array.isArray(priv?.findings) ? priv.findings : []).filter((f) => f && typeof f.code === 'string')
}

/** Bulgu kodu → sözlük anahtarı (tanınmayan → `OTHER`). */
export function privilegeKey(code) {
  return PRIVILEGE_CODES.includes(code) ? `dbq.conn.priv.${code}` : 'dbq.conn.priv.OTHER'
}

// ── DBA'ya verilecek salt-okur hesap betiği (2.B — statik metin; sunucuya gitmez) ─────────────────────────────────────

/**
 * Türe göre "salt-okur hesap oluşturma" betiği. Yer tutucular dilde (`<parola>` / `<password>`); yorum satırları
 * çevrilir. Betik ÖRNEKTİR — DBA kurum politikasına göre uyarlar; SiteMonitor çalıştırmaz.
 */
export function readOnlyAccountScript(dbType, t) {
  const pw = t('dbq.conn.dba.ph.password'), db = t('dbq.conn.dba.ph.database'), obj = t('dbq.conn.dba.ph.object')
  const only = t('dbq.conn.dba.onlyTables')
  if (dbType === 'MSSQL') {
    return [
      `-- ${t('dbq.conn.dba.head', 'SQL Server')}`,
      `CREATE LOGIN sitemonitor_ro WITH PASSWORD = '${pw}', CHECK_POLICY = ON;`,
      `USE ${db};`,
      'CREATE USER sitemonitor_ro FOR LOGIN sitemonitor_ro;',
      `GRANT SELECT ON OBJECT::${obj} TO sitemonitor_ro;   -- ${only}`,
      'DENY INSERT, UPDATE, DELETE, ALTER, EXECUTE TO sitemonitor_ro;',
      `-- ${t('dbq.conn.dba.mssqlNote')}`,
    ].join('\n')
  }
  if (dbType === 'MYSQL') {
    return [
      `-- ${t('dbq.conn.dba.head', 'MySQL / MariaDB')}`,
      `CREATE USER 'sitemonitor_ro'@'%' IDENTIFIED BY '${pw}' REQUIRE SSL WITH MAX_USER_CONNECTIONS 4;`,
      `GRANT SELECT ON ${db}.${t('dbq.conn.dba.ph.table')} TO 'sitemonitor_ro'@'%';   -- ${only}`,
      `-- ${t('dbq.conn.dba.mysqlNote')}`,
    ].join('\n')
  }
  if (dbType === 'ORACLE') {
    return [
      `-- ${t('dbq.conn.dba.head', 'Oracle')}`,
      'CREATE PROFILE sitemonitor_prof LIMIT SESSIONS_PER_USER 2 CPU_PER_CALL 6000 LOGICAL_READS_PER_CALL 1000000;',
      `CREATE USER sitemonitor_ro IDENTIFIED BY "${pw}" PROFILE sitemonitor_prof;`,
      'GRANT CREATE SESSION TO sitemonitor_ro;',
      `GRANT SELECT ON ${obj} TO sitemonitor_ro;   -- ${only}`,
      `-- ${t('dbq.conn.dba.oracleNote')}`,
    ].join('\n')
  }
  return [
    `-- ${t('dbq.conn.dba.head', 'PostgreSQL')}`,
    `CREATE ROLE sitemonitor_ro LOGIN PASSWORD '${pw}' CONNECTION LIMIT 4;`,
    'ALTER ROLE sitemonitor_ro SET default_transaction_read_only = on;',
    "ALTER ROLE sitemonitor_ro SET statement_timeout = '60s';",
    `GRANT CONNECT ON DATABASE ${db} TO sitemonitor_ro;`,
    `GRANT USAGE ON SCHEMA ${t('dbq.conn.dba.ph.schema')} TO sitemonitor_ro;`,
    `GRANT SELECT ON ${obj} TO sitemonitor_ro;   -- ${only}`,
    `-- ${t('dbq.conn.dba.pgPublicNote')}`,
    '-- REVOKE CREATE ON SCHEMA public FROM PUBLIC;',
  ].join('\n')
}

const intOrNull = (v) => (v === '' || v == null ? null : (/^\d+$/.test(String(v).trim()) ? Number(String(v).trim()) : NaN))

/**
 * Form → API gövdesi. Türe ait olmayan alanlar gönderilmez; parola yalnız yazıldıysa; `password_clear` yalnız işaretliyse.
 * `withId` (kaydetmeden deneme, düzenleme): kayıtlı parolayla denensin diye kimlik eklenir.
 */
export function payloadFromForm(form, { withId = false } = {}) {
  const t = form.db_type
  const body = {
    team_id: form.team_id, name: String(form.name || '').trim(), db_type: t, host: String(form.host || '').trim(),
    port: intOrNull(form.port), database_name: String(form.database_name || '').trim(), username: String(form.username || '').trim(),
    connect_timeout_ms: intOrNull(form.connect_timeout_ms), description: String(form.description || '').trim(),
    max_runs_per_day: intOrNull(form.max_runs_per_day),
  }
  if (t === 'ORACLE') { body.oracle_mode = form.oracle_mode; body.oracle_tcps = !!form.oracle_tcps }
  if (t === 'MSSQL') {
    body.mssql_instance = String(form.mssql_instance || '').trim()
    body.mssql_encrypt = !!form.mssql_encrypt
    body.mssql_trust_server_certificate = !!form.mssql_trust_server_certificate
    body.mssql_read_only_intent = form.mssql_read_only_intent !== false
    body.mssql_multi_subnet_failover = !!form.mssql_multi_subnet_failover
  }
  if (t === 'MYSQL') body.ssl_mode = form.ssl_mode
  if (t === 'POSTGRESQL') {
    body.ssl_mode = form.ssl_mode
    body.pg_target_server_type = PG_TARGET_SERVER_TYPES.includes(form.pg_target_server_type) ? form.pg_target_server_type : null
  }
  if (t === 'POSTGRESQL' || t === 'ORACLE') body.extra_hosts = normalizeExtraHosts(form.extra_hosts)
  if (form.password) body.password = form.password
  if (form.password_clear && !form.password) body.password_clear = true
  if (withId && form.id != null) body.id = form.id
  return body
}

/**
 * Bağlantının HEDEFİNİ (ve güvenlik ayarını) belirleyen alanlar — sunucunun `targetChanges` listesiyle aynı küme. Düzenlemede
 * biri değişince hepsi birlikte gönderilir (sunucu birleşik kaydı bütün olarak doğrular; tür değişimi türe ait alanları
 * temizler) ve kayıtlı parola yeni hedefe gitmez kuralı (`password`) sunucuda tetiklenir.
 */
export const TARGET_KEYS = Object.freeze(['db_type', 'host', 'port', 'database_name', 'oracle_mode', 'mssql_instance', 'username',
  'ssl_mode', 'mssql_encrypt', 'mssql_trust_server_certificate', 'oracle_tcps',
  'extra_hosts', 'pg_target_server_type', 'mssql_read_only_intent', 'mssql_multi_subnet_failover'])

/**
 * Düzenleme gövdesi (DÜŞÜK 7, "yalnız değişen alanlar"): yüklenen hâlden DEĞİŞEN alanlar; hedef alanlarından biri
 * değiştiyse türün TÜM hedef alanları; parola yalnız yazıldıysa, `password_clear` yalnız işaretliyse. Aynı bağlantıyı açık
 * tutan iki kişiden ikincisinin kaydı, birincinin değiştirdiği başka alanları sessizce eski değere döndürmez. Değişiklik yoksa
 * `{}` (çağıran istek atmaz).
 */
export function changedConnectionPayload(form, baseline) {
  const next = payloadFromForm(form)
  const base = payloadFromForm(baseline || {})
  const same = (k) => JSON.stringify(next[k]) === JSON.stringify(base[k])
  const out = {}
  for (const k of Object.keys(next)) {
    if (k === 'password' || k === 'password_clear') continue
    if (!same(k)) out[k] = next[k]
  }
  if (TARGET_KEYS.some((k) => k in out || (k in base && !(k in next)))) {
    for (const k of TARGET_KEYS) if (k in next) out[k] = next[k]
  }
  if (next.password) out.password = next.password
  if (next.password_clear) out.password_clear = true
  return out
}

/**
 * İstemci doğrulaması → `{ alan: kod }` (`dbq.conn.v.<kod>`). Sunucu asıl doğrulayıcıdır (SSRF, ad tekilliği…).
 * Parola ZORUNLU DEĞİL (O1): sunucu parolasız bağlantıyı destekler — yeni bağlantıda boş = parolasız, düzenlemede boş =
 * kayıtlı parola değişmez, "Kayıtlı parolayı kaldır" = parolasız. Hedef değişince yeni parolayı sunucu ister (alan hatası).
 */
export function validateConnection(form) {
  const out = {}
  if (!String(form.name || '').trim()) out.name = 'name_required'
  if (!DB_TYPES.includes(form.db_type)) out.db_type = 'db_type'
  if (!String(form.host || '').trim()) out.host = 'host_required'
  else if (/[\s/\\?#@]/.test(String(form.host).trim())) out.host = 'host_invalid'
  const port = intOrNull(form.port)
  if (port == null) out.port = 'port_required'
  else if (!Number.isInteger(port) || port < 1 || port > 65535) out.port = 'port_range'
  const db = String(form.database_name || '').trim()
  // MySQL / MariaDB'de veritabanı adı isteğe bağlı (sorgu `şema.tablo` yazabilir); yazılırsa sunucu kuralı
  if (form.db_type === 'MYSQL') {
    if (db && !MYSQL_DB_NAME.test(db)) out.database_name = 'database_invalid_mysql'
    else if (db && MYSQL_SYSTEM_DATABASES.includes(db.toLowerCase())) out.database_name = 'database_system'
  }
  else if (!db) out.database_name = form.db_type === 'ORACLE' ? 'service_required' : 'database_required'
  else if (!DB_NAME.test(db)) out.database_name = 'database_invalid'
  if (form.db_type === 'MSSQL' && form.mssql_instance && !/^[A-Za-z0-9_$#-]{1,64}$/.test(String(form.mssql_instance).trim())) {
    out.mssql_instance = 'instance_invalid'
  }
  if (!String(form.username || '').trim()) out.username = 'username_required'
  const ct = intOrNull(form.connect_timeout_ms)
  if (ct == null) out.connect_timeout_ms = 'timeout_required'
  else if (!Number.isInteger(ct) || ct < CONNECT_TIMEOUT.min || ct > CONNECT_TIMEOUT.max) out.connect_timeout_ms = 'timeout_range'
  if (form.db_type === 'POSTGRESQL' || form.db_type === 'ORACLE') {
    const e = extraHostsProblem(form.extra_hosts)
    if (e) out.extra_hosts = e
    else if (form.db_type === 'ORACLE' && String(form.extra_hosts || '').trim()) {
      if (form.oracle_tcps) out.extra_hosts = 'extra_hosts_tcps'
      else if (form.oracle_mode === 'SID') out.extra_hosts = 'extra_hosts_sid'
    }
  }
  const lim = intOrNull(form.max_runs_per_day)
  if (lim != null && (!Number.isInteger(lim) || lim < 1 || lim > MAX_RUNS_PER_DAY)) out.max_runs_per_day = 'runs_range'
  return out
}

// ── V-A: ek sunucular (okuma kopyası / yük devretme) ─────────────────────────────────────────────────────────────

/** Virgül / satır sonu / noktalı virgülle ayrılmış listeyi sunucunun biçimine çevirir (boş = null). */
export function normalizeExtraHosts(raw) {
  const parts = String(raw ?? '').slice(0, 4000).split(/[,;\n\r]+/).map((p) => p.trim()).filter(Boolean)
  return parts.length ? parts.join(',') : null
}

const HOST_PART = /^(?:[A-Za-z0-9._-]{1,253}|\[[0-9A-Fa-f:.]{2,45}\])$/

/** İstemci ön denetimi (`dbq.conn.v.<kod>`); asıl doğrulayıcı sunucudur (SSRF, tekrar, port). */
export function extraHostsProblem(raw) {
  const csv = normalizeExtraHosts(raw)
  if (!csv) return null
  const parts = csv.split(',')
  if (parts.length > MAX_EXTRA_HOSTS) return 'extra_hosts_many'
  for (const p of parts) {
    let host = p, port = null
    if (p.startsWith('[')) {
      const close = p.indexOf(']')
      if (close < 2) return 'extra_hosts_invalid'
      host = p.slice(0, close + 1)
      const rest = p.slice(close + 1)
      if (rest) { if (!rest.startsWith(':')) return 'extra_hosts_invalid'; port = rest.slice(1) }
    } else {
      const c = p.indexOf(':')
      if (c >= 0 && p.indexOf(':', c + 1) >= 0) return 'extra_hosts_invalid'
      if (c >= 0) { host = p.slice(0, c); port = p.slice(c + 1) }
    }
    if (!HOST_PART.test(host)) return 'extra_hosts_invalid'
    if (port != null && (!/^\d{1,5}$/.test(port) || Number(port) < 1 || Number(port) > 65535)) return 'extra_hosts_invalid'
  }
  return null
}

// ── V-A: kimlik doğrulama devresi, parola süresi, bugünkü çalıştırma (sağlık `auth_breaker`, `password_expiry`, `runs`) ──

/** Devre: `open` (ad, ret sayısı), `closed` (sayaç > 0 ise `counting`), `absent` (alan yok — eski sunucu: hiçbir şey çizilmez). */
export function breakerView(profile) {
  const b = profile?.health?.auth_breaker
  if (!b || typeof b !== 'object') return { state: 'absent' }
  const count = Number.isFinite(Number(b.fail_count)) ? Number(b.fail_count) : 0
  if (b.open === true) return { state: 'open', count, openAt: b.open_at || null, probeAt: b.probe_at || null }
  return { state: count > 0 ? 'counting' : 'closed', count }
}

/**
 * Parola süresi → `{state, tone, days}`: `never` (süresiz — açıkça söylenir, nötr), `expired` (geçmiş — tehlike), `expires`
 * (≤ 3 gün tehlike, ≤ 14 gün uyarı, sonrası nötr), `unknown` (okunamadı / hiç okunmadı — nötr, asla yeşil değil), `absent`.
 */
export function passwordExpiryView(profile) {
  const e = profile?.health?.password_expiry
  if (!e || typeof e !== 'object') return { state: 'absent' }
  if (e.state === 'NEVER') return { state: 'never', tone: 'muted', checkedAt: e.checked_at || null }
  const days = Number(e.days_left)
  if (e.state !== 'EXPIRES' || e.days_left == null || !Number.isFinite(days)) return { state: 'unknown', tone: 'muted', checkedAt: e.checked_at || null }
  const tone = days <= PASSWORD_DANGER_DAYS ? 'danger' : days <= PASSWORD_WARN_DAYS ? 'warning' : 'muted'
  return { state: days < 0 ? 'expired' : 'expires', tone, days, expiresAt: e.expires_at || null, checkedAt: e.checked_at || null }
}

/** Bugünkü çalıştırma: `{limit, today, reached}`; sınır yoksa `limit` null ve `today` bilinmeyebilir (null — asla 0 sayılmaz). */
export function runsTodayView(profile) {
  const r = profile?.health?.runs
  if (!r || typeof r !== 'object') return { state: 'absent' }
  const limit = Number.isInteger(r.limit) ? r.limit : null
  const today = Number.isInteger(r.today) ? r.today : null
  // Sınır yokken sayaç yazılmaz — kalan değer bayattır, gösterilmez (inceleme 2026-12-24)
  if (limit == null) return { state: 'unlimited', today: null }
  return { state: r.reached === true || (today != null && today >= limit) ? 'reached' : 'counting', limit, today }
}

/** Sunucu yanıtındaki alan hataları → `{ alan: ileti }` (VALIDATION_FAILED `fields` / `field` + `error`). */
export function serverFieldErrors(res) {
  if (!res || res.success !== false) return {}
  const out = {}
  if (res.fields && typeof res.fields === 'object') {
    for (const [k, v] of Object.entries(res.fields)) if (v) out[k] = String(v)
  }
  if (res.field && !out[res.field]) out[res.field] = res.error || res.message || ''
  return out
}
