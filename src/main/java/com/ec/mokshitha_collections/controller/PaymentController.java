package com.ec.mokshitha_collections.controller;

import com.ec.mokshitha_collections.exception.ResourceNotFoundException;
import com.ec.mokshitha_collections.security.CustomUserDetails;
import com.ec.mokshitha_collections.service.payment.PaymentService;
import com.ec.mokshitha_collections.service.payment.RazorpayClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.json.JsonParserFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/payments")
@RequiredArgsConstructor
@Slf4j
public class PaymentController {

    private final PaymentService paymentService;
    private final RazorpayClient razorpay;

    /**
     * Reserve stock + open a Razorpay order; returns data to launch the widget.
     * Pass variantId (+ optional qty) for a "Buy Now" single-item checkout that
     * ignores the cart; omit them to check out the whole cart.
     */
    @PostMapping("/create")
    public ResponseEntity<Map<String, Object>> create(@RequestParam Long addressId,
                                                       @RequestParam(required = false) Long variantId,
                                                       @RequestParam(required = false) Integer qty,
                                                       @RequestParam(required = false) String offerCode,
                                                       @AuthenticationPrincipal CustomUserDetails principal) {
        return ResponseEntity.ok(
                paymentService.createPayment(principal.getUserId(), addressId, variantId, qty, offerCode));
    }

    /** Browser callback after a successful payment — verify signature, then confirm. */
    @PostMapping("/verify")
    public ResponseEntity<Map<String, Object>> verify(
            @RequestParam("razorpay_order_id") String orderId,
            @RequestParam("razorpay_payment_id") String paymentId,
            @RequestParam("razorpay_signature") String signature,
            @AuthenticationPrincipal CustomUserDetails principal) {

        if (!razorpay.verifyPaymentSignature(orderId, paymentId, signature)) {
            return ResponseEntity.badRequest()
                    .body(Map.of("status", "error", "message", "Payment verification failed"));
        }
        Long createdOrderId = paymentService.confirm(orderId, paymentId);
        return ResponseEntity.ok(Map.of("status", "success", "orderId", createdOrderId));
    }

    /**
     * The customer closed / timed out the Razorpay widget. Frees the reserved
     * stock early — but only after Razorpay confirms the order wasn't paid (a UPI
     * payment can complete in the customer's app after the widget closed; then
     * the order is created instead). Only the checkout's owner can cancel it.
     */
    @PostMapping("/cancel")
    public ResponseEntity<Map<String, Object>> cancel(@RequestParam("razorpay_order_id") String orderId,
                                                      @AuthenticationPrincipal CustomUserDetails principal) {
        paymentService.cancel(orderId, principal.getUserId());
        return ResponseEntity.ok(Map.of("status", "ok"));
    }

    /**
     * Razorpay server-to-server webhook (configure it in the Razorpay dashboard).
     * The reliable source of truth — confirms even if the browser never returns.
     * Must be CSRF-exempt and public; we verify the HMAC signature instead.
     */
    @PostMapping("/webhook")
    public ResponseEntity<String> webhook(@RequestBody String rawBody,
                                          @RequestHeader(value = "X-Razorpay-Signature", required = false) String signature) {
        if (!razorpay.verifyWebhookSignature(rawBody, signature)) {
            log.warn("Razorpay webhook with invalid/missing signature ignored");
            return ResponseEntity.badRequest().body("invalid signature");
        }
        Map<String, Object> root;
        try {
            root = JsonParserFactory.getJsonParser().parseMap(rawBody);
        } catch (Exception e) {
            log.warn("Unparseable Razorpay webhook body ignored");
            return ResponseEntity.ok("ok");   // retrying the same bytes can't help
        }
        String event = str(root.get("event"));
        if ("payment.captured".equals(event) || "order.paid".equals(event)) {
            String orderId = str(nav(root, "payload", "payment", "entity", "order_id"));
            String paymentId = str(nav(root, "payload", "payment", "entity", "id"));
            if (orderId == null) {
                orderId = str(nav(root, "payload", "order", "entity", "id"));
            }
            if (orderId != null) {
                try {
                    paymentService.confirm(orderId, paymentId);
                } catch (ResourceNotFoundException e) {
                    // Not one of our checkouts (e.g. another environment sharing the
                    // Razorpay account) — acknowledge so Razorpay doesn't keep retrying.
                    log.warn("Razorpay webhook for unknown order {} ignored", orderId);
                } catch (Exception e) {
                    // A paid order failed to save. Answer 500 so Razorpay RETRIES
                    // the webhook (it does, with backoff, for ~24h) instead of
                    // treating it as delivered and the order being lost.
                    log.error("Failed to create order for paid Razorpay order {} (payment {}) — Razorpay will retry",
                            orderId, paymentId, e);
                    return ResponseEntity.internalServerError().body("retry");
                }
            }
        } else if ("payment.failed".equals(event)) {
            // Deliberately NOT releasing the hold: Razorpay lets the customer retry
            // on the same order (e.g. UPI fails, then card succeeds). Freeing stock
            // here made that successful retry hit an "expired" checkout. Abandoned
            // holds are freed by the expiry sweep after checking with Razorpay.
            log.info("Razorpay payment attempt failed for order {}",
                    str(nav(root, "payload", "payment", "entity", "order_id")));
        }
        return ResponseEntity.ok("ok");
    }

    /** Safely walk nested JSON maps produced by Spring Boot's JsonParser. */
    private static Object nav(Object node, String... keys) {
        Object cur = node;
        for (String k : keys) {
            if (!(cur instanceof Map<?, ?> m)) return null;
            cur = m.get(k);
        }
        return cur;
    }

    private static String str(Object o) {
        return o == null ? null : o.toString();
    }
}
