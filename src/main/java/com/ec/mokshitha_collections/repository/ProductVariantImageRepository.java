package com.ec.mokshitha_collections.repository;

import com.ec.mokshitha_collections.entity.ProductVariantImage;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.util.Collection;
import java.util.List;

public interface ProductVariantImageRepository extends JpaRepository<ProductVariantImage, Long> {

    /** Images for a set of variants, primary first, so the first row seen per
     *  variant is the one to show on its shop card. */
    @Query("""
            SELECT i FROM ProductVariantImage i
            WHERE i.variant.variantId IN :variantIds
            ORDER BY i.isPrimary DESC, i.imageId ASC
            """)
    List<ProductVariantImage> findByVariantIds(Collection<Long> variantIds);

    /** All images for every variant of a given product, primary first. */
    @Query("""
            SELECT i FROM ProductVariantImage i
            WHERE i.variant.product.productId = :productId
            ORDER BY i.isPrimary DESC, i.imageId ASC
            """)
    List<ProductVariantImage> findByProductId(Long productId);

    List<ProductVariantImage> findByVariantVariantIdOrderByIsPrimaryDescImageIdAsc(Long variantId);

    /** Bulk-remove all image rows for a product's variants (hard delete). */
    @Modifying
    @Query("""
            DELETE FROM ProductVariantImage i
            WHERE i.variant.variantId IN (SELECT v.variantId FROM ProductVariant v WHERE v.product.productId = :productId)
            """)
    void deleteByProductId(Long productId);

    /** Just the file URLs of one variant's images — read before a variant delete
     *  without loading the entities into the persistence context. */
    @Query("SELECT i.imageUrl FROM ProductVariantImage i WHERE i.variant.variantId = :variantId")
    List<String> findImageUrlsByVariantId(Long variantId);

    /** Bulk-remove all image rows of one variant (variant delete). */
    @Modifying
    @Query("DELETE FROM ProductVariantImage i WHERE i.variant.variantId = :variantId")
    int deleteByVariantId(Long variantId);
}
