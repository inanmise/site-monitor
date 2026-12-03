package com.sitemonitor.controller;

import com.sitemonitor.service.heartbeat.HeartbeatIngestService;
import com.sitemonitor.service.heartbeat.HeartbeatIngestService.Accepted;
import com.sitemonitor.service.heartbeat.HeartbeatIngestService.Refusal;
import com.sitemonitor.service.heartbeat.HeartbeatIngestService.Request;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Genel nabız ucu (HTTP katmanı): yol soneki → sinyal, ham gövde (8 KiB), başlıklar ve ham sorgu dizgisi alım servisine
 * olduğu gibi gider; ret → standart hata gövdesi ({@code code}, {@code field}, {@code Retry-After}); 405 + {@code Allow};
 * hiçbir yanıt oturum açmaz ya da çerez yazmaz; her yanıt {@code no-store}.
 */
class HeartbeatPingControllerTest {

    private static final String ID = "hb_abcdefghijklmnopqrstuv";
    private HeartbeatIngestService ingest;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        ingest = mock(HeartbeatIngestService.class);
        mvc = MockMvcBuilders.standaloneSetup(new HeartbeatPingController(ingest)).build();
        when(ingest.ingest(any())).thenAnswer(i -> new Accepted(i.<Request>getArgument(0).signal(), false, false,
                "2026-12-01T10:00:00", "2026-12-01T11:00:00", "2026-12-01T11:05:00"));
    }

    private Request captured() {
        ArgumentCaptor<Request> c = ArgumentCaptor.forClass(Request.class);
        verify(ingest).ingest(c.capture());
        return c.getValue();
    }

    private static void noSessionNoCookie(MvcResult r) {
        assertThat(r.getRequest().getSession(false)).isNull();
        assertThat(r.getResponse().getHeader("Set-Cookie")).isNull();
        assertThat(r.getResponse().getHeader("Cache-Control")).contains("no-store");
    }

    @Test
    @DisplayName("POST /{id} → SUCCESS; başlıklar, ham gövde ve ham sorgu iletilir; oturum / çerez yok")
    void success() throws Exception {
        MvcResult r = mvc.perform(post("/api/public/heartbeat/" + ID + "?page=1")
                        .header("X-Heartbeat-Key", "hbk_x").header("X-Heartbeat-Run-Id", "run-1")
                        .header("X-Heartbeat-Exit-Code", "0").header("User-Agent", "curl/8.5")
                        .contentType("text/plain").content("yedek bitti".getBytes(StandardCharsets.UTF_8))
                        .with(rq -> { rq.setRemoteAddr("10.0.0.9"); return rq; }))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.signal").value("SUCCESS"))
                .andExpect(jsonPath("$.next_expected_at").value("2026-12-01T11:00:00"))
                .andReturn();
        noSessionNoCookie(r);
        Request q = captured();
        assertThat(q.publicId()).isEqualTo(ID);
        assertThat(q.key()).isEqualTo("hbk_x");
        assertThat(q.runIdHeader()).isEqualTo("run-1");
        assertThat(q.exitCodeHeader()).isEqualTo("0");
        assertThat(q.queryString()).isEqualTo("page=1");
        assertThat(new String(q.body(), StandardCharsets.UTF_8)).isEqualTo("yedek bitti");
        assertThat(q.clientIp()).isEqualTo("10.0.0.9");
        assertThat(q.userAgent()).isEqualTo("curl/8.5");
        assertThat(r.getResponse().getContentAsString()).doesNotContain("name").doesNotContain("team");
    }

    @Test
    @DisplayName("sonekler: /start, /fail, /success (büyük-küçük harf duyarsız)")
    void suffixes() throws Exception {
        for (String[] p : new String[][] {{"start", "START"}, {"fail", "FAIL"}, {"success", "SUCCESS"}, {"FAIL", "FAIL"}}) {
            ingest = mock(HeartbeatIngestService.class);
            when(ingest.ingest(any())).thenAnswer(i -> new Accepted(i.<Request>getArgument(0).signal(), false, false,
                    null, null, null));
            mvc = MockMvcBuilders.standaloneSetup(new HeartbeatPingController(ingest)).build();
            mvc.perform(post("/api/public/heartbeat/" + ID + "/" + p[0]).header("X-Heartbeat-Key", "k"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.signal").value(p[1]));
            assertThat(captured().signal()).isEqualTo(p[1]);
        }
    }

    @Test
    @DisplayName("bilinmeyen sonek → 404 HEARTBEAT_UNKNOWN_SIGNAL, alım çağrılmaz")
    void unknownSuffix() throws Exception {
        MvcResult r = mvc.perform(post("/api/public/heartbeat/" + ID + "/finish").header("X-Heartbeat-Key", "k"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("HEARTBEAT_UNKNOWN_SIGNAL"))
                .andReturn();
        noSessionNoCookie(r);
        verify(ingest, never()).ingest(any());
        verify(ingest).count("bad_request");
    }

    @Test
    @DisplayName("GET / PUT → 405 + Allow: POST")
    void wrongMethod() throws Exception {
        mvc.perform(get("/api/public/heartbeat/" + ID))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(header().string("Allow", "POST"))
                .andExpect(jsonPath("$.code").value("METHOD_NOT_ALLOWED"));
        mvc.perform(put("/api/public/heartbeat/" + ID + "/start")).andExpect(status().isMethodNotAllowed());
        verify(ingest, never()).ingest(any());
    }

    @Test
    @DisplayName("8 KiB üstü gövde → 413 PAYLOAD_TOO_LARGE (max_kb 8), alım çağrılmaz")
    void tooLarge() throws Exception {
        mvc.perform(post("/api/public/heartbeat/" + ID).header("X-Heartbeat-Key", "k")
                        .contentType("text/plain").content(new byte[8 * 1024 + 1]))
                .andExpect(status().isPayloadTooLarge())
                .andExpect(jsonPath("$.code").value("PAYLOAD_TOO_LARGE"))
                .andExpect(jsonPath("$.max_kb").value(8));
        verify(ingest, never()).ingest(any());
        verify(ingest).count("too_large");
        // tam sınır kabul edilir
        mvc.perform(post("/api/public/heartbeat/" + ID).header("X-Heartbeat-Key", "k")
                .contentType("text/plain").content(new byte[8 * 1024])).andExpect(status().isOk());
    }

    /**
     * İnceleme 2026-12-03: Content-Length olmayan (chunked) gövdeyi genel gövde sınırı filtresi sayar ve 8 KiB'yi aşınca
     * okuma {@code BodyLimitExceededException} (bir IOException) fırlatır — eskiden "gövde okunamadı" 400'üne düşüyordu.
     */
    @Test
    @DisplayName("chunked 8 KiB üstü gövde (süzgeç sayar) → 413 PAYLOAD_TOO_LARGE, 400 değil; alım çağrılmaz")
    void chunkedTooLarge_is413() throws Exception {
        org.springframework.mock.web.MockHttpServletRequest raw =
                new org.springframework.mock.web.MockHttpServletRequest("POST", "/api/public/heartbeat/" + ID) {
                    @Override public long getContentLengthLong() { return -1; }
                    @Override public int getContentLength() { return -1; }
                };
        raw.setContent(new byte[8 * 1024 + 1]);
        raw.setContentType("text/plain");
        raw.addHeader("X-Heartbeat-Key", "k");
        java.util.concurrent.atomic.AtomicReference<jakarta.servlet.http.HttpServletRequest> filtered =
                new java.util.concurrent.atomic.AtomicReference<>();
        new com.sitemonitor.config.PublicBodyLimitFilter().doFilter(raw,
                new org.springframework.mock.web.MockHttpServletResponse(),
                (rq, rs) -> filtered.set((jakarta.servlet.http.HttpServletRequest) rq));
        assertThat(filtered.get()).as("süzgeç zinciri çağırdı (uzunluk bildirilmedi)").isNotNull();

        var res = new HeartbeatPingController(ingest).success(ID, filtered.get());
        assertThat(res.getStatusCode().value()).isEqualTo(413);
        assertThat(res.getBody()).containsEntry("code", "PAYLOAD_TOO_LARGE").containsEntry("max_kb", 8);
        verify(ingest, never()).ingest(any());
        verify(ingest).count("too_large");
        verify(ingest, never()).count("bad_request");
    }

    @Test
    @DisplayName("ret → durum, kod, alan ve Retry-After")
    void refusalMapped() throws Exception {
        doThrow(new Refusal(429, "RATE_LIMITED", null, "çok sık", 17, "rate_limited")).when(ingest).ingest(any());
        mvc.perform(post("/api/public/heartbeat/" + ID).header("X-Heartbeat-Key", "k"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "17"))
                .andExpect(jsonPath("$.code").value("RATE_LIMITED"))
                .andExpect(jsonPath("$.retry_after_seconds").value(17))
                .andExpect(jsonPath("$.success").value(false));
    }

    @Test
    @DisplayName("alan hatası → field + fields")
    void fieldError() throws Exception {
        doThrow(new Refusal(400, "VALIDATION_FAILED", "run_id", "run_id geçersiz", 0,
                "bad_request")).when(ingest).ingest(any());
        mvc.perform(post("/api/public/heartbeat/" + ID).header("X-Heartbeat-Key", "k"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.field").value("run_id"))
                .andExpect(jsonPath("$.fields.run_id").value("run_id geçersiz"));
    }

    @Test
    @DisplayName("kilit çakışması → 503 LOCK_CONFLICT (Retry-After 2); veritabanı yok → 503 DB_UNAVAILABLE")
    void databaseTrouble() throws Exception {
        doThrow(new PessimisticLockingFailureException("x")).when(ingest).ingest(any());
        mvc.perform(post("/api/public/heartbeat/" + ID).header("X-Heartbeat-Key", "k"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Retry-After", "2"))
                .andExpect(jsonPath("$.code").value("LOCK_CONFLICT"));
        doThrow(new DataAccessResourceFailureException("db down")).when(ingest).ingest(any());
        mvc.perform(post("/api/public/heartbeat/" + ID).header("X-Heartbeat-Key", "k"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("DB_UNAVAILABLE"));
    }

    @Test
    @DisplayName("hata gövdesi asla anahtarı ya da ham gövdeyi yansıtmaz")
    void errorBodiesNeverEcho() throws Exception {
        doThrow(new Refusal(401, "HEARTBEAT_UNAUTHORIZED", null, "geçersiz", 0, "unauthorized")).when(ingest).ingest(any());
        String body = mvc.perform(post("/api/public/heartbeat/" + ID).header("X-Heartbeat-Key", "hbk_SECRET_VALUE")
                        .contentType("text/plain").content("gövde-icerigi"))
                .andExpect(status().isUnauthorized()).andReturn().getResponse().getContentAsString();
        assertThat(body).doesNotContain("hbk_SECRET_VALUE").doesNotContain("gövde-icerigi");
        verify(ingest, never()).count(anyString());
    }
}
