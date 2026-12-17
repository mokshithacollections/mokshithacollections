package com.ec.mokshitha_collections.config;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedTrustManager;
import java.io.InputStream;
import java.security.KeyStore;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Uses the real (public) certificate chain api.postalpincode.in served after its
 * certificate expired on 16 Dec 2026, with a fixed clock, so no network is needed.
 */
class ExpiredCertTolerantTrustManagerTest {

    private static X509Certificate[] chain;
    private static X509ExtendedTrustManager defaultTm;
    private static Instant notAfter;

    @BeforeAll
    static void load() throws Exception {
        try (InputStream in = ExpiredCertTolerantTrustManagerTest.class
                .getResourceAsStream("/certs/postalpincode-expired-chain.pem")) {
            chain = CertificateFactory.getInstance("X.509").generateCertificates(in)
                    .toArray(new X509Certificate[0]);
        }
        notAfter = chain[0].getNotAfter().toInstant();

        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init((KeyStore) null);
        defaultTm = Arrays.stream(tmf.getTrustManagers())
                .filter(X509ExtendedTrustManager.class::isInstance)
                .map(X509ExtendedTrustManager.class::cast)
                .findFirst().orElseThrow();
    }

    private static ExpiredCertTolerantTrustManager tm(String host, Duration grace, Instant now) {
        return new ExpiredCertTolerantTrustManager(defaultTm, host, grace, Clock.fixed(now, ZoneOffset.UTC));
    }

    @Test
    void defaultChecksRejectTheExpiredChain() {
        // Sanity: plain Java (what Postman also does) refuses it.
        assertThrows(CertificateException.class, () -> defaultTm.checkServerTrusted(chain, "ECDHE_RSA"));
    }

    @Test
    void acceptsExpiredCertForTheRightHostWithinGrace() {
        var tm = tm("api.postalpincode.in", Duration.ofDays(30), notAfter.plus(Duration.ofDays(1)));
        assertDoesNotThrow(() -> tm.checkServerTrusted(chain, "ECDHE_RSA"));
    }

    @Test
    void rejectsWhenTheCertIsForADifferentHost() {
        var tm = tm("payments.example.com", Duration.ofDays(30), notAfter.plus(Duration.ofDays(1)));
        assertThrows(CertificateException.class, () -> tm.checkServerTrusted(chain, "ECDHE_RSA"));
    }

    @Test
    void rejectsOnceTheGracePeriodIsOver() {
        var tm = tm("api.postalpincode.in", Duration.ofDays(30), notAfter.plus(Duration.ofDays(31)));
        assertThrows(CertificateException.class, () -> tm.checkServerTrusted(chain, "ECDHE_RSA"));
    }

    @Test
    void rejectsWhenGraceIsZero() {
        var tm = tm("api.postalpincode.in", Duration.ZERO, notAfter.plus(Duration.ofHours(1)));
        assertThrows(CertificateException.class, () -> tm.checkServerTrusted(chain, "ECDHE_RSA"));
    }

    @Test
    void rejectsAChainMissingItsIssuer() {
        // Only the leaf: it can't be traced to a trusted CA, so even the grace path refuses it.
        var tm = tm("api.postalpincode.in", Duration.ofDays(30), notAfter.plus(Duration.ofDays(1)));
        X509Certificate[] leafOnly = { chain[0] };
        assertThrows(CertificateException.class, () -> tm.checkServerTrusted(leafOnly, "ECDHE_RSA"));
    }

    @Test
    void hostMatchingIsExactOrSingleLabelWildcard() {
        assertTrue(ExpiredCertTolerantTrustManager.hostMatches(List.of("api.postalpincode.in"), "API.postalpincode.in"));
        assertTrue(ExpiredCertTolerantTrustManager.hostMatches(List.of("*.postalpincode.in"), "api.postalpincode.in"));
        assertFalse(ExpiredCertTolerantTrustManager.hostMatches(List.of("*.postalpincode.in"), "a.b.postalpincode.in"));
        assertFalse(ExpiredCertTolerantTrustManager.hostMatches(List.of("postalpincode.in"), "api.postalpincode.in"));
        assertFalse(ExpiredCertTolerantTrustManager.hostMatches(List.of("api.postalpincode.in.evil.com"), "api.postalpincode.in"));
    }
}
