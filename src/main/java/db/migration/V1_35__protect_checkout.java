package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_35__protect_checkout extends BaseJavaMigration {
    @Override
    public void migrate(Context context) throws Exception {
        try (var statement = context.getConnection().createStatement()) {
            statement.execute("""
                CREATE TABLE checkout_request (
                    customer_id bigint NOT NULL REFERENCES participant(id),
                    request_id uuid NOT NULL,
                    fingerprint varchar(64) NOT NULL,
                    order_ids bigint[],
                    PRIMARY KEY (customer_id, request_id)
                );

                ALTER TABLE "order"
                    ADD COLUMN promo_checkout_id uuid,
                    ADD COLUMN promo_min_goods_amount numeric(19,2),
                    ADD CONSTRAINT order_promo_checkout CHECK (
                        (promo_checkout_id IS NULL AND promo_min_goods_amount IS NULL)
                        OR (promo_checkout_id IS NOT NULL AND promo_code_id IS NOT NULL
                            AND promo_min_goods_amount IS NOT NULL AND promo_min_goods_amount >= 0));

                CREATE INDEX order_promo_checkout_idx ON "order" (promo_checkout_id, id)
                    WHERE promo_checkout_id IS NOT NULL;
                CREATE INDEX order_booked_expiry_idx ON "order" (created_at, id)
                    WHERE status = 'BOOKED';

                UPDATE "order" o
                SET status = 'ASSEMBLING', terms_version = terms_version + 1
                WHERE o.status = 'AWAITING_PAYMENT' AND o.pricing_known IS TRUE
                    AND o.goods_amount + o.delivery_amount = o.confirmed_paid_amount
                    AND NOT EXISTS (SELECT 1 FROM order_case c WHERE c.order_id = o.id AND c.state = 'OPEN');

                CREATE OR REPLACE FUNCTION process_expired_booked_orders() RETURNS VOID AS $$
                DECLARE
                    due_ids bigint[];
                BEGIN
                    IF NOT pg_try_advisory_xact_lock(176380102, 1) THEN
                        RETURN;
                    END IF;
                    SELECT array_agg(due.id) INTO due_ids FROM (
                        SELECT id FROM "order"
                        WHERE status = 'BOOKED' AND created_at <= current_timestamp - interval '1 day'
                        ORDER BY id FOR UPDATE
                    ) due;
                    IF due_ids IS NULL THEN
                        RETURN;
                    END IF;
                    WITH cancelled AS (
                        UPDATE "order" o SET status = 'CANCELLED',
                            comment = 'Заказ отменён: продавец не ответил в течение дня'
                        WHERE o.id = ANY(due_ids)
                            AND NOT EXISTS (SELECT 1 FROM order_case c WHERE c.order_id = o.id AND c.state = 'OPEN')
                        RETURNING o.product_id, o.count, o.stock_reserved, o.product_availability
                    ), restored AS (
                        SELECT c.product_id, SUM(c.count) AS amount
                        FROM cancelled c JOIN product p ON p.id = c.product_id
                        WHERE c.stock_reserved IS TRUE OR (c.stock_reserved IS NULL
                            AND COALESCE(c.product_availability, p.availability) = 'PURCHASABLE')
                        GROUP BY c.product_id
                    ), locked_products AS (
                        SELECT p.id, restored.amount FROM product p JOIN restored ON p.id = restored.product_id
                        WHERE p.count IS NOT NULL
                        ORDER BY p.id FOR UPDATE OF p
                    )
                    UPDATE product p SET count = p.count + locked_products.amount
                    FROM locked_products WHERE p.id = locked_products.id;
                END;
                $$ LANGUAGE plpgsql;
                """);
        }
    }
}
