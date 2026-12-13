package com.model_store.scheduler;

import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

@Component
public class OrderExpirationScheduler {
    private final DatabaseClient db;

    public OrderExpirationScheduler(DatabaseClient db) {
        this.db = db;
    }

    @Scheduled(cron = "${app.order.booking-expiry-cron:30 */5 * * * *}")
    public Mono<Void> expireBookings() {
        return Mono.defer(() -> db.sql("SELECT process_expired_booked_orders()").then());
    }
}
