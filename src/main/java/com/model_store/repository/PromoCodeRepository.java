package com.model_store.repository;

import com.model_store.model.base.PromoCode;
import org.springframework.data.r2dbc.repository.Query;
import org.springframework.data.repository.reactive.ReactiveCrudRepository;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;

public interface PromoCodeRepository extends ReactiveCrudRepository<PromoCode, Long> {
    Mono<PromoCode> findByCode(String code);

    Mono<PromoCode> findByIdAndDeletedAtIsNull(Long id);

    @Query("SELECT * FROM promo_code WHERE code = :code FOR SHARE")
    Mono<PromoCode> findByCodeForCheckout(String code);

    @Query("SELECT * FROM promo_code WHERE id = :id AND deleted_at IS NULL FOR UPDATE")
    Mono<PromoCode> findVisibleByIdForUpdate(Long id);

    @Query("""
            SELECT * FROM promo_code
            WHERE deleted_at IS NULL
                AND (CAST(:sellerId AS bigint) IS NULL OR seller_id = :sellerId)
                AND (CAST(:status AS text) IS NULL OR :status = CASE
                    WHEN expires_at <= :now THEN 'EXPIRED'
                    WHEN enabled THEN 'ACTIVE'
                    ELSE 'DISABLED'
                END)
            ORDER BY id DESC
            LIMIT :size OFFSET :offset
            """)
    Flux<PromoCode> findVisible(Long sellerId, String status, Instant now, int size, long offset);
}
