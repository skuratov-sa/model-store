package com.model_store.service.impl;

import com.model_store.exception.ApiErrors;
import com.model_store.model.base.PromoCode;
import com.model_store.model.constant.Currency;
import com.model_store.model.dto.PromoCodeDtos.AdminResponse;
import com.model_store.model.dto.PromoCodeDtos.CreateRequest;
import com.model_store.model.dto.PromoCodeDtos.StatusRequest;
import com.model_store.repository.ParticipantRepository;
import com.model_store.repository.PromoCodeRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Locale;
import java.util.regex.Pattern;

import static com.model_store.exception.constant.ErrorCode.*;

@Service
@RequiredArgsConstructor
public class PromoCodeService {
    public static final String HEADER = "X-Promo-Code";
    private static final Pattern CODE_FORMAT = Pattern.compile("[A-Z0-9_-]{1,64}");

    private final PromoCodeRepository codes;
    private final ParticipantRepository participants;

    public Mono<AdminResponse> create(CreateRequest request) {
        return Mono.defer(() -> {
            var promo = new PromoCode();
            promo.setCode(normalize(request.code()));
            promo.setSellerId(request.sellerId());
            promo.setCurrency(request.currency());
            promo.setMinGoodsAmount(amount(request.minGoodsAmount()));
            promo.setDiscountAmount(amount(request.discountAmount()));
            promo.setExpiresAt(request.expiresAt() == null ? null : request.expiresAt().toInstant());
            promo.setEnabled(true);
            if (promo.getSellerId() == null || promo.getSellerId() <= 0
                    || promo.getCurrency() == null || promo.getCurrency() == Currency.CREATE
                    || promo.getDiscountAmount().signum() == 0) {
                return Mono.error(ApiErrors.badRequest(PROMO_CODE_INVALID, "Укажите продавца, валюту и положительную скидку"));
            }
            return participants.existsById(promo.getSellerId()).flatMap(exists -> {
                if (!exists) return Mono.error(ApiErrors.notFound(PARTICIPANT_NOT_FOUND, "Продавец не найден"));
                if (promo.getExpiresAt() == null || !promo.getExpiresAt().isAfter(Instant.now())) {
                    return Mono.error(ApiErrors.badRequest(PROMO_CODE_INVALID, "Укажите срок действия промокода в будущем"));
                }
                return codes.save(promo).map(saved -> response(saved, Instant.now()));
            }).onErrorMap(DuplicateKeyException.class,
                    error -> ApiErrors.alreadyExist(PROMO_CODE_DUPLICATE, "Промокод уже существует"));
        });
    }

    public Flux<AdminResponse> list(Long sellerId, PromoCode.Status status, int page, int size) {
        if (page < 0 || size < 1 || size > 100) {
            return Flux.error(ApiErrors.badRequest(PROMO_CODE_INVALID, "Укажите page >= 0 и size от 1 до 100"));
        }
        return Flux.defer(() -> {
            Instant now = Instant.now();
            return codes.findVisible(sellerId, status == null ? null : status.name(), now, size, (long) page * size)
                    .map(promo -> response(promo, now));
        });
    }

    public Mono<AdminResponse> get(Long id) {
        return visible(codes.findByIdAndDeletedAtIsNull(id)).map(promo -> response(promo, Instant.now()));
    }

    @Transactional
    public Mono<AdminResponse> setStatus(Long id, StatusRequest request) {
        if (request.enabled() == null) {
            return Mono.error(ApiErrors.badRequest(PROMO_CODE_INVALID, "Укажите enabled"));
        }
        return visible(codes.findVisibleByIdForUpdate(id)).flatMap(promo -> {
            Instant now = Instant.now();
            if (request.enabled() && promo.statusAt(now) == PromoCode.Status.EXPIRED) {
                return Mono.error(ApiErrors.badRequest(PROMO_CODE_EXPIRED, "Срок действия промокода истёк"));
            }
            promo.setEnabled(request.enabled());
            return codes.save(promo).map(saved -> response(saved, now));
        });
    }

    @Transactional
    public Mono<Void> delete(Long id) {
        return visible(codes.findVisibleByIdForUpdate(id)).flatMap(promo -> {
            promo.setDeletedAt(Instant.now());
            return codes.save(promo);
        }).then();
    }

    Mono<PromoCode> forPurchase(String rawCode, boolean checkout) {
        return Mono.defer(() -> {
            String code = normalize(rawCode);
            return visible(checkout ? codes.findByCodeForCheckout(code) : codes.findByCode(code))
                    .flatMap(promo -> switch (promo.statusAt(Instant.now())) {
                        case DISABLED -> Mono.error(ApiErrors.badRequest(PROMO_CODE_DISABLED, "Промокод отключён"));
                        case EXPIRED -> Mono.error(ApiErrors.badRequest(PROMO_CODE_EXPIRED, "Срок действия промокода истёк"));
                        case ACTIVE -> Mono.just(promo);
                    });
        });
    }

    private static Mono<PromoCode> visible(Mono<PromoCode> lookup) {
        return lookup.filter(promo -> promo.getDeletedAt() == null)
                .switchIfEmpty(Mono.error(ApiErrors.notFound(PROMO_CODE_NOT_FOUND, "Промокод не найден")));
    }

    private static String normalize(String rawCode) {
        String code = rawCode == null ? "" : rawCode.strip().toUpperCase(Locale.ROOT);
        if (!CODE_FORMAT.matcher(code).matches()) {
            throw ApiErrors.badRequest(PROMO_CODE_INVALID, "Код должен содержать от 1 до 64 символов A–Z, 0–9, _ или -");
        }
        return code;
    }

    private static BigDecimal amount(BigDecimal value) {
        if (value == null || value.signum() < 0) {
            throw ApiErrors.badRequest(PROMO_CODE_INVALID, "Укажите неотрицательную денежную сумму");
        }
        BigDecimal normalized = value.stripTrailingZeros();
        if (normalized.scale() > 2 || (long) normalized.precision() - normalized.scale() > 17) {
            throw ApiErrors.badRequest(PROMO_CODE_INVALID, "Сумма должна помещаться в 17 целых и 2 дробных знака");
        }
        return normalized.setScale(2);
    }

    private static AdminResponse response(PromoCode promo, Instant now) {
        return new AdminResponse(promo.getId(), promo.getCode(), promo.getSellerId(), promo.getCurrency(),
                promo.getMinGoodsAmount(), promo.getDiscountAmount(), promo.getExpiresAt(),
                promo.isEnabled(), promo.statusAt(now));
    }
}
