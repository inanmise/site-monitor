package com.sitemonitor.service.cve;

import com.sitemonitor.service.ProxySettings;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** NVD CVE API 2.0: verilen aralıkta DEĞİŞEN kayıtlar (puan sonradan eklenebildiği için yayın tarihi yetmez). */
@Slf4j
@Component
public class NvdClient {

    public record Cve(String id, double score, String description, Instant publishedAt, List<String> criteria) {}

    private static final int PAGE_SIZE = 2000;
    private static final int MAX_PAGES = 100;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final ProxySettings proxy;

    @Value("${site.monitor.cve.api-url:https://services.nvd.nist.gov/rest/json/cves/2.0}")
    private String apiUrl;
    @Value("${site.monitor.cve.api-key:}")
    private String apiKey;

    public NvdClient(ProxySettings proxy) {
        this.proxy = proxy;
    }

    /** Ya aralığın TAMAMINI döndürür ya da fırlatır; yarım sonuç imleci ilerletmemeli. */
    public List<Cve> changedBetween(Instant from, Instant to) throws Exception {
        HttpClient.Builder b = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15));
        if (proxy.enabled()) {
            b.proxy(proxy.proxySelector());
            var auth = proxy.authenticator(log, "nvd");
            if (auth != null) b.authenticator(auth);
        }
        List<Cve> out = new ArrayList<>();
        try (HttpClient http = b.build()) {
            int index = 0;
            for (int page = 0; page < MAX_PAGES; page++) {
                if (page > 0) Thread.sleep(6_000); // anahtarsız sınır: 30 sn'de 5 istek
                String url = apiUrl + "?lastModStartDate=" + enc(from) + "&lastModEndDate=" + enc(to)
                        + "&resultsPerPage=" + PAGE_SIZE + "&startIndex=" + index;
                HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(60));
                if (!apiKey.isBlank()) req.header("apiKey", apiKey.trim());
                HttpResponse<String> res = http
                        .sendAsync(req.build(), HttpResponse.BodyHandlers.ofString())
                        .get(90, TimeUnit.SECONDS);
                if (res.statusCode() != 200) throw new IllegalStateException("NVD HTTP " + res.statusCode());
                JsonNode root = JSON.readTree(res.body());
                out.addAll(parse(root));
                index += PAGE_SIZE;
                if (index >= root.path("totalResults").asInt(0)) return out;
            }
        }
        throw new IllegalStateException("NVD sayfa sınırı aşıldı");
    }

    private static String enc(Instant t) {
        return URLEncoder.encode(t.truncatedTo(ChronoUnit.MILLIS).toString(), StandardCharsets.UTF_8);
    }

    static List<Cve> parse(JsonNode root) {
        List<Cve> out = new ArrayList<>();
        for (JsonNode item : root.path("vulnerabilities")) {
            JsonNode cve = item.path("cve");
            if ("Rejected".equalsIgnoreCase(cve.path("vulnStatus").asString(""))) continue;
            // En yüksek puan: CNA ve NVD, CVSS 3.x / 4.0 ayrışabilir — kaçırmaktansa bildir.
            double score = 0;
            for (JsonNode versions : cve.path("metrics")) {
                for (JsonNode m : versions) {
                    score = Math.max(score, m.path("cvssData").path("baseScore").asDouble(0));
                }
            }
            String description = "";
            for (JsonNode d : cve.path("descriptions")) {
                if ("en".equals(d.path("lang").asString(""))) description = d.path("value").asString("");
            }
            List<String> criteria = new ArrayList<>();
            for (JsonNode cfg : cve.path("configurations")) {
                for (JsonNode node : cfg.path("nodes")) {
                    for (JsonNode match : node.path("cpeMatch")) {
                        if (match.path("vulnerable").asBoolean(false)) criteria.add(match.path("criteria").asString(""));
                    }
                }
            }
            String id = cve.path("id").asString("");
            String published = cve.path("published").asString("");
            if (id.isEmpty() || published.isEmpty()) continue;
            // NVD zaman damgaları ofsetsiz UTC'dir.
            out.add(new Cve(id, score, description, LocalDateTime.parse(published).toInstant(ZoneOffset.UTC), criteria));
        }
        return out;
    }
}
