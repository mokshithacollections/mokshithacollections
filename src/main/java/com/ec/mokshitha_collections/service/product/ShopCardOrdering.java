package com.ec.mokshitha_collections.service.product;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Random;

/**
 * Decides the order of variant cards on the shop grid so that colours of the
 * same product are spread out instead of appearing back to back.
 *
 * <p>Products arrive already sorted by the shopper's chosen sort. They are split
 * into "tie groups" of products sharing the same sort key. With Newest that is
 * one group holding everything. With Price or Name it is products with the same
 * price or name, so the chosen order is never broken. Inside each group the
 * cards are dealt round by round: every product's 1st variant, then every
 * product's 2nd variant, and so on.
 *
 * <ul>
 *   <li>Round 1 keeps the sorted order, so e.g. the newest products still lead.</li>
 *   <li>Later rounds are shuffled with {@code seed}, so the grid feels mixed.
 *       The caller passes a seed that changes daily: the order is stable while
 *       someone pages through the shop, and refreshes the next day.</li>
 *   <li>If a round would start with the product that just ended the previous
 *       round, its first two cards are swapped to avoid a back-to-back pair.</li>
 * </ul>
 *
 * Back-to-back cards of one product only remain when nothing else is left to
 * put between them, e.g. one product has many more colours than the rest.
 */
public final class ShopCardOrdering {

    private ShopCardOrdering() {}

    /**
     * One product in sorted order.
     *
     * @param productId  the product
     * @param variantIds its variants in display priority (in-stock first); empty
     *                   when the product has no variants
     * @param sortKey    products with equal keys form one tie group; adjacent
     *                   products only, since the input is already sorted
     */
    public record Entry(Long productId, List<Long> variantIds, Object sortKey) {}

    /** One card: a product and one of its variants (null for a variant-less product). */
    public record Pick(Long productId, Long variantId) {}

    public static List<Pick> order(List<Entry> sortedProducts, long seed) {
        List<Pick> out = new ArrayList<>();
        int groupIndex = 0;
        int i = 0;
        while (i < sortedProducts.size()) {
            int j = i + 1;
            while (j < sortedProducts.size()
                    && Objects.equals(sortedProducts.get(j).sortKey(), sortedProducts.get(i).sortKey())) {
                j++;
            }
            dealGroup(sortedProducts.subList(i, j), seed, groupIndex++, out);
            i = j;
        }
        return out;
    }

    private static void dealGroup(List<Entry> group, long seed, int groupIndex, List<Pick> out) {
        for (int round = 0; ; round++) {
            List<Pick> picks = new ArrayList<>();
            for (Entry e : group) {
                if (e.variantIds().isEmpty()) {
                    if (round == 0) picks.add(new Pick(e.productId(), null));
                } else if (round < e.variantIds().size()) {
                    picks.add(new Pick(e.productId(), e.variantIds().get(round)));
                }
            }
            if (picks.isEmpty()) return;

            if (round > 0) {
                // Distinct, repeatable stream per (day, group, round).
                long roundSeed = seed * 1_000_003L + groupIndex * 7_919L + round;
                Collections.shuffle(picks, new Random(roundSeed));
            }
            if (!out.isEmpty() && picks.size() > 1
                    && picks.get(0).productId().equals(out.get(out.size() - 1).productId())) {
                Collections.swap(picks, 0, 1);
            }
            out.addAll(picks);
        }
    }
}
