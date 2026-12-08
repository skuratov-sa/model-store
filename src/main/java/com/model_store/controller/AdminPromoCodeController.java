package com.model_store.controller;

import com.model_store.exception.ApiErrors;
import com.model_store.exception.constant.ErrorCode;
import com.model_store.model.base.PromoCode;
import com.model_store.model.constant.ParticipantRole;
import com.model_store.model.constant.ParticipantStatus;
import com.model_store.model.dto.PromoCodeDtos.AdminResponse;
import com.model_store.model.dto.PromoCodeDtos.CreateRequest;
import com.model_store.model.dto.PromoCodeDtos.StatusRequest;
import com.model_store.repository.ParticipantRepository;
import com.model_store.service.JwtService;
import com.model_store.service.impl.PromoCodeService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@RestController
@RequiredArgsConstructor
@RequestMapping("/admin/promocodes")
public class AdminPromoCodeController {
    private final PromoCodeService codes;
    private final ParticipantRepository participants;
    private final JwtService jwt;

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Mono<AdminResponse> create(@RequestHeader("Authorization") String authorization,
                                      @RequestBody CreateRequest request) {
        return requireActiveAdmin(authorization).then(codes.create(request));
    }

    @GetMapping
    public Flux<AdminResponse> list(@RequestHeader("Authorization") String authorization,
                                    @RequestParam(required = false) Long sellerId,
                                    @RequestParam(required = false) PromoCode.Status status,
                                    @RequestParam(defaultValue = "0") int page,
                                    @RequestParam(defaultValue = "50") int size) {
        return requireActiveAdmin(authorization).thenMany(codes.list(sellerId, status, page, size));
    }

    @GetMapping("/{id}")
    public Mono<AdminResponse> get(@RequestHeader("Authorization") String authorization, @PathVariable Long id) {
        return requireActiveAdmin(authorization).then(codes.get(id));
    }

    @PatchMapping("/{id}/status")
    public Mono<AdminResponse> setStatus(@RequestHeader("Authorization") String authorization,
                                         @PathVariable Long id, @RequestBody StatusRequest request) {
        return requireActiveAdmin(authorization).then(codes.setStatus(id, request));
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public Mono<Void> delete(@RequestHeader("Authorization") String authorization, @PathVariable Long id) {
        return requireActiveAdmin(authorization).then(codes.delete(id));
    }

    private Mono<Void> requireActiveAdmin(String authorization) {
        return participants.findById(jwt.getIdByAccessToken(authorization))
                .filter(party -> party.getRole() == ParticipantRole.ADMIN && party.getStatus() == ParticipantStatus.ACTIVE)
                .switchIfEmpty(Mono.error(ApiErrors.forbidden(ErrorCode.ACCESS_DENIED, "Требуется действующий администратор")))
                .then();
    }
}
