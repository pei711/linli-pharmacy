ALTER TABLE inbound_document
    ADD COLUMN version BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN receipt_biz_key VARCHAR(128) NULL,
    ADD CONSTRAINT uk_inbound_doc_receipt_key UNIQUE (store_id, receipt_biz_key);

ALTER TABLE inbound_document_review
    ADD COLUMN receipt_biz_key VARCHAR(128) NULL,
    ADD CONSTRAINT uk_inbound_review_receipt_key UNIQUE (store_id, receipt_biz_key);
