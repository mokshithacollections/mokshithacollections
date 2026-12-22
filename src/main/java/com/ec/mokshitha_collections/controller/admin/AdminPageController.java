package com.ec.mokshitha_collections.controller.admin;

import com.ec.mokshitha_collections.dto.category.CategoryResponse;
import com.ec.mokshitha_collections.dto.product.ProductDetailResponse;
import com.ec.mokshitha_collections.entity.OrderStatus;
import com.ec.mokshitha_collections.entity.User;
import com.ec.mokshitha_collections.exception.ResourceNotFoundException;
import com.ec.mokshitha_collections.repository.OrderRepository;
import com.ec.mokshitha_collections.repository.ProductRepository;
import com.ec.mokshitha_collections.repository.ProductReviewRepository;
import com.ec.mokshitha_collections.repository.UserRepository;
import com.ec.mokshitha_collections.repository.UserWishlistRepository;
import com.ec.mokshitha_collections.entity.EnquiryStatus;
import com.ec.mokshitha_collections.service.EnquiryService;
import com.ec.mokshitha_collections.service.ProductService;
import com.ec.mokshitha_collections.service.admin.AdminCategoryService;
import com.ec.mokshitha_collections.service.admin.AdminOfferService;
import com.ec.mokshitha_collections.service.admin.AdminOrderService;
import com.ec.mokshitha_collections.service.admin.AdminProductService;
import com.ec.mokshitha_collections.service.admin.AdminReviewService;
import com.ec.mokshitha_collections.service.admin.AdminUserService;
import com.ec.mokshitha_collections.service.admin.VisitStatsService;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.Comparator;
import java.util.List;

/**
 * Server-rendered admin UI. All write operations are performed by the
 * existing /api/admin/** REST endpoints (called from per-page JS) — these
 * GET handlers only render the pages with the data they need.
 *
 * Gated by SecurityConfig: /admin/** requires hasRole("ADMIN").
 */
@Controller
@RequestMapping("/admin")
@RequiredArgsConstructor
public class AdminPageController {

    private final AdminProductService productService;
    private final AdminCategoryService categoryService;
    private final AdminOrderService orderService;
    private final AdminReviewService reviewService;
    private final AdminUserService userService;
    private final EnquiryService enquiryService;
    private final AdminOfferService offerService;
    private final VisitStatsService visitStatsService;

    private final ProductRepository productRepository;
    private final OrderRepository orderRepository;
    private final UserRepository userRepository;
    private final ProductReviewRepository reviewRepository;
    private final UserWishlistRepository userWishlistRepository;

    private final ProductService customerProductService;

    /* ---------- Dashboard ---------- */

    @GetMapping
    public String dashboard(Model model) {
        model.addAttribute("productCount", productRepository.count());
        model.addAttribute("orderCount", orderRepository.count());
        model.addAttribute("placedOrderCount", orderRepository.countByStatus(OrderStatus.PLACED));
        model.addAttribute("userCount", userRepository.count());
        model.addAttribute("pendingReviewCount",
                reviewRepository.findPending(PageRequest.of(0, 1)).getTotalElements());
        // Recent orders + recent products on the dashboard
        model.addAttribute("recentOrders",
                orderService.list(null, PageRequest.of(0, 5)).getContent());
        return "admin/dashboard";
    }

    /* ---------- Visitors ---------- */

    /**
     * Storefront visitor counts (admins excluded). range = today | yesterday |
     * week | month | custom (with from/to as yyyy-MM-dd).
     */
    @GetMapping("/visitors")
    public String visitors(@RequestParam(required = false) String range,
                           @RequestParam(required = false)
                           @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE) LocalDate from,
                           @RequestParam(required = false)
                           @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE) LocalDate to,
                           Model model) {
        VisitStatsService.Range r = visitStatsService.resolve(range, from, to);
        model.addAttribute("report", visitStatsService.report(r));
        model.addAttribute("today", visitStatsService.today());
        return "admin/visitors";
    }

    /* ---------- Products ---------- */

    @GetMapping("/products")
    public String products(@RequestParam(required = false) String search,
                           @RequestParam(required = false) Long group,
                           @RequestParam(defaultValue = "0") int page,
                           Model model) {
        // Filter tabs: "All" + every top-level category (Mokshitha Collections, Moksha
        // Studio, ...). A tab shows the group's own products and its sub-categories'.
        List<CategoryResponse> groups = categoryService.listAll().stream()
                .filter(c -> c.getParentId() == null)
                .sorted(Comparator.comparing(c -> c.getName().toLowerCase()))
                .toList();
        CategoryResponse selectedGroup = group == null ? null : groups.stream()
                .filter(g -> g.getCategoryId().equals(group)).findFirst().orElse(null);
        Long groupId = selectedGroup != null ? selectedGroup.getCategoryId() : null; // unknown id → All

        Pageable pageable = PageRequest.of(Math.max(page, 0), 20,
                Sort.by(Sort.Direction.DESC, "createdAt").and(Sort.by("productId")));
        model.addAttribute("products", productService.listAll(search, groupId, pageable));
        model.addAttribute("search", search);
        model.addAttribute("groups", groups);
        model.addAttribute("group", groupId);
        model.addAttribute("selectedGroup", selectedGroup);
        return "admin/products";
    }

    @GetMapping("/products/new")
    public String productNew(Model model) {
        model.addAttribute("categories", categoryService.listAll());
        model.addAttribute("product", null); // signals "new"
        return "admin/product-form";
    }

    @GetMapping("/products/{id}")
    public String productEdit(@PathVariable Long id, Model model) {
        ProductDetailResponse product = customerProductService.getProductDetailForAdmin(id);
        model.addAttribute("product", product);
        model.addAttribute("categories", categoryService.listAll());
        return "admin/product-form";
    }

    /* ---------- Categories ---------- */

    @GetMapping("/categories")
    public String categories(Model model) {
        model.addAttribute("categories", categoryService.listAll());
        return "admin/categories";
    }

    @GetMapping("/categories/new")
    public String categoryNew(Model model) {
        model.addAttribute("category", null);
        model.addAttribute("allCategories", categoryService.listAll());
        return "admin/category-form";
    }

    @GetMapping("/categories/{id}")
    public String categoryEdit(@PathVariable Long id, Model model) {
        model.addAttribute("category", categoryService.listAll().stream()
                .filter(c -> c.getCategoryId().equals(id))
                .findFirst().orElse(null));
        model.addAttribute("allCategories", categoryService.listAll());
        return "admin/category-form";
    }

    /* ---------- Orders ---------- */

    @GetMapping("/orders")
    public String orders(@RequestParam(required = false) OrderStatus status,
                         @RequestParam(required = false) String range,
                         @RequestParam(required = false) String from,
                         @RequestParam(required = false) String to,
                         @RequestParam(defaultValue = "0") int page,
                         Model model) {
        // Resolve the date window. Defaults to the last 7 days.
        LocalDate today = LocalDate.now();
        String active = (range == null || range.isBlank()) ? "last7" : range;
        LocalDate fromD;
        LocalDate toD;
        switch (active) {
            case "today"     -> { fromD = today;                 toD = today; }
            case "yesterday" -> { fromD = today.minusDays(1);    toD = today.minusDays(1); }
            case "month"     -> { fromD = today.withDayOfMonth(1); toD = today; }
            case "year"      -> { fromD = today.withDayOfYear(1);  toD = today; }
            case "custom"    -> {
                fromD = parseDateOr(from, today.minusDays(6));
                toD = parseDateOr(to, today);
                if (toD.isBefore(fromD)) { LocalDate t = fromD; fromD = toD; toD = t; }
            }
            default          -> { active = "last7"; fromD = today.minusDays(6); toD = today; }
        }
        LocalDateTime fromDt = fromD.atStartOfDay();
        LocalDateTime toDt = toD.atTime(LocalTime.MAX);

        Pageable pageable = PageRequest.of(page, 20);
        model.addAttribute("orders", orderService.list(status, fromDt, toDt, pageable));
        model.addAttribute("statusFilter", status);
        model.addAttribute("statuses", OrderStatus.values());
        model.addAttribute("range", active);
        model.addAttribute("customFrom", fromD.toString());
        model.addAttribute("customTo", toD.toString());
        return "admin/orders";
    }

    @GetMapping("/orders/{id}")
    public String orderDetail(@PathVariable Long id, Model model) {
        var order = orderService.getById(id);
        model.addAttribute("order", order);
        // variantId -> the variant's first/primary image, so each line shows the
        // ordered variant's image rather than the product hero.
        model.addAttribute("variantImages", orderService.variantImagesForOrder(order));
        model.addAttribute("statuses", OrderStatus.values());
        return "admin/order-detail";
    }

    /**
     * Print-friendly packing slip for the parcel. Designed for A5/A4 paper —
     * `window.print()` from the page strips the navigation and prints just
     * the slip.
     */
    @GetMapping("/orders/{id}/packing-slip")
    public String packingSlip(@PathVariable Long id, Model model) {
        model.addAttribute("order", orderService.getById(id));
        return "admin/packing-slip";
    }

    /** Parse an ISO date (yyyy-MM-dd) from the custom range inputs; fall back if blank/invalid. */
    private static LocalDate parseDateOr(String value, LocalDate fallback) {
        try {
            return (value == null || value.isBlank()) ? fallback : LocalDate.parse(value.trim());
        } catch (Exception e) {
            return fallback;
        }
    }

    /* ---------- Reviews ---------- */

    @GetMapping("/reviews")
    public String reviews(@RequestParam(defaultValue = "0") int page, Model model) {
        Pageable pageable = PageRequest.of(page, 20);
        model.addAttribute("reviews", reviewService.listPending(pageable));
        return "admin/reviews";
    }

    /* ---------- Enquiries (contact form) ---------- */

    @GetMapping("/enquiries")
    public String enquiries(@RequestParam(required = false) String status, Model model) {
        EnquiryStatus filter = null;
        if ("new".equalsIgnoreCase(status)) filter = EnquiryStatus.NEW;
        else if ("seen".equalsIgnoreCase(status)) filter = EnquiryStatus.SEEN;

        model.addAttribute("enquiries", enquiryService.list(filter));
        model.addAttribute("statusFilter", filter == null ? "all" : status.toLowerCase());
        model.addAttribute("countAll", enquiryService.countAll());
        model.addAttribute("countNew", enquiryService.countByStatus(EnquiryStatus.NEW));
        model.addAttribute("countSeen", enquiryService.countByStatus(EnquiryStatus.SEEN));
        return "admin/enquiries";
    }

    /* ---------- Offers ---------- */

    @GetMapping("/offers")
    public String offers(Model model) {
        model.addAttribute("offers", offerService.list());
        return "admin/offers";
    }

    @GetMapping("/offers/new")
    public String offerNew(Model model) {
        model.addAttribute("offer", null); // signals "new"
        model.addAttribute("allProducts", productService.listAllSummaries());
        model.addAttribute("allCategories", categoryService.listAll());
        return "admin/offer-form";
    }

    @GetMapping("/offers/{id}")
    public String offerEdit(@PathVariable Long id, Model model) {
        model.addAttribute("offer", offerService.getById(id));
        model.addAttribute("allProducts", productService.listAllSummaries());
        model.addAttribute("allCategories", categoryService.listAll());
        return "admin/offer-form";
    }

    /* ---------- Account (change password) ---------- */

    @GetMapping("/password")
    public String changePassword() {
        return "admin/change-password";
    }

    /* ---------- Users ---------- */

    @GetMapping("/users")
    public String users(@RequestParam(required = false) String search,
                        @RequestParam(defaultValue = "0") int page,
                        Model model) {
        Pageable pageable = PageRequest.of(page, 20, Sort.by(Sort.Direction.DESC, "createdAt"));
        model.addAttribute("users", userService.list(search, pageable));
        model.addAttribute("search", search);
        return "admin/users";
    }

    /**
     * Drill-down view for a single user: profile, stats, addresses, paged
     * orders, with the activate/promote actions inline so the admin can do
     * everything from one screen.
     */
    @GetMapping("/users/{id}")
    public String userDetail(@PathVariable("id") Long userId,
                             @RequestParam(name = "ordersPage", defaultValue = "0") int ordersPage,
                             Model model) {
        User userRow = userRepository.findByIdWithAddresses(userId)
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));

        // Go through the service so the transaction stays open long enough
        // for OrderService.toSummary's lazy `order.items` access to succeed.
        Pageable pageable = PageRequest.of(ordersPage, 10);
        var orders = orderService.listOrdersForUser(userId, pageable);

        model.addAttribute("u", userRow);
        model.addAttribute("orders", orders);
        model.addAttribute("totalOrders", orderRepository.countByUserUserId(userId));
        model.addAttribute("totalSpent",  orderRepository.sumTotalSpentByUserIdOrZero(userId));
        model.addAttribute("wishlistCount", userWishlistRepository.countByUserUserId(userId));
        return "admin/user-detail";
    }
}
