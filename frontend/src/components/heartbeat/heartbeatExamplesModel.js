/**
 * Nabız İzleme — sinyal gönderme örnekleri ve kullanım kılavuzunun SAF verisi (2026-12-25, kullanıcı isteği: "nasıl post
 * istek gönderilecek, nasıl çağrılacak — eksik"; "farklı dillerde daha iyi örnekler").
 *
 * Her örnek AYNI kuralları uyar (kapı `heartbeatExamples.test.js` her varyantı tek tek denetler):
 *  - anahtar YALNIZ `X-Heartbeat-Key` başlığında (asla URL'de — sunucu 400 `HEARTBEAT_KEY_IN_URL` der);
 *  - bağlantı + toplam zaman aşımı (≤ 10–15 sn), en çok 2–3 yeniden deneme, kısa bekleme;
 *  - sinyal gönderilemezse ASIL iş durmaz / düşmez (`|| true`, try / catch, `continue-on-error` …);
 *  - zamanlayıcı / CI örneklerinde anahtar ortam değişkeninden / gizli bilgiden okunur — açık anahtar verilse BİLE
 *    crontab'a, hatta, pipeline dosyasına YAZILMAZ ({@link EXAMPLES} `keyless`).
 * Açık anahtar (`key`) yalnız kullanıcı "örneklerde anahtarımı göster" dediğinde verilir ve yalnız başlık satırına girer.
 */

/** Örneklerdeki ortam değişkeni ve başlık adı (sunucu `HeartbeatPingController.HEADER_*`). */
export const KEY_ENV = 'SM_HEARTBEAT_KEY'
export const KEY_HEADER = 'X-Heartbeat-Key'
export const RUN_ID_HEADER = 'X-Heartbeat-Run-Id'
export const EXIT_CODE_HEADER = 'X-Heartbeat-Exit-Code'
/** İzleme seçilmeden açılan kılavuzun yer tutucu adresi. */
export const PLACEHOLDER_URL = 'https://<sitemonitor>/api/public/heartbeat/<id>'
/** Gövde tavanı (sunucu `HeartbeatPingController.BODY_MAX` = 8 KB). */
export const BODY_MAX_KB = 8
/** Çalışma kimliği kuralı (sunucu `HeartbeatIngestService.RUN_ID_MAX` + `validRunId`). */
export const RUN_ID_MAX = 64

/** Örnek grupları — sıra ekrandaki sıra. */
export const EXAMPLE_GROUPS = Object.freeze([
  { id: 'shell', examples: ['bash', 'wget', 'wrapper'] },
  { id: 'windows', examples: ['powershell', 'pwsh7', 'cmd', 'taskScheduler'] },
  { id: 'languages', examples: ['python', 'pythonRequests', 'node', 'java', 'csharp', 'go', 'php', 'ruby'] },
  { id: 'schedulers', examples: ['cron', 'systemd', 'kubernetes', 'jenkins', 'gitlab', 'github', 'ansible', 'docker'] },
])
/** Tüm örnek kimlikleri (grup sırasıyla). */
export const EXAMPLE_IDS = Object.freeze(EXAMPLE_GROUPS.flatMap((g) => g.examples))
/** Anahtar verilse bile örneğe GÖMÜLMEYEN örnekler (zamanlayıcı / CI dosyaları — anahtar gizli bilgiden okunur). */
export const KEYLESS_EXAMPLES = Object.freeze(['taskScheduler', 'cron', 'systemd', 'kubernetes', 'jenkins', 'gitlab', 'github', 'ansible', 'docker'])
/** Varsayılan seçili örnek. */
export const DEFAULT_EXAMPLE = 'bash'

/** Örneğin grubu (bilinmeyen → null). */
export function groupOfExample(id) {
  return EXAMPLE_GROUPS.find((g) => g.examples.includes(id))?.id ?? null
}

/** Geçerli örnek kimliği ya da varsayılan. */
export function normalizeExampleId(id) {
  return typeof id === 'string' && EXAMPLE_IDS.includes(id) ? id : DEFAULT_EXAMPLE
}

// ── Kılavuz verisi ─────────────────────────────────────────────────────────────────────────────────────

/** Üç sinyal (sunucu `HeartbeatPingController`: sonek yok / `/success` = başarı, `/start`, `/fail`). */
export const SIGNAL_METHODS = Object.freeze([
  { id: 'start', suffix: '/start' },
  { id: 'success', suffix: '' },
  { id: 'fail', suffix: '/fail' },
])

/** İsteğe bağlı bilgiler: başlık ↔ JSON gövde alanı (sunucu `HeartbeatIngestService.parseBody`). */
export const OPTIONAL_FIELDS = Object.freeze([
  { id: 'runId', header: RUN_ID_HEADER, json: 'run_id' },
  { id: 'exitCode', header: EXIT_CODE_HEADER, json: 'exit_code' },
  { id: 'message', header: null, json: 'message' },
])

/** Başarılı yanıtın alanları (sunucu `HeartbeatIngestService.Accepted.body`). */
export const RESPONSE_FIELDS = Object.freeze(['success', 'signal', 'duplicate', 'paused', 'received_at', 'next_expected_at', 'deadline_at'])
/**
 * Yalnız koşulla eklenen yanıt alanları (H1 D2: `reason` = `SHORT_RUN`; `evaluated_as` = sunucunun değerlendirmesi gönderilen
 * sinyalden farklıysa, örn. çok kısa biten başarı → FAIL); kapı Java'daki koşullu `m.put` ile karşılaştırır.
 */
export const RESPONSE_OPTIONAL_FIELDS = Object.freeze(['reason', 'evaluated_as'])
/** İsteğe bağlı yanıt alanının açıklama anahtarı (alan başına; bilinmeyen alan genel metni alır). */
export const RESPONSE_OPTIONAL_TEXT = Object.freeze({
  reason: 'hbm.guide.resp.optionalField',
  evaluated_as: 'hbm.guide.resp.optionalEvaluatedAs',
})
export const optionalFieldText = (f) => RESPONSE_OPTIONAL_TEXT[f] || 'hbm.guide.resp.optionalField'

/**
 * Yanıt tablosu — sunucunun gerçekten döndürdüğü durum + kod çiftleri (kapı `heartbeatExamples.test.js` Java
 * kaynağıyla karşılaştırır). `code: null` = başarılı yanıt. i18n `hbm.guide.resp.<code|OK>`.
 */
export const GUIDE_RESPONSES = Object.freeze([
  { status: 200, code: null },
  { status: 400, code: 'HEARTBEAT_KEY_IN_URL' },
  { status: 400, code: 'VALIDATION_FAILED' },
  { status: 401, code: 'HEARTBEAT_KEY_MISSING' },
  { status: 401, code: 'HEARTBEAT_UNAUTHORIZED' },
  { status: 403, code: 'HEARTBEAT_SOURCE_DENIED' },
  { status: 404, code: 'HEARTBEAT_UNKNOWN_SIGNAL' },
  { status: 405, code: 'METHOD_NOT_ALLOWED' },
  { status: 413, code: 'PAYLOAD_TOO_LARGE' },
  { status: 429, code: 'RATE_LIMITED' },
  { status: 503, code: 'HEARTBEAT_DISABLED' },
  { status: 503, code: 'LOCK_CONFLICT' },
  { status: 503, code: 'DB_UNAVAILABLE' },
])

/** Yanıt satırının i18n anahtarı. */
export function guideResponseKey(row) {
  return `hbm.guide.resp.${row?.code || 'OK'}`
}

// ── Kişisel tercih: son seçilen örnek ──────────────────────────────────────────────────────────────────

/**
 * Tarayıcı başına son seçilen örnek — kişisel depolama ailesi `sm.notify.` altında (çıkışta silinir; sunucu
 * tercihlerine aynalanmaz). Kullanıcıya göre ayrılır (`personalKey`).
 */
export const EXAMPLE_PREF_BASE = 'sm.notify.hbExample'

// ── Örnekler ───────────────────────────────────────────────────────────────────────────────────────────

const BASH_KEY = '${SM_HEARTBEAT_KEY}'
const CURL = 'curl -fsS -m 10 --connect-timeout 5 --retry 2 --retry-delay 2 -X POST'

function ctxOf(pingUrl, key, lang) {
  const url = typeof pingUrl === 'string' && pingUrl.trim() ? pingUrl.trim() : PLACEHOLDER_URL
  const k = typeof key === 'string' && key ? key : null
  const en = lang === 'en'
  return { url, k, c: (tr, e) => (en ? e : tr) }
}

const BUILDERS = {
  bash: ({ url, k, c }) => [
    `# ${c('En basit: işin sonunda tek satır (başarı)', 'Simplest: one line at the end of the job (success)')}`,
    `${CURL} -H "${KEY_HEADER}: ${k || BASH_KEY}" "${url}" || true`,
  ].join('\n'),

  wget: ({ url, k, c }) => [
    `# ${c('BusyBox / curl olmayan imajlar: --post-data POST yapar, -T zaman aşımı', 'BusyBox / images without curl: --post-data makes it a POST, -T is the timeout')}`,
    'for i in 1 2 3; do',
    `  wget -q -O /dev/null -T 10 --header "${KEY_HEADER}: ${k || BASH_KEY}" --post-data '' "${url}" && break`,
    '  sleep 2',
    'done || true',
  ].join('\n'),

  wrapper: ({ url, k, c }) => [
    '#!/usr/bin/env bash',
    `# ${c('Kullanım: run-with-heartbeat.sh <komut ...> — başlangıç, sonra çıkış koduna göre başarı / hata', 'Usage: run-with-heartbeat.sh <command ...> — start, then success / fail by exit code')}`,
    'set -o pipefail',
    `URL="${url}"`,
    'RUN="$(date +%Y%m%d%H%M%S)-$$"',
    'LOG="$(mktemp)"',
    `hb() { ${CURL} -H "${KEY_HEADER}: ${k || BASH_KEY}" -H "${RUN_ID_HEADER}: $RUN" "$@" >/dev/null 2>&1 || true; }`,
    'finish() {',
    '  rc=$?',
    '  if [ "$rc" -eq 0 ]; then',
    '    hb "$URL"',
    '  else',
    `    # ${c('son 400 bayt günlük hata iletisi olarak gider', 'the last 400 bytes of the log go as the failure message')}`,
    `    tail -c 400 "$LOG" | hb -H "${EXIT_CODE_HEADER}: $rc" -H 'Content-Type: text/plain' --data-binary @- "$URL/fail"`,
    '  fi',
    '  rm -f "$LOG"',
    '  exit "$rc"',
    '}',
    'trap finish EXIT',
    'hb "$URL/start"',
    '"$@" 2>&1 | tee "$LOG"',
  ].join('\n'),

  powershell: ({ url, k, c }) => [
    `# ${c('Windows PowerShell 5.1 — başlangıç, sonra başarı ya da hata', 'Windows PowerShell 5.1 — start, then success or fail')}`,
    '[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12',
    `$url = '${url}'`,
    `$h = @{ '${KEY_HEADER}' = ${k ? `'${k}'` : '$env:SM_HEARTBEAT_KEY'}; '${RUN_ID_HEADER}' = (Get-Date -Format 'yyyyMMddHHmmss') }`,
    'function Send-Heartbeat($suffix, $message) {',
    '  for ($i = 0; $i -lt 3; $i++) {',
    '    try {',
    "      Invoke-RestMethod -Method Post -Uri ($url + $suffix) -Headers $h -Body $message -ContentType 'text/plain; charset=utf-8' -TimeoutSec 10 | Out-Null",
    '      return',
    '    } catch { Start-Sleep -Seconds 2 }',
    '  }',
    '}',
    "Send-Heartbeat '/start' $null",
    'try {',
    '  & C:\\jobs\\backup.ps1',
    "  if ($LASTEXITCODE) { throw \"exit $LASTEXITCODE\" }",
    "  Send-Heartbeat '' $null",
    '} catch {',
    `  # ${c('hata iletisi gövdede gider (en çok 8 KB)', 'the failure message goes in the body (8 KB at most)')}`,
    "  Send-Heartbeat '/fail' $_.Exception.Message",
    '}',
  ].join('\n'),

  pwsh7: ({ url, k, c }) => [
    `# ${c('PowerShell 7+ — yerleşik yeniden deneme, çıkış kodu başlıkta (0 değilse hata sayılır)', 'PowerShell 7+ — built-in retry, exit code in a header (non-zero counts as a failure)')}`,
    `$url = '${url}'`,
    `$h = @{ '${KEY_HEADER}' = ${k ? `'${k}'` : '$env:SM_HEARTBEAT_KEY'}; '${RUN_ID_HEADER}' = "ps-$PID" }`,
    "$hb = @{ Method = 'Post'; Headers = $h; TimeoutSec = 10; MaximumRetryCount = 2; RetryIntervalSec = 2 }",
    'try { Invoke-RestMethod @hb -Uri "$url/start" | Out-Null } catch { }',
    '$msg = $null',
    'try {',
    '  & /opt/jobs/backup.ps1',
    '  $rc = $LASTEXITCODE ?? 0',
    '} catch {',
    `  # ${c('iş hata fırlattı: hata olarak, iletisiyle gönderilir', 'the job threw: sent as a failure, with its message')}`,
    '  $rc = 1; $msg = "$($_.Exception.Message)"',
    '}',
    `$h['${EXIT_CODE_HEADER}'] = "$rc"`,
    "$suffix = if ($rc -eq 0) { '' } else { '/fail' }",
    "if ($msg) { $hb.Body = $msg.Substring(0, [Math]::Min(2000, $msg.Length)); $hb.ContentType = 'text/plain; charset=utf-8' }",
    'try { Invoke-RestMethod @hb -Uri ($url + $suffix) | Out-Null } catch { }',
    'exit $rc',
  ].join('\n'),

  cmd: ({ url, k, c }) => [
    '@echo off',
    `REM ${c('CMD / .bat — Windows 10+ ile gelen curl.exe kullanılır', 'CMD / .bat — uses curl.exe that ships with Windows 10+')}`,
    `set "URL=${url}"`,
    k ? `set "K=${k}"` : `set "K=%${KEY_ENV}%"`,
    `curl.exe -fsS -m 10 --retry 2 -X POST -H "${KEY_HEADER}: %K%" "%URL%/start" >nul 2>&1`,
    'call C:\\jobs\\backup.cmd',
    'set "RC=%ERRORLEVEL%"',
    `REM ${c('çıkış kodu 0 değilse sunucu bunu hata (FAIL) sayar', 'a non-zero exit code is counted as a failure (FAIL) by the server')}`,
    `curl.exe -fsS -m 10 --retry 2 -X POST -H "${KEY_HEADER}: %K%" -H "${EXIT_CODE_HEADER}: %RC%" "%URL%" >nul 2>&1`,
    'exit /b %RC%',
  ].join('\n'),

  taskScheduler: ({ url, c }) => [
    `# C:\\jobs\\run-with-heartbeat.ps1 — ${c('anahtar yalnız SYSTEM ve yöneticilerin okuyabildiği bir dosyada', 'the key lives in a file only SYSTEM and administrators can read')}`,
    "# icacls C:\\ProgramData\\SiteMonitor\\hb.key /inheritance:r /grant SYSTEM:R /grant Administrators:R",
    `# ${c('powershell.exe = Windows PowerShell 5.1: TLS 1.2 açıkça açılır', 'powershell.exe = Windows PowerShell 5.1: TLS 1.2 is turned on explicitly')}`,
    '[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12',
    `$url = '${url}'`,
    "$key = try { (Get-Content C:\\ProgramData\\SiteMonitor\\hb.key -Raw -ErrorAction Stop).Trim() } catch { '' }",
    `$h = @{ '${KEY_HEADER}' = $key }`,
    "try { Invoke-RestMethod -Method Post -Uri \"$url/start\" -Headers $h -TimeoutSec 10 | Out-Null } catch { }",
    '$msg = $null',
    'try {',
    '  & C:\\jobs\\backup.ps1',
    '  $rc = $LASTEXITCODE',
    '  if ($null -eq $rc) { $rc = 0 }',
    '} catch {',
    `  # ${c('iş hata fırlattı: hata olarak, iletisiyle gönderilir', 'the job threw: sent as a failure, with its message')}`,
    '  $rc = 1; $msg = "$($_.Exception.Message)"',
    '}',
    `$h['${EXIT_CODE_HEADER}'] = "$rc"`,
    "$suffix = if ($rc -eq 0) { '' } else { '/fail' }",
    "$p = @{ Method = 'Post'; Uri = $url + $suffix; Headers = $h; TimeoutSec = 10 }",
    "if ($msg) { $p.Body = $msg.Substring(0, [Math]::Min(2000, $msg.Length)); $p.ContentType = 'text/plain; charset=utf-8' }",
    'try { Invoke-RestMethod @p | Out-Null } catch { }',
    'exit $rc',
    '',
    `# ${c('Görev Zamanlayıcı (yönetici komut isteminde):', 'Task Scheduler (in an elevated prompt):')}`,
    '# schtasks /Create /TN "Backup" /SC DAILY /ST 02:00 /RU SYSTEM /TR "powershell.exe -NoProfile -ExecutionPolicy Bypass -File C:\\jobs\\run-with-heartbeat.ps1"',
  ].join('\n'),

  python: ({ url, k, c }) => [
    'import os, time, urllib.request',
    '',
    `URL = "${url}"`,
    k ? `KEY = "${k}"` : `KEY = os.environ.get("${KEY_ENV}", "")`,
    '',
    '',
    'def heartbeat(suffix="", message=None, exit_code=None):',
    `    headers = {"${KEY_HEADER}": KEY}`,
    '    if exit_code is not None:',
    `        headers["${EXIT_CODE_HEADER}"] = str(exit_code)`,
    '    data = (message or "")[:2000].encode("utf-8")',
    '    if message:',
    '        headers["Content-Type"] = "text/plain; charset=utf-8"',
    '    for _ in range(3):',
    '        try:',
    '            req = urllib.request.Request(URL + suffix, data=data, headers=headers, method="POST")',
    '            urllib.request.urlopen(req, timeout=10).close()',
    '            return',
    `        except Exception:  # ${c('izleme işi asla durdurmaz', 'monitoring never stops the job')}`,
    '            time.sleep(2)',
    '',
    '',
    'heartbeat("/start")',
    'try:',
    '    run_job()',
    '    heartbeat()',
    'except Exception as e:',
    '    heartbeat("/fail", str(e))',
    '    raise',
  ].join('\n'),

  pythonRequests: ({ url, k, c }) => [
    'import os, time, requests',
    'from urllib3.util import Retry',
    '',
    `URL = "${url}"`,
    'RUN = time.strftime("%Y%m%d%H%M%S")',
    'S = requests.Session()',
    `S.headers["${KEY_HEADER}"] = ${k ? `"${k}"` : `os.environ.get("${KEY_ENV}", "")`}`,
    'S.mount("https://", requests.adapters.HTTPAdapter(max_retries=Retry(',
    '    total=2, backoff_factor=1, allowed_methods=None, status_forcelist=[429, 502, 503, 504])))',
    '',
    '',
    'def heartbeat(suffix="", **body):',
    `    # ${c('JSON gövde: run_id, exit_code, message (hepsi isteğe bağlı)', 'JSON body: run_id, exit_code, message (all optional)')}`,
    '    try:',
    '        S.post(URL + suffix, json=body or None, timeout=(5, 10))',
    '    except requests.RequestException:',
    `        pass  # ${c('izleme işi asla durdurmaz', 'monitoring never stops the job')}`,
    '',
    '',
    'heartbeat("/start", run_id=RUN)',
    'try:',
    '    run_job()',
    '    heartbeat(run_id=RUN)',
    'except Exception as e:',
    '    heartbeat("/fail", run_id=RUN, message=str(e)[:2000])',
    '    raise',
  ].join('\n'),

  node: ({ url, k, c }) => [
    `// ${c('Node.js 18+ (yerleşik fetch) — heartbeat.mjs olarak kaydedin: en üst düzeyde await yalnız ES modülünde çalışır', 'Node.js 18+ (built-in fetch) — save as heartbeat.mjs: top-level await only works in an ES module')}`,
    `const HB_URL = '${url}'`,
    k ? `const HB_KEY = '${k}'` : `const HB_KEY = process.env.${KEY_ENV} ?? ''`,
    '',
    "async function heartbeat(suffix = '', body) {",
    '  for (let attempt = 0; attempt < 3; attempt++) {',
    '    try {',
    '      await fetch(HB_URL + suffix, {',
    "        method: 'POST',",
    `        headers: { '${KEY_HEADER}': HB_KEY, ...(body ? { 'Content-Type': 'application/json' } : {}) },`,
    '        body: body ? JSON.stringify(body) : undefined,',
    '        signal: AbortSignal.timeout(10_000),',
    '      })',
    '      return',
    '    } catch {',
    `      await new Promise((r) => setTimeout(r, 2000)) // ${c('ağ hatası: kısa bekle, yeniden dene', 'network error: short wait, retry')}`,
    '    }',
    '  }',
    '}',
    '',
    'const runId = `node-${Date.now()}`',
    "await heartbeat('/start', { run_id: runId })",
    'try {',
    '  await runJob()',
    "  await heartbeat('', { run_id: runId })",
    '} catch (e) {',
    "  await heartbeat('/fail', { run_id: runId, message: String(e).slice(0, 2000) })",
    '  throw e',
    '}',
  ].join('\n'),

  java: ({ url, k, c }) => [
    `// ${c('Java 11+ (java.net.http.HttpClient)', 'Java 11+ (java.net.http.HttpClient)')}`,
    'import java.net.URI;',
    'import java.net.http.HttpClient;',
    'import java.net.http.HttpRequest;',
    'import java.net.http.HttpResponse;',
    'import java.time.Duration;',
    '',
    'public final class Heartbeat {',
    `    private static final String URL = "${url}";`,
    k ? `    private static final String KEY = "${k}";` : `    private static final String KEY = System.getenv().getOrDefault("${KEY_ENV}", "");`,
    '    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();',
    '',
    '    public static void send(String suffix, String message) {',
    '        for (int attempt = 0; attempt < 3; attempt++) {',
    '            try {',
    '                HttpRequest req = HttpRequest.newBuilder(URI.create(URL + suffix))',
    '                        .timeout(Duration.ofSeconds(10))',
    `                        .header("${KEY_HEADER}", KEY)`,
    '                        .header("Content-Type", "text/plain; charset=utf-8")',
    '                        .POST(HttpRequest.BodyPublishers.ofString(message == null ? "" : message))',
    '                        .build();',
    '                HTTP.send(req, HttpResponse.BodyHandlers.discarding());',
    '                return;',
    `            } catch (Exception e) { // ${c('izleme işi asla durdurmaz', 'monitoring never stops the job')}`,
    '                try { Thread.sleep(2000); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); return; }',
    '            }',
    '        }',
    '    }',
    '}',
    '',
    `// ${c('Kullanım', 'Usage')}: Heartbeat.send("/start", null); job(); Heartbeat.send("", null);`,
    `// ${c('hata', 'failure')}: catch (Exception e) { Heartbeat.send("/fail", e.getMessage()); throw e; }`,
  ].join('\n'),

  csharp: ({ url, k, c }) => [
    `// ${c('C# / .NET 6+ (HttpClient)', 'C# / .NET 6+ (HttpClient)')}`,
    'using System;',
    'using System.Net.Http;',
    'using System.Text;',
    'using System.Threading.Tasks;',
    '',
    'static class Heartbeat',
    '{',
    `    const string Url = "${url}";`,
    '    static readonly HttpClient Http = new HttpClient { Timeout = TimeSpan.FromSeconds(10) };',
    '',
    '    public static async Task SendAsync(string suffix = "", string message = null)',
    '    {',
    '        for (var attempt = 0; attempt < 3; attempt++)',
    '        {',
    '            try',
    '            {',
    '                using var req = new HttpRequestMessage(HttpMethod.Post, Url + suffix)',
    '                {',
    '                    Content = new StringContent(message ?? "", Encoding.UTF8, "text/plain")',
    '                };',
    `                req.Headers.Add("${KEY_HEADER}", ${k ? `"${k}"` : `Environment.GetEnvironmentVariable("${KEY_ENV}") ?? ""`});`,
    '                using var res = await Http.SendAsync(req);',
    '                return;',
    '            }',
    `            catch (Exception) { await Task.Delay(2000); } // ${c('izleme işi asla durdurmaz', 'monitoring never stops the job')}`,
    '        }',
    '    }',
    '}',
    '',
    `// ${c('Kullanım', 'Usage')}: await Heartbeat.SendAsync("/start"); RunJob(); await Heartbeat.SendAsync();`,
    `// ${c('hata', 'failure')}: catch (Exception e) { await Heartbeat.SendAsync("/fail", e.Message); throw; }`,
  ].join('\n'),

  go: ({ url, k, c }) => [
    'package main',
    '',
    'import (',
    '    "net/http"',
    ...(k ? [] : ['    "os"']),
    '    "strings"',
    '    "time"',
    ')',
    '',
    `const hbURL = "${url}"`,
    '',
    'var hbClient = &http.Client{Timeout: 10 * time.Second}',
    '',
    `// ${c('heartbeat("/start", ""), heartbeat("", ""), heartbeat("/fail", err.Error())', 'heartbeat("/start", ""), heartbeat("", ""), heartbeat("/fail", err.Error())')}`,
    'func heartbeat(suffix, message string) {',
    '    for attempt := 0; attempt < 3; attempt++ {',
    '        req, err := http.NewRequest(http.MethodPost, hbURL+suffix, strings.NewReader(message))',
    '        if err != nil {',
    '            return',
    '        }',
    `        req.Header.Set("${KEY_HEADER}", ${k ? `"${k}"` : `os.Getenv("${KEY_ENV}")`})`,
    '        req.Header.Set("Content-Type", "text/plain; charset=utf-8")',
    '        if res, err := hbClient.Do(req); err == nil {',
    '            res.Body.Close()',
    '            return',
    '        }',
    `        time.Sleep(2 * time.Second) // ${c('ağ hatası: kısa bekle, yeniden dene', 'network error: short wait, retry')}`,
    '    }',
    '}',
  ].join('\n'),

  php: ({ url, k, c }) => [
    '<?php',
    `const HB_URL = '${url}';`,
    '',
    "function heartbeat(string $suffix = '', string $message = ''): void {",
    '    for ($attempt = 0; $attempt < 3; $attempt++) {',
    '        $ch = curl_init(HB_URL . $suffix);',
    '        curl_setopt_array($ch, [',
    '            CURLOPT_POST => true,',
    '            CURLOPT_POSTFIELDS => $message,',
    `            CURLOPT_HTTPHEADER => ['${KEY_HEADER}: ' . ${k ? `'${k}'` : `getenv('${KEY_ENV}')`}, 'Content-Type: text/plain; charset=utf-8'],`,
    '            CURLOPT_CONNECTTIMEOUT => 5,',
    '            CURLOPT_TIMEOUT => 10,',
    '            CURLOPT_RETURNTRANSFER => true,',
    '        ]);',
    '        $ok = curl_exec($ch) !== false;',
    '        curl_close($ch);',
    '        if ($ok) return;',
    `        sleep(2); // ${c('ağ hatası: kısa bekle, yeniden dene', 'network error: short wait, retry')}`,
    '    }',
    '}',
    '',
    `// ${c('Kullanım', 'Usage')}: heartbeat('/start'); run_job(); heartbeat();`,
    `// ${c('hata', 'failure')}: catch (Throwable $e) { heartbeat('/fail', $e->getMessage()); throw $e; }`,
  ].join('\n'),

  ruby: ({ url, k, c }) => [
    "require 'net/http'",
    "require 'uri'",
    '',
    `HB_URL = '${url}'`,
    '',
    "def heartbeat(suffix = '', message = '')",
    '  uri = URI(HB_URL + suffix)',
    '  3.times do',
    "    Net::HTTP.start(uri.host, uri.port, use_ssl: uri.scheme == 'https', open_timeout: 5, read_timeout: 10) do |http|",
    '      req = Net::HTTP::Post.new(uri)',
    `      req['${KEY_HEADER}'] = ${k ? `'${k}'` : `ENV['${KEY_ENV}'].to_s`}`,
    "      req['Content-Type'] = 'text/plain; charset=utf-8'",
    '      req.body = message',
    '      http.request(req)',
    '    end',
    '    return',
    `  rescue StandardError # ${c('izleme işi asla durdurmaz', 'monitoring never stops the job')}`,
    '    sleep 2',
    '  end',
    'end',
    '',
    `# ${c('Kullanım', 'Usage')}: heartbeat('/start'); run_job; heartbeat`,
    `# ${c('hata', 'failure')}: rescue => e; heartbeat('/fail', e.message); raise`,
  ].join('\n'),

  cron: ({ url, c }) => [
    `# crontab -e — ${c('anahtar crontab\'a yazılmaz, yalnız root\'un okuyabildiği dosyadan okunur', "the key is not written into the crontab; it is read from a file only root can read")}`,
    '# chmod 600 /etc/sitemonitor/hb.key',
    `SM_URL=${url}`,
    `# ${c('çıkış kodu başlıkta: 0 → başarı, başka her değer → hata (FAIL)', 'exit code in a header: 0 → success, anything else → failure (FAIL)')}`,
    `0 2 * * * /opt/jobs/backup.sh; rc=$?; ${CURL} -H "${KEY_HEADER}: $(cat /etc/sitemonitor/hb.key)" -H "${EXIT_CODE_HEADER}: $rc" "$SM_URL" >/dev/null 2>&1 || true`,
  ].join('\n'),

  systemd: ({ url, c }) => [
    `# /etc/sitemonitor/hb.env (chmod 600): SM_URL=${url}`,
    `#                                     ${KEY_ENV}=<${c('anahtar', 'key')}>`,
    '',
    '# /etc/systemd/system/backup.service',
    '[Unit]',
    'Description=Backup',
    'OnFailure=backup-heartbeat-fail.service',
    '',
    '[Service]',
    'Type=oneshot',
    'EnvironmentFile=/etc/sitemonitor/hb.env',
    `# ${c('"-" öneki: sinyal gönderilemezse iş yine çalışır', 'the "-" prefix: the job still runs when the signal cannot be sent')}`,
    `ExecStartPre=-/usr/bin/${CURL} -H "${KEY_HEADER}: \${${KEY_ENV}}" \${SM_URL}/start`,
    'ExecStart=/opt/jobs/backup.sh',
    `ExecStartPost=-/usr/bin/${CURL} -H "${KEY_HEADER}: \${${KEY_ENV}}" \${SM_URL}`,
    '',
    '# /etc/systemd/system/backup-heartbeat-fail.service',
    '[Service]',
    'Type=oneshot',
    'EnvironmentFile=/etc/sitemonitor/hb.env',
    `ExecStart=-/usr/bin/${CURL} -H "${KEY_HEADER}: \${${KEY_ENV}}" \${SM_URL}/fail`,
    '',
    '# /etc/systemd/system/backup.timer',
    '[Timer]',
    'OnCalendar=*-*-* 02:00:00',
    'Persistent=true',
    '',
    '[Install]',
    'WantedBy=timers.target',
  ].join('\n'),

  kubernetes: ({ url, c }) => [
    `# kubectl create secret generic sitemonitor-heartbeat --from-file=key=./hb.key   (${c('anahtar dosyadan', 'key from a file')})`,
    'apiVersion: batch/v1',
    'kind: CronJob',
    'metadata:',
    '  name: backup',
    'spec:',
    '  schedule: "0 2 * * *"',
    '  concurrencyPolicy: Forbid',
    '  jobTemplate:',
    '    spec:',
    '      backoffLimit: 0',
    '      template:',
    '        spec:',
    '          restartPolicy: Never',
    '          containers:',
    '            - name: job',
    `              image: registry.example.com/backup:1.0   # ${c('imajda curl olmalı', 'the image needs curl')}`,
    '              env:',
    '                - name: SM_URL',
    `                  value: "${url}"`,
    `                - name: ${KEY_ENV}`,
    '                  valueFrom:',
    '                    secretKeyRef:',
    '                      name: sitemonitor-heartbeat',
    '                      key: key',
    '              command: ["/bin/sh", "-c"]',
    '              args:',
    '                - |',
    `                  hb() { ${CURL} -H "${KEY_HEADER}: $${KEY_ENV}" -H "${RUN_ID_HEADER}: $HOSTNAME" "$@" >/dev/null 2>&1 || true; }`,
    '                  hb "$SM_URL/start"',
    '                  /app/backup.sh; rc=$?',
    `                  hb -H "${EXIT_CODE_HEADER}: $rc" "$SM_URL"`,
    '                  exit $rc',
  ].join('\n'),

  jenkins: ({ url, c }) => [
    `// ${c('Jenkinsfile — anahtar Jenkins kimlik bilgisi (Secret text)', 'Jenkinsfile — the key is a Jenkins credential (Secret text)')}`,
    'pipeline {',
    '  agent any',
    '  environment {',
    `    SM_URL = '${url}'`,
    `    ${KEY_ENV} = credentials('sitemonitor-heartbeat-key')`,
    '    HB_RUN = "jenkins-${BUILD_NUMBER}"',
    '  }',
    '  stages {',
    `    stage('Start') { steps { sh '${CURL} -H "${KEY_HEADER}: $${KEY_ENV}" -H "${RUN_ID_HEADER}: $HB_RUN" "$SM_URL/start" || true' } }`,
    "    stage('Job') { steps { sh './run-job.sh' } }",
    '  }',
    '  post {',
    `    success { sh '${CURL} -H "${KEY_HEADER}: $${KEY_ENV}" -H "${RUN_ID_HEADER}: $HB_RUN" "$SM_URL" || true' }`,
    `    failure { sh '${CURL} -H "${KEY_HEADER}: $${KEY_ENV}" -H "${RUN_ID_HEADER}: $HB_RUN" "$SM_URL/fail" || true' }`,
    '  }',
    '}',
  ].join('\n'),

  gitlab: ({ url, c }) => [
    `# .gitlab-ci.yml — ${KEY_ENV}: Settings → CI/CD → Variables (${c('Maskeli, Korumalı', 'Masked, Protected')})`,
    'backup:',
    '  variables:',
    `    SM_URL: "${url}"`,
    '  script:',
    `    # ${c('": " içeren komutlar YAML blok metni (|) içinde olmalı', 'commands that contain ": " must be inside a YAML block (|)')}`,
    '    - |',
    `      ${CURL} -H "${KEY_HEADER}: $${KEY_ENV}" -H "${RUN_ID_HEADER}: gl-$CI_JOB_ID" "$SM_URL/start" || true`,
    '    - ./run-job.sh',
    '  after_script:',
    '    - |',
    `      # ${c('after_script iş başarısız olsa da çalışır; CI_JOB_STATUS sonucu söyler', 'after_script runs even when the job failed; CI_JOB_STATUS tells the result')}`,
    '      if [ "$CI_JOB_STATUS" = "success" ]; then S=""; else S="/fail"; fi',
    `      ${CURL} -H "${KEY_HEADER}: $${KEY_ENV}" -H "${RUN_ID_HEADER}: gl-$CI_JOB_ID" "$SM_URL$S" || true`,
  ].join('\n'),

  github: ({ url, c }) => [
    `# .github/workflows/backup.yml — ${KEY_ENV}: Settings → Secrets and variables → Actions`,
    'on:',
    '  schedule:',
    "    - cron: '0 2 * * *'",
    'jobs:',
    '  backup:',
    '    runs-on: ubuntu-latest',
    '    env:',
    `      SM_URL: ${url}`,
    `      ${KEY_ENV}: \${{ secrets.${KEY_ENV} }}`,
    '    steps:',
    `      - name: ${c('Nabız başlangıç', 'Heartbeat start')}`,
    '        continue-on-error: true',
    '        run: |',
    `          ${CURL} -H "${KEY_HEADER}: $${KEY_ENV}" -H "${RUN_ID_HEADER}: gh-$GITHUB_RUN_ID" "$SM_URL/start"`,
    `      - name: ${c('İş', 'Job')}`,
    '        run: ./run-job.sh',
    `      - name: ${c('Nabız başarı', 'Heartbeat success')}`,
    '        if: success()',
    '        continue-on-error: true',
    '        run: |',
    `          ${CURL} -H "${KEY_HEADER}: $${KEY_ENV}" -H "${RUN_ID_HEADER}: gh-$GITHUB_RUN_ID" "$SM_URL"`,
    `      - name: ${c('Nabız hata', 'Heartbeat fail')}`,
    '        if: failure()',
    '        continue-on-error: true',
    '        run: |',
    `          ${CURL} -H "${KEY_HEADER}: $${KEY_ENV}" -H "${RUN_ID_HEADER}: gh-$GITHUB_RUN_ID" "$SM_URL/fail"`,
  ].join('\n'),

  ansible: ({ url, c }) => [
    `# ${c('sm_heartbeat_key ansible-vault ile şifreli tutulur', 'keep sm_heartbeat_key encrypted with ansible-vault')}`,
    '- name: Run job',
    '  ansible.builtin.command: /opt/jobs/backup.sh',
    '  register: job',
    '  ignore_errors: true',
    '',
    `- name: ${c('Nabız (çıkış kodu 0 değilse hata sayılır)', 'Heartbeat (a non-zero exit code counts as a failure)')}`,
    '  ansible.builtin.uri:',
    `    url: "${url}"`,
    '    method: POST',
    '    headers:',
    `      ${KEY_HEADER}: "{{ sm_heartbeat_key }}"`,
    `      ${EXIT_CODE_HEADER}: "{{ job.rc }}"`,
    '    timeout: 10',
    '    status_code: 200',
    '  register: hb',
    '  until: hb is succeeded',
    '  retries: 2',
    '  delay: 2',
    '  ignore_errors: true',
    '  no_log: true',
    '',
    `- name: ${c('İş başarısız olduysa oyunu durdur', 'Fail the play when the job failed')}`,
    '  ansible.builtin.fail:',
    '    msg: "job exited with {{ job.rc }}"',
    '  when: job.rc != 0',
  ].join('\n'),

  docker: ({ url, c }) => [
    `# docker-compose.yml — ${c('anahtar Docker secret dosyasından; $$ = kabukta $', 'the key comes from a Docker secret file; $$ = $ in the shell')}`,
    'services:',
    '  backup:',
    `    image: registry.example.com/backup:1.0   # ${c('imajda curl olmalı', 'the image needs curl')}`,
    '    environment:',
    `      SM_URL: "${url}"`,
    '    secrets: [sm_heartbeat_key]',
    '    entrypoint: ["/bin/sh", "-c"]',
    '    command:',
    '      - |',
    '        K=$$(cat /run/secrets/sm_heartbeat_key)',
    `        hb() { ${CURL} -H "${KEY_HEADER}: $$K" "$$@" >/dev/null 2>&1 || true; }`,
    '        hb "$$SM_URL/start"',
    '        /app/backup.sh; rc=$$?',
    `        hb -H "${EXIT_CODE_HEADER}: $$rc" "$$SM_URL"`,
    '        exit $$rc',
    'secrets:',
    '  sm_heartbeat_key:',
    '    file: ./sm_heartbeat_key.txt',
  ].join('\n'),
}

/**
 * Tek örnek. `key` yalnız kullanıcı açıkça istediğinde verilir; {@link KEYLESS_EXAMPLES} anahtarı hiçbir zaman gömmez.
 * @param {string} id {@link EXAMPLE_IDS}
 * @param {{ pingUrl?: string, key?: string|null, lang?: 'tr'|'en' }} [opts]
 * @returns {string} kod (bilinmeyen kimlik → varsayılan örnek)
 */
export function buildExample(id, { pingUrl = '', key = null, lang = 'tr' } = {}) {
  const ex = normalizeExampleId(id)
  const ctx = ctxOf(pingUrl, KEYLESS_EXAMPLES.includes(ex) ? null : key, lang)
  return BUILDERS[ex](ctx)
}

/**
 * Bütün örnekler — `{ <id>: kod }`. Geri uyumlu imza: `buildExamples(pingUrl, key, lang)`.
 * @returns {Record<string, string>}
 */
export function buildExamples(pingUrl, key = null, lang = 'tr') {
  const out = {}
  for (const id of EXAMPLE_IDS) out[id] = buildExample(id, { pingUrl, key, lang })
  return out
}

/** "En basit" tek satır: işin sonunda başarı sinyali (kılavuz + gönderim yöntemleri bloğu). Anahtar ortam değişkeninden. */
export function simplestExample(pingUrl) {
  const { url } = ctxOf(pingUrl, null, 'tr')
  return `${CURL} -H "${KEY_HEADER}: ${BASH_KEY}" "${url}" || true`
}

/**
 * "Önerilen" kısa kalıp: başlangıç + çıkış koduna göre başarı / hata, aynı çalıştırma kimliğiyle (sıfır olmayan çıkış kodu
 * sunucuda FAIL sayılır). Asıl iş hiçbir zaman sinyal yüzünden bloklanmaz / düşmez.
 */
export function recommendedExample(pingUrl, lang = 'tr') {
  const { url, c } = ctxOf(pingUrl, null, lang)
  return [
    `URL="${url}"`,
    'RUN="$(date +%Y%m%d%H%M%S)"',
    `hb() { ${CURL} -H "${KEY_HEADER}: ${BASH_KEY}" -H "${RUN_ID_HEADER}: $RUN" "$@" >/dev/null 2>&1 || true; }`,
    'hb "$URL/start"',
    `/opt/jobs/backup.sh; rc=$?   # ${c('asıl iş', 'the real job')}`,
    `hb -H "${EXIT_CODE_HEADER}: $rc" "$URL"   # ${c('0 = başarı, başka = hata', '0 = success, other = failure')}`,
    'exit $rc',
  ].join('\n')
}

/** İlk sinyal denemesi: yanıt başlıkları ve gövdesi görünür (`-i`), yeniden deneme yok. */
export function firstSignalTest(pingUrl) {
  const { url } = ctxOf(pingUrl, null, 'tr')
  return `curl -i -m 10 -X POST -H "${KEY_HEADER}: ${BASH_KEY}" "${url}"`
}
