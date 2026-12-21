package com.ec.mokshitha_collections.service.payment;

import com.ec.mokshitha_collections.entity.*;
import com.ec.mokshitha_collections.exception.BadRequestException;
import com.ec.mokshitha_collections.exception.OutOfStockException;
import com.ec.mokshitha_collections.exception.ResourceNotFoundException;
import com.ec.mokshitha_collections.repository.*;
import com.ec.mokshitha_collections.service.EmailService;
import com.ec.mokshitha_collections.service.OfferService;
import com.ec.mokshitha_collections.service.OfferService.DiscountLine;
import com.ec.mokshitha_collections.service.OfferService.DiscountResult;
import com.ec.mokshitha_collections.service.OrderService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Razorpay "reserve-at-Pay" flow (Strategy A):
 *  - {@link #createPayment} reserves stock atomically, creates a Razorpay order,
 *    and stores a {@link PendingCheckout} snapshot. No real Order yet.
 *  - {@link #confirm} (called after browser/webhook signature checks) turns the
 *    snapshot into a paid Order, clears the cart, marks the hold CONFIRMED.
 *  - {@link #cancel} (widget closed) and {@link #releaseExpired} (scheduled
 *    sweep) free the stock — but only after Razorpay confirms nothing was paid;
 *    if it was, they create the order instead.
 *  - A payment that lands after its hold was freed still becomes an order
 *    (stock is re-taken). A paid order is never refused.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class PaymentService {

    private final UserCartRepository cartRepository;
    private final CartItemRepository cartItemRepository;
    private final UserRepository userRepository;
    private final AddressRepository addressRepository;
    private final ProductVariantRepository variantRepository;
    private final PendingCheckoutRepository pendingRepository;
    private final OrderRepository orderRepository;
    private final RazorpayClient razorpay;
    private final OrderService orderService;
    private final OfferService offerService;
    private final OfferRepository offerRepository;
    private final OfferRedemptionRepository offerRedemptionRepository;
    private final EmailService emailService;
    private final JdbcTemplate jdbc;
    private final PlatformTransactionManager txManager;

    @Value("${razorpay.currency:INR}")
    private String currency;

    @Value("${app.checkout.hold-minutes:15}")
    private int holdMinutes;

    /** Cart checkout: reserve every cart line and open a Razorpay order. */
    @Transactional
    public Map<String, Object> createPayment(Long userId, Long addressId) {
        return createPayment(userId, addressId, null, null, null);
    }

    /**
     * Opens a Razorpay order after reserving stock. When {@code buyNowVariantId}
     * is provided this is a single-item "Buy Now" checkout (the cart is ignored
     * and untouched); otherwise it reserves the whole cart. An optional
     * {@code offerCode} is re-validated and applied server-side; the browser's
     * idea of the discount is never trusted.
     */
    @Transactional
    public Map<String, Object> createPayment(Long userId, Long addressId,
                                             Long buyNowVariantId, Integer buyNowQty,
                                             String offerCode) {
        boolean buyNow = buyNowVariantId != null;
        List<DiscountLine> discountLines = new ArrayList<>();

        Address address = addressRepository.findById(addressId)
                .orElseThrow(() -> new ResourceNotFoundException("Address not found"));
        if (!address.getUser().getUserId().equals(userId)) {
            throw new AccessDeniedException("You do not own this address");
        }
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));

        BigDecimal subtotal = BigDecimal.ZERO;
        List<PendingCheckoutItem> snapshot = new ArrayList<>();

        if (buyNow) {
            // ----- Buy Now: a single selected variant -----
            int qty = (buyNowQty == null || buyNowQty < 1) ? 1 : buyNowQty;
            ProductVariant v = variantRepository.findById(buyNowVariantId)
                    .orElseThrow(() -> new ResourceNotFoundException("Variant no longer exists"));
            int stock = v.getStockQuantity() == null ? 0 : v.getStockQuantity();
            if (stock <= 0 || variantRepository.reserveStock(v.getVariantId(), qty) == 0) {
                throw new OutOfStockException(stock <= 0
                        ? v.getProduct().getName() + " is out of stock"
                        : "Only " + stock + " left of " + v.getProduct().getName()
                          + (v.getColor() != null ? " (" + v.getColor() + ")" : ""));
            }
            subtotal = addSnapshotItem(snapshot, v, qty);
            discountLines.add(OfferService.lineFor(v, qty));
        } else {
            // ----- Cart checkout: every in-stock line -----
            UserCart cart = cartRepository.findByUserIdWithItems(userId)
                    .orElseThrow(() -> new BadRequestException("Your cart is empty"));
            if (cart.getItems().isEmpty()) {
                throw new BadRequestException("Your cart is empty");
            }
            for (CartItem ci : cart.getItems()) {
                ProductVariant v = variantRepository.findById(ci.getVariant().getVariantId())
                        .orElseThrow(() -> new ResourceNotFoundException("Variant no longer exists"));
                int stock = v.getStockQuantity() == null ? 0 : v.getStockQuantity();
                if (stock <= 0) continue; // out of stock — dropped, same as the checkout view

                int qty = ci.getQuantity();
                if (variantRepository.reserveStock(v.getVariantId(), qty) == 0) {
                    throw new OutOfStockException("Only " + stock + " left of "
                            + v.getProduct().getName()
                            + (v.getColor() != null ? " (" + v.getColor() + ")" : ""));
                }
                subtotal = subtotal.add(addSnapshotItem(snapshot, v, qty));
                discountLines.add(OfferService.lineFor(v, qty));
            }
            if (snapshot.isEmpty()) {
                throw new BadRequestException("All items in your cart are out of stock");
            }
        }

        BigDecimal shipping = orderService.shippingFor(address, subtotal);

        // Re-validate + compute the coupon discount server-side (never trust the
        // browser's number). Item-scoped: only matching lines reduce the total.
        BigDecimal discount = BigDecimal.ZERO;
        String appliedCode = null;
        if (offerCode != null && !offerCode.isBlank()) {
            DiscountResult dr = offerService.computeDiscount(userId, offerCode, discountLines);
            // Hard per-customer-limit enforcement against the create→confirm race
            // (e.g. the same user checking out on two devices at once).
            enforcePerCustomerLimit(dr.offer(), userId);
            discount = dr.discountAmount();
            appliedCode = dr.offer().getCode();
        }

        BigDecimal total = subtotal.add(shipping).subtract(discount);
        if (total.signum() < 0) total = BigDecimal.ZERO; // safety: never charge negative
        long amountPaise = total.multiply(BigDecimal.valueOf(100)).longValueExact();

        String receipt = "rcpt_" + userId + "_" + (System.currentTimeMillis() % 100000000L);
        // Razorpay order is created AFTER the reserves; if it fails the whole
        // transaction rolls back and the reserved stock is restored.
        String razorpayOrderId = razorpay.createOrder(amountPaise, currency, receipt);

        PendingCheckout pending = PendingCheckout.builder()
                .userId(userId)
                .razorpayOrderId(razorpayOrderId)
                .subtotal(subtotal)
                .shippingFee(shipping)
                .totalAmount(total)
                .shippingAddress(AddressSnapshot.from(address))
                .paymentMethod(PaymentMethod.ONLINE)
                .status(PendingCheckoutStatus.HELD)
                .buyNow(buyNow)
                .offerCode(appliedCode)
                .discountAmount(discount.signum() > 0 ? discount : null)
                .expiresAt(LocalDateTime.now().plusMinutes(holdMinutes))
                .build();
        snapshot.forEach(it -> { it.setPendingCheckout(pending); pending.getItems().add(it); });
        pendingRepository.save(pending);

        return Map.of(
                "razorpayOrderId", razorpayOrderId,
                "razorpayKeyId", razorpay.getKeyId(),
                "amount", amountPaise,
                "currency", currency,
                "customerName", safe(user.getFirstName()) + " " + safe(user.getLastName()),
                "customerEmail", safe(user.getEmail()),
                "customerContact", safe(user.getPhone()));
    }

    /**
     * Finalises a paid checkout into a real Order. Called only after a verified
     * signature (browser callback or webhook), i.e. Razorpay has the money.
     * Idempotent: a repeat call for an already-confirmed checkout returns the
     * existing order id.
     */
    @Transactional
    public Long confirm(String razorpayOrderId, String razorpayPaymentId) {
        lockCheckout(razorpayOrderId);
        PendingCheckout pending = pendingRepository.findByRazorpayOrderId(razorpayOrderId)
                .orElseThrow(() -> new ResourceNotFoundException("Checkout session not found"));
        return confirmLocked(pending, razorpayPaymentId);
    }

    /**
     * Serializes everything that changes one checkout's state — confirm (browser
     * + webhook), cancel, and the expiry sweep. Without it they race: e.g. the
     * browser /verify and the webhook both INSERT an order (duplicate orders), or
     * a cancel frees the stock of a checkout that is being paid at that moment.
     * A tx-scoped Postgres advisory lock on the razorpay order id makes the
     * second caller wait for the first to commit and then see its result.
     * Released automatically on commit/rollback. Must run inside a transaction.
     */
    private void lockCheckout(String razorpayOrderId) {
        try {
            jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtext(?))", razorpayOrderId);
        } catch (Exception e) {
            log.warn("Advisory lock unavailable, checkout {} is not fully serialized: {}",
                    razorpayOrderId, e.getMessage());
        }
    }

    /** Creates the order for a checkout we hold the lock for. */
    private Long confirmLocked(PendingCheckout pending, String razorpayPaymentId) {
        String razorpayOrderId = pending.getRazorpayOrderId();

        if (pending.getStatus() == PendingCheckoutStatus.CONFIRMED) {
            // Already processed (e.g. webhook + browser both fired) — return the order.
            return orderRepository.findByRazorpayOrderId(razorpayOrderId)
                    .map(Order::getOrderId).orElse(null);
        }
        if (pending.getStatus() == PendingCheckoutStatus.RELEASED) {
            // The customer PAID, but the hold was already freed (widget closed,
            // timed out, or the hold expired before the payment landed — common
            // with UPI where the customer approves in their app minutes later).
            // The money is with us, so we must not refuse: take the stock again
            // and create the order. If something sold out meanwhile, still create
            // the order (never lose a paid order) and flag it loudly for the admin
            // to fulfil or refund.
            for (PendingCheckoutItem it : pending.getItems()) {
                if (variantRepository.reserveStock(it.getVariantId(), it.getQuantity()) == 0) {
                    log.error("PAID order for Razorpay order {} but variant {} ({} x{}) is no longer in stock"
                            + " — fulfil or refund manually", razorpayOrderId, it.getVariantId(),
                            it.getProductName(), it.getQuantity());
                }
            }
            log.warn("Late payment {} for released checkout {} — creating the order anyway",
                    razorpayPaymentId, razorpayOrderId);
        }

        Order order = Order.builder()
                .user(userRepository.getReferenceById(pending.getUserId()))
                .shippingAddress(pending.getShippingAddress())
                .subtotal(pending.getSubtotal())
                .shippingFee(pending.getShippingFee())
                .offerCode(pending.getOfferCode())
                .discountAmount(pending.getDiscountAmount())
                .totalAmount(pending.getTotalAmount())
                .paymentMethod(PaymentMethod.ONLINE)
                .paymentStatus(PaymentStatus.PAID)
                .status(OrderStatus.PLACED)
                .razorpayOrderId(razorpayOrderId)
                .razorpayPaymentId(razorpayPaymentId)
                .build();
        Set<Long> orderedVariantIds = new HashSet<>();
        for (PendingCheckoutItem pi : pending.getItems()) {
            OrderItem oi = OrderItem.builder()
                    .productId(pi.getProductId())
                    .productName(pi.getProductName())
                    .productImageUrl(pi.getProductImageUrl())
                    .variantId(pi.getVariantId())
                    .variantColor(pi.getVariantColor())
                    .variantSize(pi.getVariantSize())
                    .skuVariant(pi.getSkuVariant())
                    .unitPrice(pi.getUnitPrice())
                    .quantity(pi.getQuantity())
                    .lineTotal(pi.getLineTotal())
                    .build();
            oi.setOrder(order);
            order.getItems().add(oi);
            orderedVariantIds.add(pi.getVariantId());
        }
        Order saved = orderRepository.save(order);

        // Record the coupon usage (per-customer-limit + audit). Look the offer up
        // by code; if it was deleted in the meantime, skip the record but keep the
        // discount on the order.
        if (pending.getOfferCode() != null) {
            offerRepository.findByCodeIgnoreCase(pending.getOfferCode()).ifPresent(offer ->
                offerRedemptionRepository.save(OfferRedemption.builder()
                        .offerId(offer.getOfferId())
                        .userId(pending.getUserId())
                        .orderId(saved.getOrderId())
                        .code(pending.getOfferCode())
                        .discountAmount(pending.getDiscountAmount())
                        .build()));
        }

        // Remove the purchased lines from the cart (leave anything else) — but a
        // "Buy Now" checkout never used the cart, so leave it completely alone.
        // Bulk DELETE: can't throw if a line was already removed, so it can never
        // roll back this paid order.
        if (!Boolean.TRUE.equals(pending.getBuyNow()) && !orderedVariantIds.isEmpty()) {
            cartItemRepository.deleteByUserIdAndVariantIds(pending.getUserId(), orderedVariantIds);
        }

        pending.setStatus(PendingCheckoutStatus.CONFIRMED);
        pendingRepository.save(pending);

        // Order-placed email ONLY after the order is really committed. Sending it
        // inside the transaction meant a later failure rolled the order back while
        // the customer had already been told "we've received your order".
        userRepository.findById(pending.getUserId()).ifPresent(u -> {
            String to = u.getEmail(), name = u.getFirstName();
            String orderNumber = saved.getOrderNumber();
            BigDecimal total = saved.getTotalAmount();
            afterCommit(() -> emailService.sendOrderPlaced(to, name, orderNumber, total));
        });

        log.info("Order {} created for Razorpay order {} / payment {}",
                saved.getOrderNumber(), razorpayOrderId, razorpayPaymentId);
        return saved.getOrderId();
    }

    /** Runs the action after the current transaction commits (never on rollback). */
    private static void afterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }

    /**
     * The customer closed / timed out the Razorpay widget. Frees the stock only
     * if Razorpay confirms nothing was paid — with UPI the customer often pays in
     * their app AFTER the widget has closed. Only the checkout's owner may cancel.
     */
    public void cancel(String razorpayOrderId, Long userId) {
        settle(razorpayOrderId, userId, false);
    }

    /**
     * Sweeps expired holds every minute. Before freeing a hold it asks Razorpay
     * whether the order was actually paid: if so the order is created here, so a
     * payment whose browser callback AND webhook both got lost still becomes an
     * order (this is the safety net for "money received, no order").
     */
    @Scheduled(fixedDelay = 60_000)
    public void releaseExpired() {
        List<String> expired = pendingRepository
                .findByStatusAndExpiresAtBefore(PendingCheckoutStatus.HELD, LocalDateTime.now())
                .stream().map(PendingCheckout::getRazorpayOrderId).toList();
        for (String razorpayOrderId : expired) {
            try {
                settle(razorpayOrderId, null, true);
            } catch (Exception e) {
                log.error("Could not settle expired checkout {}", razorpayOrderId, e);
            }
        }
    }

    /** How long past expiry we keep a hold when Razorpay can't be reached. */
    private static final long UNKNOWN_GRACE_HOURS = 6;

    /**
     * Decides a HELD checkout's fate from Razorpay's answer: paid → create the
     * order; not paid → free the stock; can't tell yet → keep holding (the sweep
     * asks again next minute). The Razorpay call happens BEFORE the transaction,
     * so no DB lock is held while waiting on the network.
     */
    private void settle(String razorpayOrderId, Long requiredOwner, boolean fromSweep) {
        RazorpayClient.OrderPaymentCheck check = razorpay.checkOrderPayments(razorpayOrderId);
        new TransactionTemplate(txManager).executeWithoutResult(status -> {
            lockCheckout(razorpayOrderId);
            pendingRepository.findByRazorpayOrderId(razorpayOrderId)
                    .filter(p -> p.getStatus() == PendingCheckoutStatus.HELD)
                    .filter(p -> requiredOwner == null || requiredOwner.equals(p.getUserId()))
                    .ifPresent(p -> {
                        switch (check.state()) {
                            case CAPTURED -> {
                                log.warn("Checkout {} was paid ({}) but never confirmed — creating the order now",
                                        razorpayOrderId, check.paymentId());
                                confirmLocked(p, check.paymentId());
                            }
                            case NOT_PAID -> releasePending(p);
                            case AUTHORIZED -> log.info("Checkout {} has an authorised payment, waiting for capture",
                                    razorpayOrderId);
                            case UNKNOWN -> {
                                // Don't hold stock forever if Razorpay stays unreachable.
                                // Releasing is still safe: a payment that lands later is
                                // turned into an order by the RELEASED path in confirm.
                                if (fromSweep && p.getExpiresAt() != null && p.getExpiresAt()
                                        .isBefore(LocalDateTime.now().minusHours(UNKNOWN_GRACE_HOURS))) {
                                    releasePending(p);
                                }
                            }
                        }
                    });
        });
    }

    private void releasePending(PendingCheckout pending) {
        for (PendingCheckoutItem it : pending.getItems()) {
            variantRepository.releaseStock(it.getVariantId(), it.getQuantity());
        }
        pending.setStatus(PendingCheckoutStatus.RELEASED);
        pendingRepository.save(pending);
        log.info("Released reservation for Razorpay order {}", pending.getRazorpayOrderId());
    }

    /** Appends a snapshot line for a (already-reserved) variant; returns its line total. */
    private static BigDecimal addSnapshotItem(List<PendingCheckoutItem> snapshot, ProductVariant v, int qty) {
        Product p = v.getProduct();
        BigDecimal unitPrice = p.getDiscountPrice() != null ? p.getDiscountPrice() : p.getPrice();
        BigDecimal lineTotal = unitPrice.multiply(BigDecimal.valueOf(qty));
        snapshot.add(PendingCheckoutItem.builder()
                .productId(p.getProductId())
                .productName(p.getName())
                .productImageUrl(p.getImageUrl())
                .variantId(v.getVariantId())
                .variantColor(v.getColor())
                .variantSize(v.getSize())
                .skuVariant(v.getSkuVariant())
                .unitPrice(unitPrice)
                .quantity(qty)
                .lineTotal(lineTotal)
                .build());
        return lineTotal;
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }

    /**
     * Strictly enforces an offer's per-customer limit, closing the create→confirm
     * race where the same user checks out on two devices simultaneously.
     *
     * A Postgres transaction-scoped advisory lock keyed on (offer, user)
     * serializes concurrent checkouts for that pair, so the second one only runs
     * its count after the first has committed its HELD checkout. We count
     * confirmed redemptions PLUS still-held (not-yet-expired) checkouts that
     * already carry this offer — both are "uses in progress". The lock releases
     * automatically when this transaction commits or rolls back.
     */
    private void enforcePerCustomerLimit(Offer offer, Long userId) {
        Integer limit = offer.getPerCustomerLimit();
        if (limit == null) return;

        try {
            // numeric ids inlined safely; ::int picks the 2-key advisory-lock overload
            jdbc.execute("SELECT pg_advisory_xact_lock("
                    + offer.getOfferId() + "::int, " + userId + "::int)");
        } catch (Exception e) {
            // Non-Postgres / advisory locks unavailable — fall back to a best-effort
            // (unsynchronized) count check below rather than breaking checkout.
            log.warn("Advisory lock unavailable, per-customer-limit check is best-effort: {}", e.getMessage());
        }

        long confirmed = offerRedemptionRepository.countByOfferIdAndUserId(offer.getOfferId(), userId);
        long inFlight = pendingRepository.countByUserIdAndOfferCodeIgnoreCaseAndStatusAndExpiresAtAfter(
                userId, offer.getCode(), PendingCheckoutStatus.HELD, LocalDateTime.now());
        if (confirmed + inFlight >= limit) {
            throw new BadRequestException("You've already used this offer the maximum number of times.");
        }
    }
}
