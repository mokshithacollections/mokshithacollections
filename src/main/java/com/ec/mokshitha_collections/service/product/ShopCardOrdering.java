package com.ec.mokshitha_collections.service.product;

import java.util.ArrayList;
import java.util.List;

/**
 * Decides the order of variant cards on the shop grid: products in the
 * shopper's chosen sort order, with all colours of one product next to each
 * other (in-stock colours first, as given by the caller).
 *
 * <p>Example (Newest, products A then B, two colours each):
 * A-Red, A-Green, B-Red, B-Green.
 */
public final class ShopCardOrdering {

    private ShopCardOrdering() {}

    /**
     * One product in sorted order.
     *
     * @param productId  the product
     * @param variantIds its variants in display order; empty when the product
     *                   has no variants
     */
    public record Entry(Long productId, List<Long> variantIds) {}

    /** One card: a product and one of its variants (null for a variant-less product). */
    public record Pick(Long productId, Long variantId) {}

    public static List<Pick> order(List<Entry> sortedProducts) {
        List<Pick> out = new ArrayList<>();
        for (Entry e : sortedProducts) {
            if (e.variantIds().isEmpty()) {
                out.add(new Pick(e.productId(), null));
            } else {
                e.variantIds().forEach(v -> out.add(new Pick(e.productId(), v)));
            }
        }
        return out;
    }
}
