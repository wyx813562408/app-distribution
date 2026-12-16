-- 旧记录仅有产品名，保留作历史版本的展示快照。
ALTER TABLE products ALTER COLUMN name TYPE varchar(255);
ALTER TABLE applications ADD COLUMN paused boolean NOT NULL DEFAULT false;
ALTER TABLE applications ADD COLUMN last_change bigint NOT NULL DEFAULT 0;
ALTER TABLE releases ADD COLUMN display_name varchar(255);
ALTER TABLE releases ADD COLUMN minimum varchar(40);
UPDATE releases SET display_name = (SELECT name FROM products WHERE products.id = releases.product_id);
ALTER TABLE releases ALTER COLUMN display_name SET NOT NULL;
CREATE TABLE release_icons (
    release_id varchar(36) PRIMARY KEY REFERENCES releases ON DELETE CASCADE,
    png bytea NOT NULL
);
CREATE INDEX package_digest ON package_files(sha256);
ALTER TABLE upload_requests ADD COLUMN identifier varchar(255);
ALTER TABLE upload_requests ADD COLUMN corrected boolean NOT NULL DEFAULT false;
ALTER TABLE upload_requests ADD COLUMN removed_ids text;
UPDATE upload_requests SET removed_ids=removed_id;
UPDATE upload_requests SET identifier = (SELECT identifier FROM applications a
    WHERE a.product_id=upload_requests.product_id AND a.platform=upload_requests.platform);

-- 短事务内串行分配归属和发布序号，解决 iOS 与 Android 同标识并发首传的竞争。
CREATE TABLE catalog_state (
    id int PRIMARY KEY CHECK (id=1),
    change_no bigint NOT NULL
);
INSERT INTO catalog_state(id,change_no) VALUES(1,0);
