package com.ec.mokshitha_collections.service.impl;

import com.ec.mokshitha_collections.dto.category.CategoryResponse;
import com.ec.mokshitha_collections.dto.product.ProductDetailResponse;
import com.ec.mokshitha_collections.dto.product.ProductSummaryResponse;
import com.ec.mokshitha_collections.dto.product.ShopCardResponse;
import com.ec.mokshitha_collections.dto.product.VariantImageResponse;
import com.ec.mokshitha_collections.dto.product.VariantResponse;
import com.ec.mokshitha_collections.entity.Product;
import com.ec.mokshitha_collections.entity.ProductCategory;
import com.ec.mokshitha_collections.entity.ProductVariant;
import com.ec.mokshitha_collections.entity.ProductVariantImage;
import com.ec.mokshitha_collections.exception.ResourceNotFoundException;
import com.ec.mokshitha_collections.repository.ProductRepository;
import com.ec.mokshitha_collections.repository.ProductReviewRepository;
import com.ec.mokshitha_collections.repository.ProductVariantImageRepository;
import com.ec.mokshitha_collections.repository.ProductVariantRepository;
import com.ec.mokshitha_collections.service.ProductService;
import com.ec.mokshitha_collections.service.product.ProductSpecifications;
import com.ec.mokshitha_collections.service.product.ShopCardOrdering;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class ProductServiceImpl implements ProductService {

    private final ProductRepository productRepository;
    private final ProductVariantRepository variantRepository;
    private final ProductVariantImageRepository variantImageRepository;
    private final ProductReviewRepository reviewRepository;

    @Override
    @Transactional(readOnly = true)
    public List<Product> getFeaturedProducts() {
        return productRepository.findTop4ByIsFeaturedTrueAndIsActiveTrueOrderByCreatedAtDesc();
    }

    @Override
    @Transactional(readOnly = true)
    public Page<ProductSummaryResponse> listProducts(Long categoryId,
                                                     String categorySlug,
                                                     BigDecimal minPrice,
                                                     BigDecimal maxPrice,
                                                     String search,
                                                     Boolean featured,
                                                     Pageable pageable) {
        return listProducts(categoryId, categorySlug, minPrice, maxPrice, search, featured, null, null, pageable);
    }

    @Override
    @Transactional(readOnly = true)
    public Page<ProductSummaryResponse> listProducts(Long categoryId,
                                                     String categorySlug,
                                                     BigDecimal minPrice,
                                                     BigDecimal maxPrice,
                                                     String search,
                                                     Boolean featured,
                                                     java.util.Set<Long> offerProductIds,
                                                     java.util.Set<Long> offerCategoryIds,
                                                     Pageable pageable) {
        Specification<Product> spec = Specification.allOf(
                ProductSpecifications.isActive(),
                ProductSpecifications.hasCategory(categoryId),
                ProductSpecifications.hasCategorySlug(categorySlug),
                ProductSpecifications.priceAtLeast(minPrice),
                ProductSpecifications.priceAtMost(maxPrice),
                ProductSpecifications.matches(search),
                ProductSpecifications.isFeatured(featured),
                ProductSpecifications.inOffer(offerProductIds, offerCategoryIds));

        Page<Product> page = productRepository.findAll(spec, pageable);

        // Enrich each card with its distinct-colour count in one extra query
        // (avoids N+1 lazy loads while listing).
        List<Long> ids = page.getContent().stream().map(Product::getProductId).toList();
        Map<Long, Integer> colorCounts = ids.isEmpty() ? Map.of()
                : variantRepository.countDistinctColorsByProductIds(ids).stream()
                    .collect(Collectors.toMap(r -> (Long) r[0], r -> ((Long) r[1]).intValue()));

        return page.map(p -> toSummary(p, colorCounts.getOrDefault(p.getProductId(), 0)));
    }

    /** Sort fields the shop dropdown offers; anything else falls back to Newest. */
    private static final Set<String> SHOP_SORT_FIELDS = Set.of("createdAt", "price", "name");
    private static final ZoneId SHOP_ZONE = ZoneId.of("Asia/Kolkata");

    @Override
    @Transactional(readOnly = true)
    public Page<ShopCardResponse> listShopCards(Long categoryId,
                                                String categorySlug,
                                                BigDecimal minPrice,
                                                BigDecimal maxPrice,
                                                String search,
                                                Set<Long> offerProductIds,
                                                Set<Long> offerCategoryIds,
                                                String sort,
                                                int page,
                                                int size) {
        Specification<Product> spec = Specification.allOf(
                ProductSpecifications.isActive(),
                ProductSpecifications.hasCategory(categoryId),
                ProductSpecifications.hasCategorySlug(categorySlug),
                ProductSpecifications.priceAtLeast(minPrice),
                ProductSpecifications.priceAtMost(maxPrice),
                ProductSpecifications.matches(search),
                ProductSpecifications.inOffer(offerProductIds, offerCategoryIds));

        // 1. Every matching product in the shopper's sort order. Cards are per
        //    variant, so paging happens after expanding, not in SQL. productId
        //    breaks ties so the order (and so each page) is repeatable.
        String field = "createdAt";
        Sort.Direction dir = Sort.Direction.DESC;
        if (sort != null) {
            String[] parts = sort.split(",", 2);
            if (SHOP_SORT_FIELDS.contains(parts[0].trim())) {
                field = parts[0].trim();
                dir = parts.length > 1 && parts[1].trim().equalsIgnoreCase("asc")
                        ? Sort.Direction.ASC : Sort.Direction.DESC;
            }
        }
        List<Product> products = productRepository.findAll(spec,
                Sort.by(dir, field).and(Sort.by(Sort.Direction.ASC, "productId")));
        if (products.isEmpty()) return Page.empty(PageRequest.of(Math.max(page, 0), size));

        // 2. All their variants in one query; in-stock colours lead each product.
        Map<Long, List<ProductVariant>> variantsByProduct = variantRepository
                .findByProductIdIn(products.stream().map(Product::getProductId).toList())
                .stream()
                .sorted(Comparator.comparing((ProductVariant v) -> !isInStock(v))
                        .thenComparing(ProductVariant::getVariantId))
                .collect(Collectors.groupingBy(v -> v.getProduct().getProductId(),
                        LinkedHashMap::new, Collectors.toList()));

        // 3. Spread each product's colours apart (see ShopCardOrdering).
        final String sortField = field;
        List<ShopCardOrdering.Entry> entries = products.stream()
                .map(p -> new ShopCardOrdering.Entry(
                        p.getProductId(),
                        variantsByProduct.getOrDefault(p.getProductId(), List.of()).stream()
                                .map(ProductVariant::getVariantId).toList(),
                        switch (sortField) {
                            case "price" -> p.getPrice();
                            case "name" -> p.getName() == null ? "" : p.getName().trim().toLowerCase();
                            default -> "all"; // Newest: one group, fully interleaved
                        }))
                .toList();
        long daySeed = LocalDate.now(SHOP_ZONE).toEpochDay();
        List<ShopCardOrdering.Pick> ordered = ShopCardOrdering.order(entries, daySeed);

        // 4. Cut out the requested page and build only those cards.
        Pageable pageable = PageRequest.of(Math.max(page, 0), size);
        int from = (int) Math.min(pageable.getOffset(), ordered.size());
        int to = Math.min(from + size, ordered.size());
        List<ShopCardOrdering.Pick> slice = ordered.subList(from, to);

        List<Long> sliceVariantIds = slice.stream()
                .map(ShopCardOrdering.Pick::variantId).filter(Objects::nonNull).toList();
        Map<Long, String> imageByVariant = new HashMap<>();
        if (!sliceVariantIds.isEmpty()) {
            variantImageRepository.findByVariantIds(sliceVariantIds).forEach(img ->
                    imageByVariant.putIfAbsent(img.getVariant().getVariantId(), img.getImageUrl()));
        }

        Map<Long, Product> productById = products.stream()
                .collect(Collectors.toMap(Product::getProductId, p -> p));
        Map<Long, ProductVariant> variantById = variantsByProduct.values().stream()
                .flatMap(List::stream)
                .collect(Collectors.toMap(ProductVariant::getVariantId, v -> v));

        List<ShopCardResponse> cards = slice.stream().map(pick -> {
            Product p = productById.get(pick.productId());
            ProductVariant v = pick.variantId() == null ? null : variantById.get(pick.variantId());
            long colours = variantsByProduct.getOrDefault(p.getProductId(), List.of()).stream()
                    .map(x -> x.getColor() == null ? "" : x.getColor().trim().toLowerCase())
                    .distinct().count();
            return ShopCardResponse.builder()
                    .productId(p.getProductId())
                    .variantId(v == null ? null : v.getVariantId())
                    .name(p.getName())
                    .color(v == null ? null : v.getColor())
                    .size(v == null ? null : v.getSize())
                    .price(p.getPrice())
                    .discountPrice(p.getDiscountPrice())
                    .imageUrl(v != null && imageByVariant.containsKey(v.getVariantId())
                            ? imageByVariant.get(v.getVariantId()) : p.getImageUrl())
                    .isFeatured(p.getIsFeatured())
                    .isBestseller(p.getIsBestseller())
                    .isTrending(p.getIsTrending())
                    .inStock(v != null && isInStock(v))
                    .otherColorCount((int) Math.max(0, colours - 1))
                    .build();
        }).toList();

        return new PageImpl<>(cards, pageable, ordered.size());
    }

    private static boolean isInStock(ProductVariant v) {
        return v.getStockQuantity() != null && v.getStockQuantity() > 0;
    }

    @Override
    @Transactional(readOnly = true)
    public ProductDetailResponse getProductDetail(Long productId) {
        Product p = productRepository.findActiveByIdWithCategory(productId)
                .orElseThrow(() -> new ResourceNotFoundException("Product not found"));
        return buildDetail(p);
    }

    @Override
    @Transactional(readOnly = true)
    public ProductDetailResponse getProductDetailForAdmin(Long productId) {
        // Admins must be able to open deactivated products (e.g. to re-activate),
        // so this path skips the isActive filter the customer path applies.
        Product p = productRepository.findByIdWithCategory(productId)
                .orElseThrow(() -> new ResourceNotFoundException("Product not found"));
        return buildDetail(p);
    }

    private ProductDetailResponse buildDetail(Product p) {
        Long productId = p.getProductId();
        List<ProductVariant> variants = variantRepository.findByProductId(productId);
        List<ProductVariantImage> allImages = variantImageRepository.findByProductId(productId);
        Map<Long, List<VariantImageResponse>> imagesByVariant = allImages.stream()
                .collect(Collectors.groupingBy(
                        i -> i.getVariant().getVariantId(),
                        Collectors.mapping(ProductServiceImpl::toImageResponse, Collectors.toList())));

        List<VariantResponse> variantDtos = variants.stream()
                .map(v -> VariantResponse.builder()
                        .variantId(v.getVariantId())
                        .color(v.getColor())
                        .size(v.getSize())
                        .stockQuantity(v.getStockQuantity())
                        .skuVariant(v.getSkuVariant())
                        .images(imagesByVariant.getOrDefault(v.getVariantId(), List.of()))
                        .build())
                .toList();

        Double avg = reviewRepository.averageRatingForProduct(productId);
        long count = reviewRepository.countApprovedForProduct(productId);

        return ProductDetailResponse.builder()
                .productId(p.getProductId())
                .name(p.getName())
                .description(p.getDescription())
                .sku(p.getSku())
                .price(p.getPrice())
                .discountPrice(p.getDiscountPrice())
                .imageUrl(p.getImageUrl())
                .fabricType(p.getFabricType())
                .occasion(p.getOccasion())
                .isFeatured(p.getIsFeatured())
                .isBestseller(p.getIsBestseller())
                .isTrending(p.getIsTrending())
                .isActive(p.getIsActive())
                .createdAt(p.getCreatedAt())
                .category(toCategoryResponse(p.getCategory()))
                .variants(variantDtos)
                .averageRating(avg)
                .reviewCount(count)
                .build();
    }

    public static ProductSummaryResponse toSummary(Product p) {
        return toSummary(p, null);
    }

    public static ProductSummaryResponse toSummary(Product p, Integer colorCount) {
        ProductCategory c = p.getCategory();
        return ProductSummaryResponse.builder()
                .productId(p.getProductId())
                .name(p.getName())
                .sku(p.getSku())
                .price(p.getPrice())
                .discountPrice(p.getDiscountPrice())
                .imageUrl(p.getImageUrl())
                .categoryName(c != null ? c.getName() : null)
                .categorySlug(c != null ? c.getSlug() : null)
                .isFeatured(p.getIsFeatured())
                .isBestseller(p.getIsBestseller())
                .isTrending(p.getIsTrending())
                .isActive(p.getIsActive())
                .colorCount(colorCount)
                .build();
    }

    private static VariantImageResponse toImageResponse(ProductVariantImage img) {
        return VariantImageResponse.builder()
                .imageId(img.getImageId())
                .imageUrl(img.getImageUrl())
                .viewType(img.getViewType())
                .isPrimary(img.getIsPrimary())
                .build();
    }

    private static CategoryResponse toCategoryResponse(ProductCategory c) {
        if (c == null) return null;
        return CategoryResponse.builder()
                .categoryId(c.getCategoryId())
                .name(c.getName())
                .slug(c.getSlug())
                .description(c.getDescription())
                .parentId(c.getParent() != null ? c.getParent().getCategoryId() : null)
                .build();
    }
}
