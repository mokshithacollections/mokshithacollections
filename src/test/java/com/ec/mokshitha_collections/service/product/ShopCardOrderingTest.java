package com.ec.mokshitha_collections.service.product;

import com.ec.mokshitha_collections.service.product.ShopCardOrdering.Entry;
import com.ec.mokshitha_collections.service.product.ShopCardOrdering.Pick;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.HashSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ShopCardOrderingTest {

    private static Entry product(long id, Object sortKey, long... variantIds) {
        return new Entry(id, java.util.Arrays.stream(variantIds).boxed().toList(), sortKey);
    }

    private static List<Long> productSequence(List<Pick> picks) {
        return picks.stream().map(Pick::productId).toList();
    }

    @Test
    void everyVariantAppearsExactlyOnce() {
        List<Entry> in = List.of(
                product(1, "all", 11, 12, 13),
                product(2, "all", 21, 22),
                product(3, "all"));               // no variants → one fallback card
        List<Pick> out = ShopCardOrdering.order(in, 42);

        assertEquals(6, out.size());
        assertEquals(6, new HashSet<>(out).size());
        assertTrue(out.contains(new Pick(3L, null)));
    }

    @Test
    void firstRoundKeepsSortOrderSoNewestLead() {
        List<Entry> in = List.of(
                product(5, "all", 51, 52),
                product(4, "all", 41, 42),
                product(3, "all", 31, 32));
        List<Pick> out = ShopCardOrdering.order(in, 7);

        assertEquals(List.of(5L, 4L, 3L), productSequence(out).subList(0, 3));
        // Each product's first variant comes first.
        assertEquals(List.of(51L, 41L, 31L), out.subList(0, 3).stream().map(Pick::variantId).toList());
    }

    @Test
    void sameProductNeverBackToBackWhenItCanBeAvoided() {
        List<Entry> in = List.of(
                product(1, "all", 11, 12, 13, 14),
                product(2, "all", 21, 22, 23, 24),
                product(3, "all", 31, 32, 33, 34));
        for (long seed = 0; seed < 200; seed++) {
            List<Long> seq = productSequence(ShopCardOrdering.order(in, seed));
            for (int i = 1; i < seq.size(); i++) {
                assertNotEquals(seq.get(i - 1), seq.get(i), "seed " + seed + " gave " + seq);
            }
        }
    }

    @Test
    void sameSeedGivesSameOrderSoPagingIsStable() {
        List<Entry> in = List.of(
                product(1, "all", 11, 12, 13),
                product(2, "all", 21, 22, 23),
                product(3, "all", 31, 32, 33),
                product(4, "all", 41, 42, 43));
        assertEquals(ShopCardOrdering.order(in, 99), ShopCardOrdering.order(in, 99));
    }

    @Test
    void priceSortIsNeverBroken() {
        BigDecimal cheap = new BigDecimal("500"), dear = new BigDecimal("2500");
        List<Entry> in = List.of(
                product(1, cheap, 11, 12),
                product(2, cheap, 21, 22),
                product(3, dear, 31, 32));
        List<Long> seq = productSequence(ShopCardOrdering.order(in, 3));

        // Both cheap products' cards (interleaved) come before any dear card.
        assertEquals(List.of(1L, 2L), seq.subList(0, 2));
        assertTrue(seq.subList(0, 4).containsAll(List.of(1L, 2L)));
        assertEquals(List.of(3L, 3L), seq.subList(4, 6));
    }
}
