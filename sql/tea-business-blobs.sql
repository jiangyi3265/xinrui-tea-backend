-- Additive immutable image storage. Back up this table together with tea_business_state.
-- TeaStateStorageMigration also adds tea_business_state.engine_snapshot when absent.
CREATE TABLE IF NOT EXISTS tea_business_blob (
  sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
  data_url LONGTEXT CHARACTER SET ascii NOT NULL,
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS tea_business_document (
  id CHAR(32) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
  document_json JSON NOT NULL
) ENGINE=InnoDB;
