ALTER TABLE pharmacy_order
    DROP CHECK ck_order_status,
    ADD CONSTRAINT ck_order_status CHECK (status IN ('RESERVED', 'COMPLETED', 'CANCELLED', 'EXPIRED', 'MANUAL_INTERVENTION'));

ALTER TABLE inventory_batch
    ADD COLUMN sale_ban_days INT NOT NULL DEFAULT 0,
    ADD COLUMN recall_status VARCHAR(24) NOT NULL DEFAULT 'NORMAL',
    ADD CONSTRAINT ck_batch_sale_ban_days CHECK (sale_ban_days >= 0),
    ADD CONSTRAINT ck_batch_recall_status CHECK (recall_status IN ('NORMAL', 'FROZEN'));

CREATE TABLE batch_recall_event (
    recall_id VARCHAR(64) NOT NULL PRIMARY KEY,
    store_id BIGINT UNSIGNED NOT NULL,
    medicine_id BIGINT UNSIGNED NOT NULL,
    batch_id BIGINT UNSIGNED NOT NULL,
    reason VARCHAR(255) NOT NULL,
    status VARCHAR(24) NOT NULL DEFAULT 'OPEN',
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    completed_at DATETIME NULL,
    KEY idx_recall_batch (batch_id, status),
    CONSTRAINT fk_recall_batch FOREIGN KEY (batch_id) REFERENCES inventory_batch(id),
    CONSTRAINT ck_recall_status CHECK (status IN ('OPEN', 'COMPLETED', 'PARTIAL_MANUAL'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE batch_recall_order_log (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY,
    recall_id VARCHAR(64) NOT NULL,
    order_no VARCHAR(40) NOT NULL,
    action VARCHAR(32) NOT NULL,
    old_batch_id BIGINT UNSIGNED NOT NULL,
    new_batch_detail VARCHAR(500) NULL,
    quantity INT NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_recall_order (recall_id, order_no),
    CONSTRAINT fk_recall_log_event FOREIGN KEY (recall_id) REFERENCES batch_recall_event(recall_id),
    CONSTRAINT ck_recall_log_action CHECK (action IN ('REALLOCATED', 'MANUAL_INTERVENTION', 'POST_PICKUP_TRACE')),
    CONSTRAINT ck_recall_log_qty CHECK (quantity > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
