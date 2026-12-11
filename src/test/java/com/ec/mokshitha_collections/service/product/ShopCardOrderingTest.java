package com.ec.mokshitha_collections.service.product;

import com.ec.mokshitha_collections.service.product.ShopCardOrdering.Entry;
import com.ec.mokshitha_collections.service.product.ShopCardOrdering.Pick;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ShopCardOrderingTest {

    private static Entry product(long id, long... variantIds) {
        return new Entry(id, java.util.Arrays.stream(variantIds).boxed().toList());
    }

    @Test
    void eachProductsColoursSitTogetherInSortOrder() {
        List<Entry> in = List.of(
                product(5, 51, 52),
                product(4, 41, 42, 43),
                product(3, 31));

        List<Long> variants = ShopCardOrdering.order(in).stream().map(Pick::variantId).toList();
        assertEquals(List.of(51L, 52L, 41L, 42L, 43L, 31L), variants);
    }

    @Test
    void productWithoutVariantsGetsOneCard() {
        List<Pick> out = ShopCardOrdering.order(List.of(product(1, 11), product(2), product(3, 31)));

        assertEquals(List.of(new Pick(1L, 11L), new Pick(2L, null), new Pick(3L, 31L)), out);
    }

    @Test
    void emptyCatalogueGivesNoCards() {
        assertTrue(ShopCardOrdering.order(List.of()).isEmpty());
    }
}
