package com.ec.mokshitha_collections.config;

import com.ec.mokshitha_collections.security.CustomUserDetails;
import com.ec.mokshitha_collections.service.VisitTrackingService;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Counts storefront page views for the admin "Visitors" report.
 *
 * A request counts only if it is a GET that ends up rendering an HTML page
 * (200 + text/html) — so JSON APIs, redirects, errors, images and CSS are
 * never counted. Also skipped:
 *  - admins: while signed in as ADMIN, and afterwards on the same browser
 *    (an {@code mc_staff} cookie remembers it; the browser's earlier guest
 *    visits are deleted at that point too);
 *  - bots, crawlers, link previews (WhatsApp/Facebook…), monitoring pings;
 *  - browser prefetches.
 *
 * Each browser gets a random id in the {@code mc_vid} cookie (HttpOnly, 1 year)
 * so we can count unique visitors. Nothing personal is stored.
 *
 * Registered in WebMvcConfig with /admin/**, /api/** and static paths excluded.
 */
@Component
@RequiredArgsConstructor
public class VisitTrackingInterceptor implements HandlerInterceptor {

    static final String VISITOR_COOKIE = "mc_vid";
    static final String STAFF_COOKIE = "mc_staff";
    private static final String ATTR_VISITOR = VisitTrackingInterceptor.class.getName() + ".vid";
    private static final String ATTR_USER = VisitTrackingInterceptor.class.getName() + ".uid";
    private static final Duration COOKIE_AGE = Duration.ofDays(365);

    private static final Pattern UUID_SHAPE =
            Pattern.compile("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$");
    private static final Pattern BOT = Pattern.compile(
            "(?i)bot|crawl|spider|slurp|preview|facebookexternalhit|whatsapp|telegram|skype|"
            + "curl|wget|python|java/|okhttp|go-http|axios|node-fetch|postman|headless|"
            + "lighthouse|pingdom|uptime|monitor|render/");

    private final VisitTrackingService tracker;

    @Value("${app.analytics.zone:Asia/Kolkata}")
    private String zone;

    @Override
    public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler) {
        if (!"GET".equals(req.getMethod()) || isPrefetch(req) || isBot(req)) return true;

        String visitorId = cookie(req, VISITOR_COOKIE);
        boolean staffBrowser = "1".equals(cookie(req, STAFF_COOKIE));

        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (isAdmin(auth)) {
            if (!staffBrowser) {
                setCookie(req, res, STAFF_COOKIE, "1");
                if (visitorId != null) tracker.forgetVisitor(visitorId);
            }
            return true;
        }
        if (staffBrowser) return true;

        if (visitorId == null || !UUID_SHAPE.matcher(visitorId).matches()) {
            visitorId = UUID.randomUUID().toString();
            setCookie(req, res, VISITOR_COOKIE, visitorId);
        }
        req.setAttribute(ATTR_VISITOR, visitorId);
        if (auth != null && auth.getPrincipal() instanceof CustomUserDetails u) {
            req.setAttribute(ATTR_USER, u.getUserId());
        }
        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest req, HttpServletResponse res, Object handler, Exception ex) {
        String visitorId = (String) req.getAttribute(ATTR_VISITOR);
        if (visitorId == null || ex != null || res.getStatus() != 200) return;
        String contentType = res.getContentType();
        if (contentType == null || !contentType.startsWith("text/html")) return;

        String path = req.getRequestURI().substring(req.getContextPath().length());
        tracker.record(visitorId, (Long) req.getAttribute(ATTR_USER), normalizePath(path),
                LocalDateTime.now(ZoneId.of(zone)));
    }

    /** "/" and "/home" are the same page; order ids are folded so
     *  "/orders/12/success" and "/orders/13/success" group together. */
    static String normalizePath(String path) {
        if (path == null) return "/home";
        int semi = path.indexOf(';');                 // strip ;jsessionid=...
        if (semi >= 0) path = path.substring(0, semi);
        path = path.replaceAll("/+$", "");
        if (path.isEmpty()) return "/home";
        path = path.replaceAll("^/orders/\\d+/", "/orders/*/");
        return path.length() > 255 ? path.substring(0, 255) : path;
    }

    static boolean isBotAgent(String userAgent) {
        return userAgent == null || userAgent.isBlank() || BOT.matcher(userAgent).find();
    }

    private static boolean isBot(HttpServletRequest req) {
        return isBotAgent(req.getHeader(HttpHeaders.USER_AGENT));
    }

    private static boolean isPrefetch(HttpServletRequest req) {
        String p = req.getHeader("Sec-Purpose");
        if (p == null) p = req.getHeader("Purpose");
        return p != null && p.toLowerCase().contains("prefetch");
    }

    private static boolean isAdmin(Authentication auth) {
        return auth != null && auth.isAuthenticated() && auth.getAuthorities().stream()
                .anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
    }

    private static String cookie(HttpServletRequest req, String name) {
        Cookie[] cookies = req.getCookies();
        if (cookies == null) return null;
        for (Cookie c : cookies) {
            if (name.equals(c.getName())) return c.getValue();
        }
        return null;
    }

    private static void setCookie(HttpServletRequest req, HttpServletResponse res, String name, String value) {
        res.addHeader(HttpHeaders.SET_COOKIE, ResponseCookie.from(name, value)
                .path("/")
                .maxAge(COOKIE_AGE)
                .httpOnly(true)
                .secure(req.isSecure())
                .sameSite("Lax")
                .build().toString());
    }
}
