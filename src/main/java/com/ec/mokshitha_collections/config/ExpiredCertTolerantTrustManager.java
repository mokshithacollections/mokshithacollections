package com.ec.mokshitha_collections.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedTrustManager;
import java.net.Socket;
import java.security.KeyStore;
import java.security.cert.CertPath;
import java.security.cert.CertPathValidator;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.CertificateParsingException;
import java.security.cert.PKIXParameters;
import java.security.cert.TrustAnchor;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * A trust manager for ONE outside host that tolerates a recently EXPIRED
 * certificate and nothing else.
 *
 * <p>Why it exists: India Post's free PIN-code API (api.postalpincode.in) has let
 * its certificate lapse (16 Dec 2026). The data it returns (city, district,
 * state) is low-risk and the shopper can edit it, so we keep the lookup working
 * for a short grace period rather than turning certificate checks off.
 *
 * <p>What is still enforced, even for an expired certificate:
 * <ul>
 *   <li>the full chain must be signed by a CA in Java's normal trust store, as
 *       checked on the certificate's last valid moment;</li>
 *   <li>the certificate must name the expected host (so a certificate for some
 *       other site can't be used to impersonate it);</li>
 *   <li>if it lists key usages, it must be valid for TLS servers;</li>
 *   <li>it must have expired no more than {@code grace} ago. After that, the
 *       lookup fails safely again, so a never-renewed certificate can't be
 *       relied on forever.</li>
 * </ul>
 * Any other failure (wrong host, unknown issuer, self-signed, not yet valid...)
 * is rejected exactly as the default checks would.
 *
 * <p>Never use this for payments, logins or anything sensitive.
 */
public final class ExpiredCertTolerantTrustManager extends X509ExtendedTrustManager {

    private static final Logger log = LoggerFactory.getLogger(ExpiredCertTolerantTrustManager.class);
    private static final String SERVER_AUTH_OID = "1.3.6.1.5.5.7.3.1";
    private static final int SAN_DNS_NAME = 2;

    private final X509ExtendedTrustManager delegate;
    private final Set<TrustAnchor> anchors;
    private final String expectedHost;
    private final Duration grace;
    private final Clock clock;

    ExpiredCertTolerantTrustManager(X509ExtendedTrustManager delegate, String expectedHost,
                                    Duration grace, Clock clock) {
        this.delegate = delegate;
        this.expectedHost = expectedHost.toLowerCase(Locale.ROOT);
        this.grace = grace;
        this.clock = clock;
        this.anchors = new HashSet<>();
        for (X509Certificate ca : delegate.getAcceptedIssuers()) {
            anchors.add(new TrustAnchor(ca, null));
        }
    }

    /** An SSLContext that trusts what Java normally trusts, plus the expired-cert grace for {@code host}. */
    public static SSLContext sslContextFor(String host, Duration grace) {
        try {
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init((KeyStore) null);
            X509ExtendedTrustManager defaultTm = Arrays.stream(tmf.getTrustManagers())
                    .filter(X509ExtendedTrustManager.class::isInstance)
                    .map(X509ExtendedTrustManager.class::cast)
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException("No default X509 trust manager"));
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, new TrustManager[] {
                    new ExpiredCertTolerantTrustManager(defaultTm, host, grace, Clock.systemUTC()) }, null);
            return ctx;
        } catch (Exception e) {
            throw new IllegalStateException("Could not build SSL context for " + host, e);
        }
    }

    /* ---------- server checks: default first, expiry grace second ---------- */

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
            throws CertificateException {
        try {
            delegate.checkServerTrusted(chain, authType, engine);
        } catch (CertificateException e) {
            acceptIfOnlyExpired(chain, e);
        }
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket)
            throws CertificateException {
        try {
            delegate.checkServerTrusted(chain, authType, socket);
        } catch (CertificateException e) {
            acceptIfOnlyExpired(chain, e);
        }
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
        try {
            delegate.checkServerTrusted(chain, authType);
        } catch (CertificateException e) {
            acceptIfOnlyExpired(chain, e);
        }
    }

    void acceptIfOnlyExpired(X509Certificate[] chain, CertificateException original) throws CertificateException {
        if (chain == null || chain.length == 0) throw original;
        X509Certificate leaf = chain[0];
        Instant notAfter = leaf.getNotAfter().toInstant();
        Instant now = clock.instant();

        // Not expired → the failure was something else; reject as normal.
        if (!now.isAfter(notAfter)) throw original;
        // Expired too long ago → stop tolerating it.
        if (now.isAfter(notAfter.plus(grace))) throw original;

        try {
            if (!hostMatches(dnsNames(leaf), expectedHost)) throw original;
            if (!allowsServerAuth(leaf)) throw original;
            validateChainAsOf(chain, Date.from(notAfter.minusSeconds(60)));
        } catch (CertificateException e) {
            throw e;
        } catch (Exception e) {
            original.addSuppressed(e);
            throw original;
        }
        log.warn("Accepting EXPIRED certificate for {} (expired {}, grace until {}). "
                        + "Remove this once the provider renews it.",
                expectedHost, notAfter, notAfter.plus(grace));
    }

    /** PKIX path validation against the normal trust store, as of {@code when}. */
    private void validateChainAsOf(X509Certificate[] chain, Date when) throws Exception {
        // The path must not include the trust anchor itself, so drop any trailing CA we trust.
        List<X509Certificate> path = new ArrayList<>(Arrays.asList(chain));
        while (path.size() > 1 && isAnchor(path.get(path.size() - 1))) {
            path.remove(path.size() - 1);
        }
        CertPath certPath = CertificateFactory.getInstance("X.509").generateCertPath(path);
        PKIXParameters params = new PKIXParameters(anchors);
        params.setRevocationEnabled(false); // revocation data for an expired cert is no longer published
        params.setDate(when);
        CertPathValidator.getInstance("PKIX").validate(certPath, params);
    }

    private boolean isAnchor(X509Certificate cert) {
        return anchors.stream().anyMatch(a -> a.getTrustedCert().equals(cert));
    }

    private static List<String> dnsNames(X509Certificate cert) throws CertificateParsingException {
        List<String> names = new ArrayList<>();
        Collection<List<?>> sans = cert.getSubjectAlternativeNames();
        if (sans != null) {
            for (List<?> san : sans) {
                if (san.size() >= 2 && Integer.valueOf(SAN_DNS_NAME).equals(san.get(0))) {
                    names.add(String.valueOf(san.get(1)));
                }
            }
        }
        return names;
    }

    /** Exact match, or a single-label wildcard like *.example.com. */
    static boolean hostMatches(List<String> certNames, String host) {
        String h = host.toLowerCase(Locale.ROOT);
        for (String raw : certNames) {
            String n = raw.toLowerCase(Locale.ROOT);
            if (n.equals(h)) return true;
            if (n.startsWith("*.")) {
                String suffix = n.substring(1);                 // ".example.com"
                int dot = h.indexOf('.');
                if (dot > 0 && h.substring(dot).equals(suffix)) return true;
            }
        }
        return false;
    }

    private static boolean allowsServerAuth(X509Certificate cert) throws CertificateParsingException {
        List<String> eku = cert.getExtendedKeyUsage();
        return eku == null || eku.contains(SERVER_AUTH_OID) || eku.contains("2.5.29.37.0");
    }

    /* ---------- client side is never used; keep the default behaviour ---------- */

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
            throws CertificateException {
        delegate.checkClientTrusted(chain, authType, engine);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket)
            throws CertificateException {
        delegate.checkClientTrusted(chain, authType, socket);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
        delegate.checkClientTrusted(chain, authType);
    }

    @Override
    public X509Certificate[] getAcceptedIssuers() {
        return delegate.getAcceptedIssuers();
    }
}
