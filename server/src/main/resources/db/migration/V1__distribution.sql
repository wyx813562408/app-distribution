CREATE TABLE admin_users (
    username varchar(64) PRIMARY KEY,
    password_hash varchar(120) NOT NULL,
    session_version bigint NOT NULL DEFAULT 1
);
CREATE TABLE api_keys (
    id int PRIMARY KEY CHECK (id = 1),
    digest varchar(64),
    changed_at timestamp with time zone
);
INSERT INTO api_keys (id) VALUES (1);

CREATE TABLE products (
    id varchar(36) PRIMARY KEY,
    name varchar(64) NOT NULL,
    paused boolean NOT NULL DEFAULT false,
    created_at timestamp with time zone NOT NULL DEFAULT current_timestamp
);
CREATE TABLE applications (
    product_id varchar(36) NOT NULL REFERENCES products,
    platform varchar(12) NOT NULL CHECK (platform IN ('android','ios','harmony')),
    identifier varchar(255),
    current_id varchar(36),
    revision bigint NOT NULL DEFAULT 0,
    PRIMARY KEY(product_id, platform),
    UNIQUE(platform,identifier)
);
CREATE TABLE package_files (
    id varchar(36) PRIMARY KEY,
    bytes bigint NOT NULL CHECK (bytes > 0),
    sha256 varchar(64) NOT NULL
);
CREATE TABLE releases (
    id varchar(36) PRIMARY KEY REFERENCES package_files,
    product_id varchar(36) NOT NULL,
    platform varchar(12) NOT NULL,
    upload_order bigint GENERATED ALWAYS AS IDENTITY UNIQUE,
    version varchar(100) NOT NULL,
    build varchar(100) NOT NULL,
    signing varchar(16) NOT NULL,
    fingerprint varchar(64) NOT NULL,
    expires_at timestamp with time zone,
    notes varchar(4000) NOT NULL,
    withdrawn boolean NOT NULL DEFAULT false,
    uploaded_at timestamp with time zone NOT NULL DEFAULT current_timestamp,
    CHECK ((platform = 'android' AND signing = 'apk') OR
           (platform = 'ios' AND signing IN ('adhoc','enterprise') AND expires_at IS NOT NULL)),
    UNIQUE(product_id,platform,id),
    FOREIGN KEY (product_id,platform) REFERENCES applications(product_id,platform)
);
ALTER TABLE applications ADD CONSTRAINT current_same_platform
    FOREIGN KEY (product_id,platform,current_id) REFERENCES releases(product_id,platform,id);

-- 固定入口与版本入口共用随机令牌空间。旧码重置后不再保留映射。
CREATE TABLE share_links (
    token varchar(64) PRIMARY KEY,
    product_id varchar(36) UNIQUE REFERENCES products,
    release_id varchar(36) UNIQUE REFERENCES releases ON DELETE CASCADE,
    CHECK ((product_id IS NULL) <> (release_id IS NULL))
);
-- 回执需要比安装包保留更久。清理安装包不能级联删除历史请求。
CREATE TABLE upload_requests (
    request_id varchar(36) PRIMARY KEY,
    product_id varchar(36) NOT NULL REFERENCES products,
    platform varchar(12) NOT NULL,
    intent varchar(64) NOT NULL,
    release_id varchar(36) NOT NULL,
    version varchar(100) NOT NULL,
    build varchar(100) NOT NULL,
    duplicated boolean NOT NULL,
    published boolean NOT NULL,
    skipped boolean NOT NULL,
    removed_id varchar(36),
    created_at timestamp with time zone NOT NULL DEFAULT current_timestamp
);
CREATE TABLE cleanup_tasks (
    file_id varchar(36) PRIMARY KEY,
    attempts int NOT NULL DEFAULT 0,
    queued_at timestamp with time zone NOT NULL DEFAULT current_timestamp
);
