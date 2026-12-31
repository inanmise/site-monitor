package com.sitemonitor.service.cve;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class CveMatcherTest {

    @Test
    void matchesByCpeVendorAndProduct() {
        assertThat(CveMatcher.matches("Apache HTTPD", "apache:http_server",
                List.of("cpe:2.3:a:apache:http_server:2.4.1:*:*:*:*:*:*:*"), "")).isTrue();
    }

    @Test
    void matchesNameAsWholeWordOnly() {
        assertThat(CveMatcher.matches("Java", null, List.of(), "A flaw in Java allows RCE.")).isTrue();
        assertThat(CveMatcher.matches("Java", null, List.of(), "A JavaScript flaw.")).isFalse();
    }

    @Test
    void noMatchForOtherProduct() {
        assertThat(CveMatcher.matches("nginx", "f5:nginx",
                List.of("cpe:2.3:a:apache:tomcat:*:*:*:*:*:*:*:*"), "Tomcat flaw")).isFalse();
    }
}
