package com.model_store.model.base;

import com.model_store.model.constant.Currency;
import lombok.Data;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;

import java.math.BigDecimal;
import java.time.Instant;

@Data
@Table("promo_code")
public class PromoCode {
    @Id
    private Long id;
    private String code;
    private Long sellerId;
    private Currency currency;
    private BigDecimal minGoodsAmount;
    private BigDecimal discountAmount;
    private Instant expiresAt;
    private boolean enabled;
    private Instant deletedAt;

    public Status statusAt(Instant now) {
        if (!expiresAt.isAfter(now)) return Status.EXPIRED;
        return enabled ? Status.ACTIVE : Status.DISABLED;
    }

    public enum Status {
        ACTIVE, DISABLED, EXPIRED
    }
}
