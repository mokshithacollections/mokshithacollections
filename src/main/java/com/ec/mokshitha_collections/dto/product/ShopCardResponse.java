package com.ec.mokshitha_collections.dto.product;

import lombok.Builder;
import lombok.Getter;

import java.math.BigDecimal;

/**
 * One card on the shop grid. The shop lists every variant (colour) of a product
 * as its own card, so a product with three colours yields three cards.
 *
 * A product that has no variants at all still gets a single card; its
 * {@code variantId} is then null and the card falls back to the product-level
 * cart/wishlist pickers.
 */
@Getter
@Builder
public class ShopCardResponse {
    private final Long productId;
    /** Null only for a product with no variants. */
    private final Long variantId;
    private final String name;
    private final String color;
    private final String size;
    private final BigDecimal price;
    private final BigDecimal discountPrice;
    /** The variant's primary image, or the product hero when the variant has none. */
    private final String imageUrl;
    private final Boolean isFeatured;
    private final Boolean isBestseller;
    private final Boolean isTrending;
    private final boolean inStock;
    /** How many other colours this product comes in (for "+N more colours"). */
    private final int otherColorCount;
    /** Product's category and its parent, so category-wide offers can be matched. */
    private final Long categoryId;
    private final Long parentCategoryId;
}
