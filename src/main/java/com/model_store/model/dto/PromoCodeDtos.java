package com.model_store.model.dto;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.model_store.model.base.PromoCode.Status;
import com.model_store.model.constant.Currency;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

public final class PromoCodeDtos {
    private PromoCodeDtos() {}

    public record CreateRequest(String code, Long sellerId, Currency currency,
                                BigDecimal minGoodsAmount, BigDecimal discountAmount, OffsetDateTime expiresAt) {}

    public record StatusRequest(Boolean enabled) {}

    public record AdminResponse(Long id, String code, Long sellerId, Currency currency,
                                @JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal minGoodsAmount,
                                @JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal discountAmount,
                                Instant expiresAt, boolean enabled, Status status) {}

    public record PreviewRequest(String code, List<PreviewItem> items) {}

    public record PreviewItem(Long productId, Integer count) {}

    public record PreviewResponse(String code, Long sellerId, Currency currency,
                                  @JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal eligibleGoodsAmount,
                                  @JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal discountAmount,
                                  List<PreviewLine> items, String quote) {}

    public record PreviewLine(Long productId, int count, Currency currency,
                              @JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal originalGoodsAmount,
                              @JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal discountAmount,
                              @JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal goodsAmount) {}

    public record OrderSnapshot(String code,
                                @JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal originalGoodsAmount,
                                @JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal discountAmount,
                                UUID checkoutId) {}
}
