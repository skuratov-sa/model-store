package com.model_store.service.impl;

import com.model_store.exception.ApiErrors;
import com.model_store.model.base.Product;
import com.model_store.model.base.PromoCode;
import com.model_store.model.dto.PromoCodeDtos.PreviewLine;
import com.model_store.model.dto.PromoCodeDtos.PreviewResponse;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.model_store.exception.constant.ErrorCode.*;

record PromoDiscount(PromoCode promo, BigDecimal eligibleGoodsAmount, Map<Long, BigDecimal> shares) {
    private static final BigDecimal ZERO = new BigDecimal("0.00");
    private static final BigDecimal CENT = new BigDecimal("0.01");

    record ProductLine(Product product, int count, BigDecimal goodsAmount) {}

    private record Remainder(Long productId, BigDecimal value) {}

    static PromoDiscount calculate(PromoCode promo, List<ProductLine> lines) {
        var eligible = lines.stream()
                .filter(line -> promo.getSellerId().equals(line.product().getParticipantId())
                        && promo.getCurrency() == line.product().getCurrency())
                .toList();
        if (eligible.isEmpty()) {
            throw ApiErrors.badRequest(PROMO_CODE_NOT_APPLICABLE, "Нет товаров продавца в валюте промокода");
        }

        BigDecimal base = eligible.stream().map(ProductLine::goodsAmount).reduce(ZERO, BigDecimal::add);
        if (base.compareTo(promo.getMinGoodsAmount()) < 0) {
            throw ApiErrors.badRequest(PROMO_CODE_MINIMUM_NOT_MET, "Сумма товаров продавца должна быть от "
                    + promo.getMinGoodsAmount().toPlainString() + " " + promo.getCurrency());
        }
        if (promo.getDiscountAmount().compareTo(base) >= 0) {
            throw ApiErrors.badRequest(PROMO_CODE_DISCOUNT_TOO_HIGH, "Скидка должна быть меньше суммы подходящих товаров");
        }

        Map<Long, BigDecimal> shares = new HashMap<>();
        List<Remainder> remainders = new ArrayList<>();
        BigDecimal discountCents = promo.getDiscountAmount().movePointRight(2);
        BigDecimal allocated = ZERO;
        for (ProductLine line : eligible) {
            Long productId = line.product().getId();
            BigDecimal[] division = line.goodsAmount().multiply(discountCents).divideAndRemainder(base);
            BigDecimal share = division[0].setScale(0).movePointLeft(2);
            shares.put(productId, share);
            allocated = allocated.add(share);
            remainders.add(new Remainder(productId, division[1]));
        }

        remainders.sort(Comparator.comparing(Remainder::value).reversed().thenComparing(Remainder::productId));
        int centsLeft = promo.getDiscountAmount().subtract(allocated).movePointRight(2).intValueExact();
        for (Remainder remainder : remainders.subList(0, centsLeft)) {
            shares.merge(remainder.productId(), CENT, BigDecimal::add);
        }
        return new PromoDiscount(promo, base, Map.copyOf(shares));
    }

    PreviewResponse preview(List<ProductLine> lines) {
        var items = lines.stream().map(line -> {
            Product product = line.product();
            BigDecimal amount = line.goodsAmount();
            BigDecimal share = shares.getOrDefault(product.getId(), ZERO);
            return new PreviewLine(product.getId(), line.count(), product.getCurrency(), amount, share, amount.subtract(share));
        }).toList();
        return new PreviewResponse(promo.getCode(), promo.getSellerId(), promo.getCurrency(),
                eligibleGoodsAmount, promo.getDiscountAmount(), items);
    }
}
