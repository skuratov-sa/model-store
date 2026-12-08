package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V1_34__add_checkout_promocodes extends BaseJavaMigration {
    @Override
    public void migrate(Context context) throws Exception {
        try (var statement = context.getConnection().createStatement()) {
            statement.execute("""
                CREATE TABLE promo_code (
                    id bigserial PRIMARY KEY,
                    code varchar(64) NOT NULL UNIQUE CHECK (code COLLATE "C" ~ '^[A-Z0-9_-]{1,64}$'),
                    seller_id bigint NOT NULL REFERENCES participant(id),
                    currency varchar(3) NOT NULL CHECK (currency IN ('USD', 'EUR', 'GBP', 'JPY', 'CNY', 'RUB')),
                    min_goods_amount numeric(19,2) NOT NULL CHECK (min_goods_amount >= 0),
                    discount_amount numeric(19,2) NOT NULL CHECK (discount_amount > 0),
                    expires_at timestamptz NOT NULL,
                    enabled boolean NOT NULL DEFAULT true,
                    deleted_at timestamptz
                );

                CREATE INDEX promo_code_seller_idx ON promo_code (seller_id, id DESC) WHERE deleted_at IS NULL;

                ALTER TABLE "order"
                    ADD COLUMN promo_code_id bigint REFERENCES promo_code(id),
                    ADD COLUMN promo_code text,
                    ADD COLUMN original_goods_amount numeric(19,2),
                    ADD COLUMN promo_discount_amount numeric(19,2),
                    ADD CONSTRAINT order_promo_snapshot CHECK (
                        (promo_code_id IS NULL AND promo_code IS NULL AND original_goods_amount IS NULL
                            AND promo_discount_amount IS NULL)
                        OR
                        (promo_code_id IS NOT NULL AND promo_code IS NOT NULL AND original_goods_amount IS NOT NULL
                            AND promo_discount_amount IS NOT NULL AND promo_discount_amount >= 0
                            AND goods_amount IS NOT NULL AND original_goods_amount = goods_amount + promo_discount_amount)
                    );
                """);
        }
    }
}
