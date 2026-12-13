package com.model_store.service.impl;

import com.model_store.model.CustomUserDetails;
import com.model_store.model.base.Image;
import com.model_store.model.base.Participant;
import com.model_store.model.base.Product;
import com.model_store.model.constant.*;
import com.model_store.model.dto.CreateOrderRequest;
import com.model_store.model.dto.OrderPaymentRequest;
import com.model_store.model.dto.OrderTermsRequest;
import com.model_store.model.dto.PromoCodeDtos.AdminResponse;
import com.model_store.model.dto.PromoCodeDtos.CreateRequest;
import com.model_store.model.dto.PromoCodeDtos.PreviewItem;
import com.model_store.model.dto.PromoCodeDtos.PreviewRequest;
import com.model_store.model.dto.PromoCodeDtos.PreviewResponse;
import com.model_store.model.dto.PromoCodeDtos.StatusRequest;
import com.model_store.repository.ImageRepository;
import com.model_store.repository.OrderRepository;
import com.model_store.repository.PromoCodeRepository;
import com.model_store.service.IntegrationTest;
import com.model_store.service.JwtService;
import com.model_store.service.OrderService.CheckoutOptions;
import com.model_store.scheduler.OrderExpirationScheduler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.http.HttpMethod;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@AutoConfigureWebTestClient
class PromoCodeIntegrationTest extends IntegrationTest {
    private static final String ADMIN_PATH = "/admin/promocodes";
    private static final String PREVIEW_PATH = "/order/promo/preview";
    private static final String BOOK_PATH = "/order/BOOKED";
    @Autowired WebTestClient client;
    @Autowired JwtService jwt;
    @Autowired OrderRepository orders;
    @Autowired PromoCodeRepository codes;
    @Autowired ImageRepository images;
    @Autowired OrderExpirationScheduler expiration;
    @Autowired DatabaseClient db;

    private Participant buyer;
    private Participant seller;
    private String adminToken;
    private String buyerToken;

    @BeforeEach
    void setUp() {
        buyer = party(ParticipantRole.USER);
        seller = party(ParticipantRole.USER);
        adminToken = token(party(ParticipantRole.ADMIN));
        buyerToken = token(buyer);
    }

    @Test
    void oneDiscountCoversEligibleOrdersAndSurvivesDeletion() {
        var first = product(seller, 1000f, Currency.RUB);
        var second = product(seller, 2500f, Currency.RUB);
        var otherSeller = product(party(ParticipantRole.USER), 3000f, Currency.RUB);
        var otherCurrency = product(seller, 500f, Currency.USD);
        var promo = create("4500.00", "500.00");
        var lines = List.of(first, first, second, otherSeller, otherCurrency);

        preview(promo.code().toLowerCase(java.util.Locale.ROOT), lines)
                .expectStatus().isOk().expectBody()
                .jsonPath("$.eligibleGoodsAmount").isEqualTo("4500.00")
                .jsonPath("$.discountAmount").isEqualTo("500.00")
                .jsonPath("$.items[0].count").isEqualTo(2)
                .jsonPath("$.items[0].discountAmount").isEqualTo("222.22")
                .jsonPath("$.items[1].discountAmount").isEqualTo("277.78")
                .jsonPath("$.items[2].discountAmount").isEqualTo("0.00")
                .jsonPath("$.items[3].discountAmount").isEqualTo("0.00");
        assertStock(first, 10);

        var ids = book(" " + promo.code() + " ", lines).expectStatus().isOk().expectBodyList(Long.class)
                .hasSize(4).returnResult().getResponseBody();
        assertThat(orders.findById(ids.get(0)).block().getGoodsAmount()).isEqualByComparingTo("1777.78");
        assertThat(orders.findById(ids.get(1)).block().getGoodsAmount()).isEqualByComparingTo("2222.22");
        assertThat(orders.findById(ids.get(2)).block().getPromoCode()).isNull();
        assertThat(orders.findById(ids.get(3)).block().getPromoCode()).isNull();
        assertStock(first, 8);

        client.delete().uri(ADMIN_PATH + "/" + promo.id()).headers(h -> h.setBearerAuth(adminToken))
                .exchange().expectStatus().isNoContent();
        for (String view : List.of("customer", "seller")) {
            client.get().uri("/order/" + view)
                    .headers(h -> h.setBearerAuth(view.equals("customer") ? buyerToken : token(seller)))
                    .exchange().expectStatus().isOk().expectBody()
                    .jsonPath("$[?(@.orderId == " + ids.getFirst() + ")].promotion.discountAmount")
                    .value(value -> assertThat(value).asList().containsExactly("222.22"));
        }
        client.get().uri(ADMIN_PATH + "/" + promo.id()).headers(h -> h.setBearerAuth(adminToken))
                .exchange().expectStatus().isNotFound();
        preview(promo.code(), lines).expectStatus().isNotFound();
    }

    @Test
    void checkoutRevalidatesPromotionAndKeepsStockOnErrors() {
        var product = product(seller, 1500f, Currency.RUB);
        var other = product(party(ParticipantRole.USER), 5000f, Currency.RUB);
        var promo = create("1500.00", "500.00");
        long orderCount = orders.count().block();

        preview(promo.code(), List.of(product)).expectStatus().isOk();
        setStatus(promo.id(), false).expectStatus().isOk().expectBody().jsonPath("$.status").isEqualTo("DISABLED");
        assertBookingError(promo.code(), List.of(product, other), 400, "PROMO_CODE_DISABLED");
        setStatus(promo.id(), true).expectStatus().isOk().expectBody().jsonPath("$.status").isEqualTo("ACTIVE");
        assertBookingError("UNKNOWN_" + promo.code(), List.of(product, other), 404, "PROMO_CODE_NOT_FOUND");
        assertBookingError(promo.code(), List.of(other), 400, "PROMO_CODE_NOT_APPLICABLE");
        assertBookingError(create("1500.01", "500").code(), List.of(product, other), 400, "PROMO_CODE_MINIMUM_NOT_MET");
        assertBookingError(create("0", "1500").code(), List.of(product, other), 400, "PROMO_CODE_DISCOUNT_TOO_HIGH");

        var expired = codes.findById(promo.id()).block();
        expired.setExpiresAt(Instant.now().minusSeconds(1));
        codes.save(expired).block();
        assertBookingError(promo.code(), List.of(product, other), 400, "PROMO_CODE_EXPIRED");
        setStatus(promo.id(), true).expectStatus().isBadRequest();
        client.get().uri(ADMIN_PATH + "?sellerId=" + seller.getId() + "&status=EXPIRED&page=0&size=1")
                .headers(h -> h.setBearerAuth(adminToken))
                .exchange().expectStatus().isOk().expectBody().jsonPath("$[0].id").isEqualTo(promo.id().intValue());
        assertThat(orders.count().block()).isEqualTo(orderCount);
        assertStock(product, 10);
        assertStock(other, 10);

        var valid = create("1", "1");
        var unavailable = product(party(ParticipantRole.USER), 500f, Currency.RUB);
        unavailable.setCount(0);
        productRepository.save(unavailable).block();
        assertBookingError(valid.code(), List.of(product, unavailable), 400, "OUT_OF_STOCK");
        assertThat(orders.count().block()).isEqualTo(orderCount);
        assertStock(product, 10);

        book(null, List.of(product)).expectStatus().isOk().expectBodyList(Long.class).hasSize(1);
        assertStock(product, 9);
    }

    @Test
    void adminRoutesRejectUsersAndReserveNormalizedCodes() {
        var promo = create("0", "1");
        for (HttpMethod method : List.of(HttpMethod.GET, HttpMethod.POST)) {
            client.method(method).uri(ADMIN_PATH).headers(h -> h.setBearerAuth(buyerToken))
                    .exchange().expectStatus().isForbidden();
        }
        String item = ADMIN_PATH + "/" + promo.id();
        for (HttpMethod method : List.of(HttpMethod.GET, HttpMethod.DELETE, HttpMethod.PATCH)) {
            client.method(method).uri(method == HttpMethod.PATCH ? item + "/status" : item)
                    .headers(h -> h.setBearerAuth(buyerToken)).exchange().expectStatus().isForbidden();
        }
        client.get().uri(ADMIN_PATH).exchange().expectStatus().isUnauthorized();
        client.get().uri(ADMIN_PATH + "?size=1").headers(h -> h.setBearerAuth(adminToken))
                .exchange().expectStatus().isOk().expectBodyList(AdminResponse.class).hasSize(1);
        client.get().uri(item).headers(h -> h.setBearerAuth(adminToken))
                .exchange().expectStatus().isOk().expectBody().jsonPath("$.code").isEqualTo(promo.code());
        client.post().uri(ADMIN_PATH).headers(h -> h.setBearerAuth(adminToken))
                .bodyValue(createRequest(" " + promo.code().toLowerCase(java.util.Locale.ROOT) + " ", "0", "1"))
                .exchange().expectStatus().isEqualTo(409).expectBody().jsonPath("$.code").isEqualTo("PROMO_CODE_DUPLICATE");
    }

    @Test
    void adminRoutesCheckCurrentAccountStatusAndRole() {
        var promo = create("0", "1");
        var account = party(ParticipantRole.ADMIN);
        String oldToken = token(account);
        var persisted = participantRepository.findById(account.getId()).block();
        persisted.setStatus(ParticipantStatus.BLOCKED);
        participantRepository.save(persisted).block();

        String item = ADMIN_PATH + "/" + promo.id();
        client.get().uri(ADMIN_PATH).headers(h -> h.setBearerAuth(oldToken))
                .exchange().expectStatus().isForbidden();
        client.get().uri(item).headers(h -> h.setBearerAuth(oldToken))
                .exchange().expectStatus().isForbidden();
        client.post().uri(ADMIN_PATH).headers(h -> h.setBearerAuth(oldToken))
                .bodyValue(createRequest("BLOCKED_ADMIN", "0", "1"))
                .exchange().expectStatus().isForbidden();
        client.patch().uri(item + "/status").headers(h -> h.setBearerAuth(oldToken))
                .bodyValue(new StatusRequest(false))
                .exchange().expectStatus().isForbidden();
        client.delete().uri(item).headers(h -> h.setBearerAuth(oldToken))
                .exchange().expectStatus().isForbidden();
        assertThat(codes.findById(promo.id()).block().isEnabled()).isTrue();
        assertThat(codes.findByCode("BLOCKED_ADMIN").block()).isNull();

        persisted.setStatus(ParticipantStatus.ACTIVE);
        persisted.setRole(ParticipantRole.USER);
        participantRepository.save(persisted).block();
        client.get().uri(item).headers(h -> h.setBearerAuth(oldToken))
                .exchange().expectStatus().isForbidden();
    }

    @Test
    void usesProductIdForRoundingTiesAndCapsPreorderPayment() {
        var first = createPreorderProduct(ProductStatus.ACTIVE, seller.getId()).block();
        var second = product(seller, 1500f, Currency.RUB);
        var cent = create("3000", "0.01");
        preview(cent.code(), List.of(second, first)).expectStatus().isOk().expectBody()
                .jsonPath("$.items[0].discountAmount").isEqualTo("0.01")
                .jsonPath("$.items[1].discountAmount").isEqualTo("0.00");
        var promo = create("1500", "1200");
        Long id = book(promo.code(), List.of(first)).expectStatus().isOk().expectBodyList(Long.class)
                .returnResult().getResponseBody().getFirst();
        var order = orders.findById(id).block();
        assertThat(order.getGoodsAmount()).isEqualByComparingTo("300.00");
        assertThat(order.getPlannedPrepaymentAmount()).isEqualByComparingTo("300.00");
        assertThat(order.getPrepaymentAmount()).isEqualTo(300f);
        assertThat(order.getTotalPrice()).isZero();
        order.setDeliveryAmount(new java.math.BigDecimal("100.00"));
        order.setConfirmedPaidAmount(order.getPlannedPrepaymentAmount());
        assertThat(OrderTermsService.calculation(order).remainingAmount()).isEqualByComparingTo("100.00");
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"0.00", "100.00"})
    void approvedPrepaymentAdvancesWhenDeliveryIsKnownAndNothingRemains(String deliveryAmount) {
        var product = createPreorderProduct(ProductStatus.ACTIVE, seller.getId()).block();
        var promo = create("1500", "1200");
        Long id = book(promo.code(), List.of(product)).expectStatus().isOk().expectBodyList(Long.class)
                .returnResult().getResponseBody().getFirst();
        String sellerToken = token(seller);
        if (deliveryAmount != null) {
            setDelivery(id, sellerToken, new BigDecimal(deliveryAmount));
        }

        confirmBooking(id, sellerToken);
        var proof = images.save(Image.builder().filename(UUID.randomUUID() + ".jpg").contentType("image/jpeg")
                .tag(ImageTag.ORDER).status(ImageStatus.TEMPORARY).uploadedBy(buyer.getId()).build()).block();
        client.post().uri("/order/" + id + "/payments/prepayment").headers(h -> h.setBearerAuth(buyerToken))
                .bodyValue(new OrderPaymentRequest(orders.findById(id).block().getTermsVersion(), proof.getId(), null))
                .exchange().expectStatus().isOk();
        client.post().uri("/order/" + id + "/payments/review/approve").headers(h -> h.setBearerAuth(sellerToken))
                .bodyValue(new OrderPaymentRequest(orders.findById(id).block().getTermsVersion(), null, null))
                .exchange().expectStatus().isOk();

        var approved = orders.findById(id).block();
        assertThat(approved.getConfirmedPaidAmount()).isEqualByComparingTo("300.00");
        if (deliveryAmount == null) {
            assertThat(approved.getStatus()).isEqualTo(OrderStatus.AWAITING_PAYMENT);
            assertThat(OrderTermsService.calculation(approved).remainingAmount()).isNull();
            setDelivery(id, sellerToken, BigDecimal.ZERO);
        }
        var current = orders.findById(id).block();
        if ("100.00".equals(deliveryAmount)) {
            assertThat(current.getStatus()).isEqualTo(OrderStatus.AWAITING_PAYMENT);
            assertThat(OrderTermsService.calculation(current).remainingAmount()).isEqualByComparingTo("100.00");
        } else {
            assertThat(current.getStatus()).isEqualTo(OrderStatus.ASSEMBLING);
            assertThat(OrderTermsService.calculation(current).remainingAmount()).isEqualByComparingTo("0.00");
        }
    }

    @Test
    void confirmsFullyDiscountedLineWithFreeDeliveryWithoutRequestingPayment() {
        var small = product(seller, 0.01f, Currency.RUB);
        var large = product(seller, 1.00f, Currency.RUB);
        var promo = create("1.01", "0.60");
        Long id = book(promo.code(), List.of(small, large)).expectStatus().isOk().expectBodyList(Long.class)
                .returnResult().getResponseBody().getFirst();
        assertThat(orders.findById(id).block().getGoodsAmount()).isEqualByComparingTo("0.00");
        String sellerToken = token(seller);
        setDelivery(id, sellerToken, BigDecimal.ZERO);
        confirmBooking(id, sellerToken);
        assertThat(orders.findById(id).block().getStatus()).isEqualTo(OrderStatus.ASSEMBLING);
        cancel(id, false).expectStatus().isEqualTo(409).expectBody()
                .jsonPath("$.code").isEqualTo("ORDER_PROMO_GROUP_REQUIRED");
        long dispute = client.post().uri("/order/orders/" + id + "/DISPUTED?comment=Shipping")
                .headers(h -> h.setBearerAuth(buyerToken)).exchange().expectStatus().isOk()
                .expectBody(Long.class).returnResult().getResponseBody();
        assertThat(orders.findById(id).block().getStatus()).isEqualTo(OrderStatus.DISPUTED);
        client.post().uri("/admin/actions/order-cases/" + dispute + "/resolve?outcome=BUYER&comment=Resolved")
                .headers(h -> h.setBearerAuth(adminToken)).exchange().expectStatus().isOk();
        assertThat(orders.findById(id).block().getStatus()).isEqualTo(OrderStatus.FAILED);
        assertStock(small, 10);
    }

    @Test
    void concurrentRetriesReturnTheSameOrderAndOnlyReserveOnce() throws Exception {
        var item = product(seller, 1000f, Currency.RUB);
        UUID key = UUID.randomUUID();
        var start = new CyclicBarrier(2);
        Callable<List<Long>> send = () -> {
            start.await(5, TimeUnit.SECONDS);
            return ids(book(null, null, key, List.of(item)));
        };
        try (var pool = Executors.newFixedThreadPool(2)) {
            var responses = pool.invokeAll(List.of(send, send), 20, TimeUnit.SECONDS);
            var first = responses.getFirst().get();
            assertThat(first).hasSize(1);
            assertThat(responses.getLast().get()).containsExactlyElementsOf(first);
        }
        assertStock(item, 9);
        book(null, null, key, List.of(item, item)).expectStatus().isEqualTo(409)
                .expectBody().jsonPath("$.code").isEqualTo("CHECKOUT_REQUEST_KEY_CONFLICT");
        assertStock(item, 9);
        assertThat(ids(book(null, null, UUID.randomUUID(), List.of(item)))).hasSize(1);
        assertStock(item, 8);
    }

    @Test
    void rejectsStaleQuoteAndRetainsSuccessAcrossPromoChanges() {
        var item = product(seller, 1000f, Currency.RUB);
        var products = List.of(item);
        var promo = create("500", "100");
        UUID key = UUID.randomUUID();
        String original = quote(promo.code(), products);
        book(promo.code(), null, key, products).expectStatus().isBadRequest()
                .expectBody().jsonPath("$.code").isEqualTo("CHECKOUT_QUOTE_REQUIRED");
        book(promo.code(), original, null, products).expectStatus().isBadRequest()
                .expectBody().jsonPath("$.code").isEqualTo("CHECKOUT_REQUEST_KEY_REQUIRED");
        item.setPrice(1500f);
        productRepository.save(item).block();
        book(promo.code(), original, key, products).expectStatus().isEqualTo(409)
                .expectBody().jsonPath("$.code").isEqualTo("CHECKOUT_QUOTE_STALE");
        assertStock(item, 10);

        String current = quote(promo.code(), products);
        var accepted = ids(book(promo.code(), current, key, products));
        assertThat(orders.findById(accepted.getFirst()).block().getGoodsAmount()).isEqualByComparingTo("1400");
        setStatus(promo.id(), false).expectStatus().isOk();
        assertThat(ids(book(promo.code(), current, key, products))).containsExactlyElementsOf(accepted);
        assertStock(item, 9);
    }

    @Test
    void ordinaryQuoteDetectsPriceChangesWithoutAffectingOldClients() {
        var item = product(seller, 1000f, Currency.RUB);
        var products = List.of(item);
        String current = quote(null, products);
        item.setPrice(1500f);
        productRepository.save(item).block();
        book(null, current, UUID.randomUUID(), products).expectStatus().isEqualTo(409)
                .expectBody().jsonPath("$.code").isEqualTo("CHECKOUT_QUOTE_STALE");
        assertStock(item, 10);
        assertThat(ids(book(null, products))).hasSize(1);
        assertStock(item, 9);
    }

    @Test
    void cancellationChecksThresholdAndCancelsOnlyTheConfirmedPromoGroup() {
        var first = product(seller, 800f, Currency.RUB);
        var second = product(seller, 200f, Currency.RUB);
        var third = product(seller, 100f, Currency.RUB);
        var unrelated = product(party(ParticipantRole.USER), 300f, Currency.RUB);
        var promo = create("1000", "100");
        var booked = ids(book(promo.code(), List.of(first, second, third, unrelated)));
        var anotherCheckout = ids(book(promo.code(), List.of(first, second, third)));
        var group = orders.findById(booked.getFirst()).block().getPromoCheckoutId();
        assertThat(group).isNotNull().isNotEqualTo(orders.findById(anotherCheckout.getFirst()).block().getPromoCheckoutId());

        cancel(booked.get(2), false).expectStatus().isOk();
        cancel(booked.get(1), false).expectStatus().isEqualTo(409).expectBody()
                .jsonPath("$.code").isEqualTo("ORDER_PROMO_GROUP_REQUIRED");
        long caseId = client.post().uri("/order/" + booked.get(1) + "/cancellation-request?comment=Cancellation")
                .headers(h -> h.setBearerAuth(buyerToken)).exchange().expectStatus().isOk()
                .expectBody(Long.class).returnResult().getResponseBody();
        cancel(booked.get(1), true).expectStatus().isEqualTo(409).expectBody()
                .jsonPath("$.code").isEqualTo("ORDER_CASE_ALREADY_OPEN");
        assertThat(orders.findById(booked.getFirst()).block().getStatus()).isEqualTo(OrderStatus.BOOKED);
        assertStock(first, 8);
        assertStock(second, 8);
        client.post().uri("/admin/actions/order-cases/" + caseId + "/resolve?outcome=REJECTED&comment=Resolved")
                .headers(h -> h.setBearerAuth(adminToken)).exchange().expectStatus().isOk();
        cancel(booked.get(1), true).expectStatus().isOk();
        for (Long id : booked.subList(0, 3)) {
            assertThat(orders.findById(id).block().getStatus()).isEqualTo(OrderStatus.CANCELLED);
        }
        assertThat(orders.findById(booked.getLast()).block().getStatus()).isEqualTo(OrderStatus.BOOKED);
        assertThat(orders.findById(anotherCheckout.getFirst()).block().getStatus()).isEqualTo(OrderStatus.BOOKED);
        assertStock(first, 9);
        assertStock(second, 9);
        assertStock(third, 9);
    }

    @Test
    void ordinaryPrepaymentCoveringFullAmountAdvancesWithoutSecondReceipt() {
        var product = product(seller, 1500f, Currency.RUB);
        product.setAvailability(ProductAvailabilityType.PREORDER);
        product.setPrepaymentAmount(product.getPrice());
        productRepository.save(product).block();
        long id = ids(book(null, List.of(product))).getFirst();
        String sellerToken = token(seller);
        setDelivery(id, sellerToken, BigDecimal.ZERO);
        confirmBooking(id, sellerToken);
        var proof = images.save(Image.builder().filename(UUID.randomUUID() + ".jpg").contentType("image/jpeg")
                .tag(ImageTag.ORDER).status(ImageStatus.TEMPORARY).uploadedBy(buyer.getId()).build()).block();
        client.post().uri("/order/" + id + "/payments/prepayment").headers(h -> h.setBearerAuth(buyerToken))
                .bodyValue(new OrderPaymentRequest(orders.findById(id).block().getTermsVersion(), proof.getId(), null))
                .exchange().expectStatus().isOk();
        client.post().uri("/order/" + id + "/payments/review/approve").headers(h -> h.setBearerAuth(sellerToken))
                .bodyValue(new OrderPaymentRequest(orders.findById(id).block().getTermsVersion(), null, null))
                .exchange().expectStatus().isOk();
        var order = orders.findById(id).block();
        assertThat(order.getStatus()).isEqualTo(OrderStatus.ASSEMBLING);
        assertThat(OrderTermsService.calculation(order).remainingAmount()).isZero();
    }

    @Test
    void scheduledExpirationReturnsStaleReservationOnlyOnce() {
        var product = product(seller, 800f, Currency.RUB);
        var id = ids(book(null, List.of(product))).getFirst();
        var disputedProduct = product(seller, 800f, Currency.RUB);
        var promo = create("500", "100");
        var withOpenCase = ids(book(promo.code(), List.of(disputedProduct))).getFirst();
        client.post().uri("/order/" + withOpenCase + "/cancellation-request?comment=Cancellation")
                .headers(h -> h.setBearerAuth(buyerToken)).exchange().expectStatus().isOk();
        db.sql("UPDATE \"order\" SET created_at = current_timestamp - interval '25 hours' WHERE id = :id")
                .bind("id", id).fetch().rowsUpdated().block();
        db.sql("UPDATE \"order\" SET created_at = current_timestamp - interval '25 hours' WHERE id = :id")
                .bind("id", withOpenCase).fetch().rowsUpdated().block();
        assertStock(product, 9);
        expiration.expireBookings().block();
        expiration.expireBookings().block();
        assertThat(orders.findById(id).block().getStatus()).isEqualTo(OrderStatus.CANCELLED);
        assertStock(product, 10);
        assertThat(orders.findById(withOpenCase).block().getStatus()).isEqualTo(OrderStatus.BOOKED);
        assertStock(disputedProduct, 9);
    }

    private void confirmBooking(long id, String sellerToken) {
        client.post().uri("/order/" + id + "/AWAITING_PREPAYMENT").headers(h -> h.setBearerAuth(sellerToken))
                .exchange().expectStatus().isOk();
    }

    private void setDelivery(long id, String sellerToken, BigDecimal amount) {
        client.put().uri("/order/" + id + "/delivery").headers(h -> h.setBearerAuth(sellerToken))
                .bodyValue(new OrderTermsRequest(orders.findById(id).block().getTermsVersion(), "OZON", "Москва", amount, null))
                .exchange().expectStatus().isOk();
    }
    private WebTestClient.ResponseSpec preview(String code, List<Product> products) {
        return client.post().uri(PREVIEW_PATH).headers(h -> h.setBearerAuth(buyerToken))
                .bodyValue(new PreviewRequest(code, products.stream().map(p -> new PreviewItem(p.getId(), 1)).toList()))
                .exchange();
    }

    private WebTestClient.ResponseSpec book(String code, List<Product> products) {
        return code == null ? book(null, null, null, products)
                : book(code, quote(code, products), UUID.randomUUID(), products);
    }

    private String quote(String code, List<Product> products) {
        return preview(code, products).expectStatus().isOk().expectBody(PreviewResponse.class)
                .returnResult().getResponseBody().quote();
    }

    private List<Long> ids(WebTestClient.ResponseSpec response) {
        return response.expectStatus().isOk().expectBodyList(Long.class).returnResult().getResponseBody();
    }

    private WebTestClient.ResponseSpec cancel(long id, boolean group) {
        return client.post().uri("/order/" + id + "/CANCELLED").headers(h -> h.setBearerAuth(buyerToken))
                .bodyValue(Map.of("comment", "Передумал", "cancelPromoGroup", group)).exchange();
    }

    private WebTestClient.ResponseSpec book(String code, String quote, UUID key, List<Product> products) {
        return client.post().uri(BOOK_PATH).headers(h -> {
            h.setBearerAuth(buyerToken);
            if (code != null) h.set(PromoCodeService.HEADER, code);
            if (quote != null) h.set(CheckoutOptions.QUOTE_HEADER, quote);
            if (key != null) h.set(CheckoutOptions.REQUEST_HEADER, key.toString());
        }).bodyValue(products.stream().map(p -> CreateOrderRequest.builder().productId(p.getId())
                .count(1).deliveryCarrier("OZON").deliveryAddress("Москва").build()).toList()).exchange();
    }

    private void assertBookingError(String code, List<Product> products, int status, String error) {
        book(code, null, UUID.randomUUID(), products).expectStatus().isEqualTo(status)
                .expectBody().jsonPath("$.code").isEqualTo(error);
    }

    private WebTestClient.ResponseSpec setStatus(long id, boolean enabled) {
        return client.patch().uri(ADMIN_PATH + "/" + id + "/status").headers(h -> h.setBearerAuth(adminToken))
                .bodyValue(new StatusRequest(enabled)).exchange();
    }

    private AdminResponse create(String minimum, String discount) {
        return client.post().uri(ADMIN_PATH).headers(h -> h.setBearerAuth(adminToken))
                .bodyValue(createRequest(UUID.randomUUID().toString(), minimum, discount))
                .exchange().expectStatus().isCreated().expectBody(AdminResponse.class).returnResult().getResponseBody();
    }

    private CreateRequest createRequest(String code, String minimum, String discount) {
        return new CreateRequest(code, seller.getId(), Currency.RUB, new java.math.BigDecimal(minimum),
                new java.math.BigDecimal(discount), OffsetDateTime.now().plusHours(1));
    }

    private Product product(Participant owner, float price, Currency currency) {
        return productRepository.save(Product.builder().name(UUID.randomUUID().toString())
                .description("Test product").price(price).count(10).currency(currency)
                .originality("Original").participantId(owner.getId()).status(ProductStatus.ACTIVE)
                .availability(ProductAvailabilityType.PURCHASABLE).createdAt(Instant.now())
                .expirationDate(Instant.now().plusSeconds(86_400))
                .build()).block();
    }

    private void assertStock(Product product, int expected) {
        assertThat(productRepository.findById(product.getId()).block().getCount()).isEqualTo(expected);
    }

    private Participant party(ParticipantRole role) {
        String unique = UUID.randomUUID().toString();
        return participantRepository.save(Participant.builder().mail(unique + "@test.invalid").login(unique)
                .password("test").age(25).role(role).status(ParticipantStatus.ACTIVE)
                .deadlineSending(3).deadlinePayment(7).sellerStatus(SellerStatus.DEFAULT).build()).block();
    }

    private String token(Participant participant) {
        var user = CustomUserDetails.builder().id(participant.getId()).login(participant.getLogin())
                .email(participant.getMail()).role(participant.getRole().name()).status(participant.getStatus()).build();
        return jwt.generateAccessToken(user, Duration.ofMinutes(30));
    }
}
