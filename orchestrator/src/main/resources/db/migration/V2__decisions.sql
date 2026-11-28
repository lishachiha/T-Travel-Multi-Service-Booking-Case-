ALTER TABLE orders ADD COLUMN decision_deadline TIMESTAMPTZ;
ALTER TABLE orders ADD COLUMN cancel_reason TEXT;
ALTER TABLE order_steps ADD COLUMN refused_options VARCHAR(50) NOT NULL DEFAULT '';
