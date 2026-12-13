package com.model_store.service.impl;

import com.model_store.exception.ApiErrors;
import com.model_store.exception.constant.ErrorCode;
import com.model_store.model.base.Order;
import com.model_store.model.base.OrderCase;
import com.model_store.model.constant.ImageTag;
import com.model_store.model.constant.OrderStatus;
import com.model_store.model.constant.OrderCaseOutcome;
import com.model_store.model.constant.OrderCaseState;
import com.model_store.model.constant.ParticipantRole;
import com.model_store.model.dto.OrderCaseDetail;
import com.model_store.model.dto.OrderCaseSummary;
import com.model_store.repository.ImageRepository;
import com.model_store.repository.OrderCaseRepository;
import com.model_store.repository.OrderRepository;
import com.model_store.repository.ParticipantRepository;
import com.model_store.service.ImageService;
import lombok.RequiredArgsConstructor;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Set;

@Service
@RequiredArgsConstructor
public class OrderCaseService {
    private static final Set<OrderStatus> PAID = Set.of(OrderStatus.AWAITING_PREPAYMENT_APPROVAL,
            OrderStatus.AWAITING_PAYMENT, OrderStatus.AWAITING_PAYMENT_APPROVAL, OrderStatus.ASSEMBLING, OrderStatus.ON_THE_WAY);
    private static final Set<OrderStatus> UNPAID = Set.of(OrderStatus.AWAITING_PREPAYMENT,
            OrderStatus.AWAITING_PAYMENT);

    private final OrderRepository orders;
    private final OrderCaseRepository cases;
    private final ImageRepository images;
    private final ImageService imageService;
    private final OrderStockRestoration stockRestoration;
    private final ParticipantRepository participants;
    private final DatabaseClient db;

    @Transactional
    public Mono<Long> openDispute(Long orderId, Long participantId, String comment, List<Long> imageIds) {
        requireComment(comment);
        return requirePartyForUpdate(orderId, participantId)
                .flatMap(order -> ensureNoOpenCase(orderId).thenReturn(order))
                .filter(order -> PAID.contains(order.getStatus()) && (order.getImagePaymentProofId() != null
                        || (Set.of(OrderStatus.ASSEMBLING, OrderStatus.ON_THE_WAY).contains(order.getStatus())
                            && OrderTermsService.isFreeOrder(order))))
                .switchIfEmpty(invalidTransition())
                .flatMap(order -> transition(order, OrderStatus.DISPUTED, comment)
                        .then(createCase(order, "DISPUTE", participantId, comment, imageIds)));
    }

    @Transactional
    public Mono<Long> requestCancellation(Long orderId, Long participantId, String comment) {
        requireComment(comment);
        return requirePartyForUpdate(orderId, participantId)
                .flatMap(order -> ensureNoOpenCase(orderId).thenReturn(order))
                .filter(OrderCaseService::mayRequestCancellation)
                .switchIfEmpty(invalidTransition())
                .flatMap(order -> createCase(order, "CANCELLATION_REQUEST", participantId, comment, List.of()));
    }

    private static boolean mayRequestCancellation(Order order) {
        OrderStatus status = order.getStatus();
        if (status == OrderStatus.BOOKED && order.getPromoCheckoutId() != null
                || status == OrderStatus.ASSEMBLING && OrderTermsService.isFreeOrder(order)) {
            return true;
        }
        boolean paymentConfirmed = order.getConfirmedPaidAmount() != null
                && order.getConfirmedPaidAmount().signum() > 0;
        return paymentConfirmed && PAID.contains(status)
                || order.getImagePaymentProofId() == null && UNPAID.contains(status)
                && (!OrderTermsService.expectsPrepayment(order) || status == OrderStatus.AWAITING_PREPAYMENT);
    }

    @Transactional
    public Mono<Long> reportPaymentAfterCancellation(Long orderId, Long buyerId,
                                                     String comment, List<Long> imageIds) {
        requireComment(comment);
        return orders.findByIdForUpdate(orderId)
                .filter(order -> order.getCustomerId().equals(buyerId))
                .switchIfEmpty(invalid())
                .flatMap(order -> cases.findByOrderId(orderId)
                        .filter(c -> "PAYMENT_APPEAL".equals(c.getKind()))
                        .next()
                        .flatMap(existing -> OrderCaseService.<Long>paymentAppealExists())
                        .switchIfEmpty(Mono.defer(() -> order.getStatus() == OrderStatus.CANCELLED
                                ? cases.findOpenByOrderId(orderId)
                                .flatMap(existing -> OrderCaseService.<Long>alreadyOpen())
                                .switchIfEmpty(transition(order, OrderStatus.DISPUTED, comment)
                                        .then(createCase(order, "PAYMENT_APPEAL", buyerId, comment, imageIds)))
                                : invalidTransition())));
    }

    public Flux<OrderCaseSummary> list(OrderCaseState state, int limit, long offset) {
        if (state == null || limit < 1 || limit > 100 || offset < 0)
            return Flux.error(new IllegalArgumentException("Некорректные параметры списка обращений"));
        return cases.findQueue(state.name(), limit, offset)
                .concatMap(c -> orders.findById(c.getOrderId()).switchIfEmpty(invalid())
                        .map(order -> new OrderCaseSummary(c.getId(), c.getOrderId(), c.getKind(), c.getState(),
                                c.getOpenedBy(), c.getOpeningComment(), c.getCreatedAt(), order.getStatus())));
    }

    public Mono<OrderCaseDetail> adminDetail(Long caseId) {
        return cases.findById(caseId).switchIfEmpty(invalid()).flatMap(this::detail);
    }

    public Flux<OrderCaseDetail> orderCases(Long orderId, Long participantId) {
        return requireParty(orderId, participantId)
                .flatMapMany(order -> cases.findByOrderId(orderId).concatMap(this::detail));
    }

    @Transactional
    public Mono<Long> changeTelegramUrl(Long caseId, Long adminId, String url) {
        validateTelegramUrl(url);
        return requireAdmin(adminId).then(cases.findById(caseId))
                .switchIfEmpty(invalid())
                .flatMap(c -> c.getState() == OrderCaseState.OPEN ? Mono.just(c) : alreadyResolved())
                .flatMap(c -> cases.updateTelegramUrl(caseId, c.getVersion(), url)
                        .flatMap(updated -> updated == 1 ? Mono.just(caseId) : invalidTransition()));
    }

    @Transactional
    public Mono<Long> resolve(Long caseId, Long adminId, OrderCaseOutcome outcome, String comment) {
        requireComment(comment);
        if (outcome == null || outcome == OrderCaseOutcome.LEGACY) return invalidOutcome();
        return requireAdmin(adminId).then(cases.findById(caseId))
                .switchIfEmpty(invalid())
                .flatMap(c -> orders.findByIdForUpdate(c.getOrderId()).switchIfEmpty(invalid())
                        .flatMap(order -> cases.findById(caseId).switchIfEmpty(invalid())
                                .flatMap(current -> current.getState() == OrderCaseState.OPEN
                                        ? Mono.just(current) : alreadyResolved())
                                .flatMap(current -> resolutionTransition(current, order, outcome, comment)
                                        .then(cases.resolve(caseId, current.getVersion(), adminId, outcome.name(), comment))
                                        .flatMap(updated -> updated == 1 ? Mono.just(caseId)
                                                : invalidTransition()))));
    }

    private Mono<Void> resolutionTransition(OrderCase c, Order order, OrderCaseOutcome outcome, String comment) {
        if ("DISPUTE".equals(c.getKind())) {
            if (outcome == OrderCaseOutcome.SELLER && c.getPreviousOrderStatus() != OrderStatus.ON_THE_WAY)
                return invalidOutcome();
            if (outcome != OrderCaseOutcome.BUYER && outcome != OrderCaseOutcome.SELLER)
                return invalidOutcome();
            OrderStatus target = switch (outcome) {
                case BUYER -> OrderStatus.FAILED;
                case SELLER -> OrderStatus.COMPLETED;
                default -> throw new IllegalStateException("Непроверенный исход спора");
            };
            Mono<Void> transition = transition(order, OrderStatus.DISPUTED, target, comment);
            if (outcome == OrderCaseOutcome.BUYER && c.getPreviousOrderStatus() == OrderStatus.ASSEMBLING
                    && OrderTermsService.isFreeOrder(order)) {
                return transition.then(stockRestoration.restore(order));
            }
            return transition;
        }
        if ("PAYMENT_APPEAL".equals(c.getKind())) {
            if (outcome != OrderCaseOutcome.BUYER && outcome != OrderCaseOutcome.SELLER)
                return invalidOutcome();
            if (order.getStatus() != OrderStatus.DISPUTED) return invalidTransition();
            return transition(order, OrderStatus.DISPUTED, OrderStatus.CANCELLED, comment);
        }
        if ("CANCELLATION_REQUEST".equals(c.getKind())) {
            if (outcome == OrderCaseOutcome.REJECTED) {
                return order.getStatus() == OrderStatus.AWAITING_PAYMENT && OrderTermsService.isFullyCovered(order)
                        ? transition(order, OrderStatus.ASSEMBLING, comment) : Mono.empty();
            }
            if (outcome != OrderCaseOutcome.CANCELLED) return invalidOutcome();
            if (order.getStatus() != c.getPreviousOrderStatus()) return invalidTransition();
            return transition(order, OrderStatus.CANCELLED, comment)
                    .then(stockRestoration.restore(order));
        }
        return invalidOutcome();
    }

    private Mono<Void> transition(Order order, OrderStatus target, String comment) {
        return transition(order, order.getStatus(), target, comment);
    }

    private Mono<Void> transition(Order order, OrderStatus expected, OrderStatus target, String comment) {
        return orders.transition(order.getId(), expected.name(), target.name(), comment)
                .flatMap(updated -> updated == 1 ? Mono.<Void>empty() : invalidTransition());
    }

    private Mono<Long> createCase(Order order, String kind, Long participantId,
                                  String comment, List<Long> imageIds) {
        OrderCase c = new OrderCase();
        c.setOrderId(order.getId());
        c.setKind(kind);
        c.setState(OrderCaseState.OPEN);
        c.setOpenedBy(participantId);
        c.setOpeningComment(comment.trim());
        c.setPreviousOrderStatus(order.getStatus());
        c.setCreatedAt(Instant.now());
        return cases.save(c).flatMap(saved -> attachEvidence(saved.getId(), order.getId(), participantId, imageIds)
                .thenReturn(saved.getId()));
    }

    private Mono<Void> attachEvidence(Long caseId, Long orderId, Long participantId, List<Long> imageIds) {
        if (imageIds == null || imageIds.isEmpty()) return Mono.empty();
        List<Long> unique = imageIds.stream().distinct().toList();
        if (unique.size() != imageIds.size()) return invalid();
        return images.activateCaseEvidence(unique.toArray(Long[]::new), orderId, participantId)
                .flatMap(updated -> updated == unique.size() ? Flux.fromIterable(unique)
                        .concatMap(id -> db.sql("INSERT INTO order_case_image(case_id, image_id, uploaded_by) VALUES (:caseId, :imageId, :participantId)")
                                .bind("caseId", caseId).bind("imageId", id).bind("participantId", participantId)
                                .fetch().rowsUpdated())
                        .then() : invalid());
    }

    private Mono<OrderCaseDetail> detail(OrderCase c) {
        return orders.findById(c.getOrderId()).switchIfEmpty(invalid())
                .flatMap(order -> Mono.zip(
                        imageService.findActualImages(order.getId(), ImageTag.ORDER).collectList(),
                        db.sql("SELECT image_id FROM order_case_image WHERE case_id = :caseId ORDER BY image_id")
                                .bind("caseId", c.getId()).map((row, metadata) -> row.get("image_id", Long.class))
                                .all().collectList())
                        .map(t -> new OrderCaseDetail(c, order.getStatus(), order.getCustomerId(), order.getSellerId(),
                                order.getProductId(), order.getCount(), order.getTotalPrice(), order.getPrepaymentAmount(),
                                order.getProductCurrency(), order.getImagePaymentProofId(), t.getT1(), t.getT2())));
    }

    private Mono<Order> requireParty(Long orderId, Long participantId) {
        return orders.findById(orderId)
                .filter(order -> order.getSellerId().equals(participantId) || order.getCustomerId().equals(participantId))
                .switchIfEmpty(invalid());
    }

    private Mono<Order> requirePartyForUpdate(Long orderId, Long participantId) {
        return orders.findByIdForUpdate(orderId)
                .filter(order -> order.getSellerId().equals(participantId) || order.getCustomerId().equals(participantId))
                .switchIfEmpty(invalid());
    }

    private Mono<Void> ensureNoOpenCase(Long orderId) {
        return cases.findOpenByOrderId(orderId)
                .flatMap(existing -> OrderCaseService.<Void>alreadyOpen())
                .then();
    }

    private Mono<Void> requireAdmin(Long participantId) {
        return participants.findById(participantId)
                .filter(p -> p.getRole() == ParticipantRole.ADMIN)
                .switchIfEmpty(invalid())
                .then();
    }

    private static void requireComment(String comment) {
        if (comment == null || comment.isBlank()) throw new IllegalArgumentException("Укажите причину обращения");
    }

    private static void validateTelegramUrl(String url) {
        try {
            URI uri = URI.create(url);
            if (url.length() > 2048 || !"https".equalsIgnoreCase(uri.getScheme())
                    || !Set.of("t.me", "telegram.me").contains(uri.getHost()) || uri.getUserInfo() != null
                    || uri.getPath() == null || uri.getPath().isBlank() || "/".equals(uri.getPath()))
                throw new IllegalArgumentException("Укажите ссылку https://t.me/...");
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Укажите ссылку https://t.me/...");
        }
    }

    private static <T> Mono<T> invalid() {
        return Mono.error(new IllegalArgumentException("Операция недоступна для текущего состояния заказа или обращения"));
    }

    private static <T> Mono<T> alreadyOpen() {
        return Mono.error(ApiErrors.alreadyExist(ErrorCode.ORDER_CASE_ALREADY_OPEN,
                "По заказу уже открыто обращение"));
    }

    private static <T> Mono<T> paymentAppealExists() {
        return Mono.error(ApiErrors.alreadyExist(ErrorCode.PAYMENT_APPEAL_ALREADY_EXISTS,
                "Обращение по оплате уже создано"));
    }

    private static <T> Mono<T> alreadyResolved() {
        return Mono.error(ApiErrors.alreadyExist(ErrorCode.ORDER_CASE_ALREADY_RESOLVED,
                "Обращение уже завершено"));
    }

    private static <T> Mono<T> invalidTransition() {
        return Mono.error(ApiErrors.badRequest(ErrorCode.ORDER_CASE_INVALID_TRANSITION,
                "Операция недоступна для текущего состояния заказа или обращения"));
    }

    private static <T> Mono<T> invalidOutcome() {
        return Mono.error(ApiErrors.badRequest(ErrorCode.ORDER_CASE_INVALID_OUTCOME,
                "Недопустимый исход обращения"));
    }
}
