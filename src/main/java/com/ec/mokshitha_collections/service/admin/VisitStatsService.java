package com.ec.mokshitha_collections.service.admin;

import com.ec.mokshitha_collections.entity.Product;
import com.ec.mokshitha_collections.repository.ProductRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Builds the admin "Visitors" report from page_visits (admins are never
 * recorded, so every number here already excludes them).
 *
 * Ranges (all in the shop's time zone, app.analytics.zone):
 *  today, yesterday, week = last 7 days incl. today, month = last 30 days
 *  incl. today, custom = any from/to (max 366 days, never in the future).
 */
@Service
@RequiredArgsConstructor
public class VisitStatsService {

    private final JdbcTemplate jdbc;
    private final ProductRepository productRepository;

    @Value("${app.analytics.zone:Asia/Kolkata}")
    private String zone;

    private static final int MAX_DAYS = 366;
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMM");
    private static final DateTimeFormatter DAY_YEAR = DateTimeFormatter.ofPattern("d MMM yyyy");
    private static final DateTimeFormatter WEEKDAY_YEAR = DateTimeFormatter.ofPattern("EEE, d MMM yyyy");
    private static final Pattern PRODUCT_PATH = Pattern.compile("^/product-detail/(\\d+)$");

    public record Range(String key, LocalDate from, LocalDate to) {
        public boolean singleDay() { return from.equals(to); }
        public long days() { return ChronoUnit.DAYS.between(from, to) + 1; }
        public String label() {
            return singleDay() ? from.format(WEEKDAY_YEAR)
                    : from.format(from.getYear() == to.getYear() ? DAY : DAY_YEAR) + " – " + to.format(DAY_YEAR);
        }
    }

    public record Totals(long visitors, long pageViews, long customers, long guests) {
        public String pagesPerVisitor() {
            return visitors == 0 ? "0" : String.format("%.1f", (double) pageViews / visitors);
        }
    }

    /** One bar: a day, or an hour when the range is a single day. */
    public record Bucket(String label, String fullLabel, long visitors, long pageViews,
                         double heightPct, boolean showLabel) {}

    public record TopPage(String path, String label, long pageViews, long visitors) {}

    public record Report(Range range, Totals totals, List<Bucket> buckets, boolean hourly,
                         long axisMax, List<TopPage> topPages) {}

    public LocalDate today() {
        return LocalDate.now(ZoneId.of(zone));
    }

    /** Turns the page's query params into a concrete, safe date range. */
    public Range resolve(String key, LocalDate from, LocalDate to) {
        LocalDate today = today();
        String k = key == null ? "today" : key;
        return switch (k) {
            case "yesterday" -> new Range(k, today.minusDays(1), today.minusDays(1));
            case "week" -> new Range(k, today.minusDays(6), today);
            case "month" -> new Range(k, today.minusDays(29), today);
            case "custom" -> {
                LocalDate f = from != null ? from : today.minusDays(6);
                LocalDate t = to != null ? to : today;
                if (f.isAfter(t)) { LocalDate s = f; f = t; t = s; }
                if (t.isAfter(today)) t = today;
                if (f.isAfter(t)) f = t;
                if (ChronoUnit.DAYS.between(f, t) >= MAX_DAYS) f = t.minusDays(MAX_DAYS - 1);
                yield new Range(k, f, t);
            }
            default -> new Range("today", today, today);
        };
    }

    public Report report(Range r) {
        Timestamp start = Timestamp.valueOf(r.from().atStartOfDay());
        Timestamp end = Timestamp.valueOf(r.to().plusDays(1).atStartOfDay());
        String where = " FROM page_visits WHERE visited_at >= ? AND visited_at < ? ";

        Totals totals = jdbc.queryForObject(
                "SELECT count(*), count(DISTINCT visitor_id), count(DISTINCT user_id)," +
                " (SELECT count(*) FROM (SELECT 1" + where + "GROUP BY visitor_id HAVING count(user_id) = 0) g)" +
                where,
                (rs, i) -> new Totals(rs.getLong(2), rs.getLong(1), rs.getLong(3), rs.getLong(4)),
                start, end, start, end);

        boolean hourly = r.singleDay();
        String bucketExpr = hourly ? "CAST(EXTRACT(HOUR FROM visited_at) AS int)" : "CAST(visited_at AS date)";
        Map<Object, long[]> counts = new HashMap<>();
        jdbc.query("SELECT " + bucketExpr + " AS b, count(DISTINCT visitor_id), count(*)" + where + "GROUP BY 1",
                rs -> {
                    Object b = hourly ? (Object) rs.getInt(1) : rs.getDate(1).toLocalDate();
                    counts.put(b, new long[]{rs.getLong(2), rs.getLong(3)});
                }, start, end);

        List<Object> keys = new ArrayList<>();
        if (hourly) {
            for (int h = 0; h < 24; h++) keys.add(h);
        } else {
            for (LocalDate d = r.from(); !d.isAfter(r.to()); d = d.plusDays(1)) keys.add(d);
        }
        long peak = counts.values().stream().mapToLong(c -> c[0]).max().orElse(0);
        long axisMax = niceCeil(peak);
        int every = hourly ? 3 : Math.max(1, (int) Math.ceil(keys.size() / 10.0));

        List<Bucket> buckets = new ArrayList<>();
        for (int i = 0; i < keys.size(); i++) {
            Object key = keys.get(i);
            long[] c = counts.getOrDefault(key, new long[]{0, 0});
            String label, full;
            if (hourly) {
                int h = (Integer) key;
                label = hourLabel(h);
                full = hourLabel(h) + " – " + hourLabel((h + 1) % 24);
            } else {
                LocalDate d = (LocalDate) key;
                label = d.format(DAY);
                full = d.format(WEEKDAY_YEAR);
            }
            boolean show = i % every == 0;
            buckets.add(new Bucket(label, full, c[0], c[1],
                    axisMax == 0 ? 0 : 100.0 * c[0] / axisMax, show));
        }

        List<TopPage> top = jdbc.query(
                "SELECT path, count(*), count(DISTINCT visitor_id)" + where +
                "GROUP BY path ORDER BY count(*) DESC, path LIMIT 10",
                (rs, i) -> new TopPage(rs.getString(1), null, rs.getLong(2), rs.getLong(3)),
                start, end);

        return new Report(r, totals, buckets, hourly, axisMax, labelPages(top));
    }

    /** Friendly names: "Shop", "Product · Ganjam Cotton", … */
    private List<TopPage> labelPages(List<TopPage> pages) {
        Set<Long> productIds = new HashSet<>();
        for (TopPage p : pages) {
            Matcher m = PRODUCT_PATH.matcher(p.path());
            if (m.matches()) productIds.add(Long.parseLong(m.group(1)));
        }
        Map<Long, String> names = productIds.isEmpty() ? Map.of()
                : productRepository.findAllById(productIds).stream()
                    .collect(Collectors.toMap(Product::getProductId, Product::getName, (a, b) -> a));
        return pages.stream().map(p -> new TopPage(p.path(), pageLabel(p.path(), names::get),
                p.pageViews(), p.visitors())).toList();
    }

    static String pageLabel(String path, Function<Long, String> productName) {
        Matcher m = PRODUCT_PATH.matcher(path);
        if (m.matches()) {
            String name = productName.apply(Long.parseLong(m.group(1)));
            return "Product · " + (name != null ? name : "#" + m.group(1) + " (deleted)");
        }
        return switch (path) {
            case "/home" -> "Home";
            case "/shop" -> "Shop";
            case "/about" -> "About";
            case "/contact" -> "Contact";
            case "/cart" -> "Cart";
            case "/wishlist" -> "Wishlist";
            case "/checkout" -> "Checkout";
            case "/login_register" -> "Login / Register";
            case "/user_redirect" -> "My account (login page when signed out)";
            case "/forgot-password" -> "Forgot password";
            case "/orders/*/success" -> "Order placed (success page)";
            case "/orders/*/track" -> "Order tracking";
            default -> path;
        };
    }

    private static String hourLabel(int h) {
        int h12 = h % 12 == 0 ? 12 : h % 12;
        return h12 + (h < 12 ? " AM" : " PM");
    }

    /** Rounds the axis top up to an even 2/4/6/8/10 × 10ⁿ, so both gridlines
     *  (top and half-way) land on whole, round numbers. */
    static long niceCeil(long v) {
        if (v <= 0) return 0;
        if (v <= 4) return 4;
        long p = 1;
        while (p * 10 < v) p *= 10;
        for (long m : new long[]{2, 4, 6, 8, 10}) {
            if (m * p >= v) return m * p;
        }
        return 10 * p;
    }
}
