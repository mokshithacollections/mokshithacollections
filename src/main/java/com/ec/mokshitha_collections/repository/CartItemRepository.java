package com.ec.mokshitha_collections.repository;

import com.ec.mokshitha_collections.entity.CartItem;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.util.List;
import java.util.Optional;

public interface CartItemRepository extends JpaRepository<CartItem, Long> {

    Optional<CartItem> findByCartCartIdAndVariantVariantId(Long cartId, Long variantId);

    /** Remove every cart line referencing any variant of a product (hard delete). */
    @Modifying
    @Query("""
            DELETE FROM CartItem ci
            WHERE ci.variant.variantId IN (SELECT v.variantId FROM ProductVariant v WHERE v.product.productId = :productId)
            """)
    void deleteByProductId(Long productId);

    /** Remove every cart line for one variant (variant delete). */
    @Modifying
    @Query("DELETE FROM CartItem ci WHERE ci.variant.variantId = :variantId")
    int deleteByVariantId(Long variantId);

    /** Remove the purchased variants from a user's cart after payment. A bulk
     *  DELETE (unlike removing entities) can't fail if a line is already gone —
     *  so it can never roll back the paid order it runs inside. */
    @Modifying
    @Query("""
            DELETE FROM CartItem ci
            WHERE ci.cart.cartId IN (SELECT c.cartId FROM UserCart c WHERE c.user.userId = :userId)
              AND ci.variant.variantId IN :variantIds
            """)
    int deleteByUserIdAndVariantIds(Long userId, java.util.Collection<Long> variantIds);

    long countByCartCartId(Long cartId);

    /** Returns the distinct product ids currently in this user's cart — used
     *  by GlobalModelAdvice so product cards can render "View Cart" instead
     *  of "Add to Cart" when the product is already in the cart. */
    @Query("""
            SELECT DISTINCT v.product.productId
            FROM CartItem ci
            JOIN ci.variant v
            JOIN ci.cart c
            WHERE c.user.userId = :userId
            """)
    List<Long> findProductIdsByUserId(Long userId);

    /** Variant ids currently in this user's cart — lets the product-detail page
     *  flip its button to "View Cart" for the exact variant that's in the cart. */
    @Query("""
            SELECT DISTINCT v.variantId
            FROM CartItem ci
            JOIN ci.variant v
            JOIN ci.cart c
            WHERE c.user.userId = :userId
            """)
    List<Long> findVariantIdsByUserId(Long userId);
}
