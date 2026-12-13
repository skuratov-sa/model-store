package com.model_store.repository;

import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Repository;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.UUID;

@Repository
public class CheckoutRequestStore {
    private final DatabaseClient db;

    public CheckoutRequestStore(DatabaseClient db) {
        this.db = db;
    }

    public record SavedCheckout(String fingerprint, List<Long> orderIds) {}

    public Mono<Boolean> claim(Long customerId, UUID requestId, String fingerprint) {
        return db.sql("""
                INSERT INTO checkout_request (customer_id, request_id, fingerprint)
                VALUES (:customer, :request, :fingerprint)
                ON CONFLICT (customer_id, request_id) DO NOTHING
                """).bind("customer", customerId).bind("request", requestId).bind("fingerprint", fingerprint)
                .fetch().rowsUpdated().map(count -> count == 1);
    }

    public Mono<SavedCheckout> find(Long customerId, UUID requestId) {
        return db.sql("""
                SELECT fingerprint, order_ids FROM checkout_request
                WHERE customer_id = :customer AND request_id = :request
                """).bind("customer", customerId).bind("request", requestId)
                .map((row, metadata) -> new SavedCheckout(row.get("fingerprint", String.class),
                        List.of(row.get("order_ids", Long[].class))))
                .one();
    }

    public Mono<List<Long>> complete(Long customerId, UUID requestId, List<Long> ids) {
        return db.sql("""
                UPDATE checkout_request SET order_ids = :ids
                WHERE customer_id = :customer AND request_id = :request
                """).bind("customer", customerId).bind("request", requestId).bind("ids", ids.toArray(Long[]::new))
                .fetch().rowsUpdated().thenReturn(ids);
    }
}
