package internal.distribution;

import static internal.distribution.Problem.require;

import org.springframework.jdbc.core.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.time.OffsetDateTime;
import java.util.*;

record Release(
        String id,
        String productId,
        String platform,
        String version,
        String build,
        String signing,
        String fingerprint,
        OffsetDateTime expiresAt,
        String notes,
        boolean withdrawn,
        OffsetDateTime uploadedAt,
        long bytes,
        String sha256,
        String token,
        String identifier,
        String displayName,
        String minimum,
        boolean hasIcon) {
    String status() {
        if (withdrawn) return "withdrawn";
        if (signing.equals("enterprise")) return "enterprise";
        if (expiresAt != null && !expiresAt.isAfter(OffsetDateTime.now())) return "expired";
        return "ready";
    }

    boolean ready() {
        return status().equals("ready");
    }
}

record Track(String platform, String identifier, String currentId, long revision, boolean paused, long lastChange) {}

record Product(String id, String name, boolean paused, String token) {}

@Service
class Catalog {
    static final List<String> PLATFORMS = List.of("android", "ios");
    private final JdbcTemplate db;
    private final PackageStore store;
    private static final String RELEASE =
            """
            SELECT r.*, f.bytes, f.sha256, l.token, a.identifier,
              EXISTS(SELECT 1 FROM release_icons i WHERE i.release_id=r.id) AS has_icon
            FROM releases r
            JOIN package_files f ON f.id=r.id
            JOIN applications a ON a.product_id=r.product_id AND a.platform=r.platform
            LEFT JOIN share_links l ON l.release_id=r.id
            """;
    private static final String PRODUCT =
            """
            SELECT p.*,l.token FROM products p JOIN share_links l ON p.id=l.product_id
            """;

    private final int maxVersions;

    Catalog(JdbcTemplate db, PackageStore store, Settings settings) {
        this.db = db;
        this.store = store;
        this.maxVersions = settings.maxVersions();
    }

    private <T> T one(Class<T> type, String sql, Object... params) {
        return db.query(sql, DataClassRowMapper.newInstance(type), params).stream()
                .findFirst()
                .orElseThrow(() -> new Problem(404, "应用、版本或链接已失效"));
    }

    List<Product> list() {
        return db.query(
                PRODUCT + " ORDER BY p.created_at DESC",
                DataClassRowMapper.newInstance(Product.class));
    }

    Product product(String id) {
        return one(Product.class, PRODUCT + " WHERE p.id=?", id);
    }

    Release release(String id) {
        return one(Release.class, RELEASE + " WHERE r.id=?", id);
    }

    Track track(String product, String platform) {
        return one(
                Track.class,
                "SELECT * FROM applications WHERE product_id=? AND platform=?",
                product,
                platform);
    }

    List<Release> versions(String product, String platform) {
        return db.query(
                RELEASE + " WHERE r.product_id=? AND r.platform=? ORDER BY r.upload_order DESC",
                DataClassRowMapper.newInstance(Release.class),
                product,
                platform);
    }

    long clock() {
        return db.queryForObject("SELECT change_no FROM catalog_state WHERE id=1", Long.class);
    }

    private void lockCatalog() {
        db.queryForObject("SELECT change_no FROM catalog_state WHERE id=1 FOR UPDATE", Long.class);
    }

    private long tick() {
        db.update("UPDATE catalog_state SET change_no=change_no+1 WHERE id=1");
        return clock();
    }

    private void lock(String product) {
        lockCatalog();
        if (db.queryForList("SELECT id FROM products WHERE id=? FOR UPDATE", product).isEmpty())
            throw new Problem(404, "应用不存在");
    }

    private String name(String name) {
        require(name != null && !name.isBlank() && name.length() <= 255, "请输入 1 至 255 个字符的应用名称");
        return name.strip();
    }

    @Transactional
    public Product create(String name) {
        String id = UUID.randomUUID().toString();
        db.update("INSERT INTO products(id,name) VALUES (?,?)", id, name(name));
        for (String platform : PLATFORMS)
            db.update("INSERT INTO applications(product_id,platform) VALUES (?,?)", id, platform);
        db.update("INSERT INTO share_links(product_id,token) VALUES (?,?)", id, Secrets.token());
        return product(id);
    }

    @Transactional
    public void edit(String id, String name, Boolean paused, boolean reset) {
        lock(id);
        if (name != null) {
            require(PLATFORMS.stream().allMatch(s -> track(id, s).identifier() == null),
                    "已有版本的应用由安装包自动命名");
            db.update("UPDATE products SET name=? WHERE id=?", name(name), id);
        }
        if (paused != null) db.update("UPDATE products SET paused=? WHERE id=?", paused, id);
        if (reset)
            db.update("UPDATE share_links SET token=? WHERE product_id=?", Secrets.token(), id);
    }

    private void point(String product, String platform, String id) {
        if (id != null) {
            Release r = release(id);
            require(
                    r.productId().equals(product) && r.platform().equals(platform) && r.ready(),
                    "请选择该应用同平台的可分发版本");
            require(store.read(id).isReadable(), "安装包文件不可用");
        }
        db.update(
                "UPDATE applications SET current_id=?, revision=revision+1, last_change=? WHERE product_id=? AND"
                    + " platform=?",
                id,
                tick(),
                product,
                platform);
    }

    @Transactional
    public void change(
            String product, String id, String action, Long revision, String replacement) {
        lock(product);
        Release r = release(id);
        require(product.equals(r.productId()) && !r.withdrawn(), "该版本不属于此应用或已下架");
        Track t = track(product, r.platform());
        if (revision == null || revision != t.revision()) throw new Problem(409, "当前版已改变，请刷新后重新选择");
        switch (action) {
            case "publish" -> point(product, r.platform(), id);
            case "reset" -> {
                require(r.ready(), "该版本没有可用的二维码");
                db.update("UPDATE share_links SET token=? WHERE release_id=?", Secrets.token(), id);
            }
            case "withdraw" -> {
                if (id.equals(t.currentId())) {
                    require(!id.equals(replacement), "不能选择正在下架的版本");
                    point(product, r.platform(), replacement);
                } else require(replacement == null, "只有下架当前版才可选择替代版本");
                db.update("UPDATE releases SET withdrawn=true WHERE id=?", id);
            }
            default -> throw new Problem(400, "无效操作");
        }
    }

    @Transactional
    public void pause(String product, String platform, boolean paused) {
        lock(product);
        require(PLATFORMS.contains(platform) && track(product, platform).identifier() != null,
                "请选择已绑定的平台");
        db.update("UPDATE applications SET paused=? WHERE product_id=? AND platform=?",
                paused, product, platform);
    }

    @Transactional
    public void merge(String target, String source) {
        require(source != null && !source.equals(target), "请选择另一款应用");
        lock(target);
        Product main = product(target), other = product(source);
        var incoming = PLATFORMS.stream().map(s -> track(source, s))
                .filter(t -> t.identifier() != null).toList();
        if (incoming.size() != 1 || track(target, incoming.getFirst().platform()).identifier() != null)
            throw new Problem(409, "平台未绑定或主应用已有该平台，双方应用均已保留");
        var t = incoming.getFirst();
        String platform = t.platform();
        // 主应用原来整体暂停时，把限制留在原平台，避免联动关闭转入的正常平台。
        if (main.paused() && !other.paused() && !t.paused()) {
            db.update("UPDATE applications SET paused=true WHERE product_id=? AND identifier IS NOT NULL", target);
            db.update("UPDATE products SET paused=false WHERE id=?", target);
        }
        // 先释放唯一标识和当前版外键，搬迁原版本行，版本码和文件 ID 因此保持不变。
        db.update("UPDATE applications SET current_id=NULL,identifier=NULL WHERE product_id=?", source);
        db.update("UPDATE releases SET product_id=? WHERE product_id=?", target, source);
        db.update("UPDATE upload_requests SET product_id=? WHERE product_id=?", target, source);
        db.update("""
                UPDATE applications SET identifier=?,current_id=?,paused=?,revision=revision+1,last_change=?
                WHERE product_id=? AND platform=?
                """, t.identifier(), t.currentId(), other.paused() || t.paused(), tick(), target, platform);
        db.update("DELETE FROM share_links WHERE product_id=?", source);
        db.update("DELETE FROM applications WHERE product_id=?", source);
        db.update("DELETE FROM products WHERE id=?", source);
        refreshName(target);
    }

    private void refreshName(String product) {
        db.update("""
                UPDATE products SET name=(SELECT display_name FROM releases
                    WHERE product_id=? ORDER BY upload_order DESC LIMIT 1) WHERE id=?
                """, product, product);
    }

    Optional<Release> stored(String platform, String sha) {
        return db.query(RELEASE + " WHERE r.platform=? AND f.sha256=?",
                DataClassRowMapper.newInstance(Release.class), platform, sha).stream().findFirst();
    }

    Optional<byte[]> findIcon(String id) {
        return db.query("SELECT png FROM release_icons WHERE release_id=?",
                (rs, row) -> rs.getBytes(1), id).stream().findFirst();
    }

    byte[] icon(String id) {
        return findIcon(id).orElseThrow(() -> new Problem(404, "图标不存在"));
    }

    record Receipt(
            String requestId, String productId, String platform, String intent, String releaseId,
            String version, String build, boolean duplicated, boolean published, boolean skipped,
            String removedId, String removedIds, String identifier, boolean corrected) {}

    Optional<Receipt> receipt(String id) {
        return db.query("SELECT * FROM upload_requests WHERE request_id=?",
                DataClassRowMapper.newInstance(Receipt.class), id).stream().findFirst();
    }

    Optional<Receipt> replay(String id, String intent) {
        var saved = receipt(id);
        if (saved.isPresent() && !saved.get().intent().equals(intent))
            throw new Problem(409, "请求标识已用于不同文件或上传选项");
        return saved;
    }

    record Upload(String product, String platform, String notes, boolean publish, String requestId,
                  Long revision, String intent, long started) {}

    record PackageInfo(Metadata meta, byte[] icon) {}
    record Removal(String id, String version, String build, String sha256) {}
    record Plan(String productId, String productName, String reason, boolean corrected,
                String currentId, long revision, String duplicateId, boolean willPublish,
                boolean paused, List<Removal> removals) {}
    record Outcome(Receipt receipt, Plan changed) {}

    private String bound(String platform, String identifier) {
        return db.queryForList("SELECT product_id FROM applications WHERE platform=? AND identifier=?",
                String.class, platform, identifier).stream().findFirst().orElse(null);
    }

    private boolean vacant(String id, String platform) {
        return id != null && !db.queryForList("""
                SELECT product_id FROM applications WHERE product_id=? AND platform=? AND identifier IS NULL
                """, id, platform).isEmpty();
    }

    // 网页预览与提交、API 调用使用同一决策。页面传入的编号不能抢占已建立的绑定。
    @Transactional
    public Plan plan(Upload u, PackageStore.Pending file, Metadata meta) {
        lockCatalog();
        return decide(u, file, meta);
    }

    private Plan decide(Upload u, PackageStore.Pending file, Metadata meta) {
        String platform = u.platform();
        String target = bound(platform, meta.identifier());
        String reason = "matched";
        if (target == null) {
            String sibling = bound("ios".equals(platform) ? "android" : "ios", meta.identifier());
            if (vacant(sibling, platform)) {
                target = sibling;
                reason = "paired";
            } else if (vacant(u.product(), platform)) {
                target = u.product();
                reason = "selected";
            } else reason = "new";
        }
        boolean corrected = u.product() != null && !u.product().equals(target);
        Product owner = target == null ? null : product(target);
        Track t = target == null ? new Track(platform, null, null, 0, false, 0) : track(target, platform);
        List<Release> all = owner == null ? List.of() : versions(target, platform);
        String duplicate = all.stream().filter(r -> r.sha256().equals(file.sha256()))
                .map(Release::id).findFirst().orElse(null);
        boolean valid = meta.expiresAt() == null || meta.expiresAt().isAfter(OffsetDateTime.now());
        require(duplicate != null || valid, "签名已过期，请重新选包");
        // 旧客户端 revision 只代表它指定的应用。纠正归属后仍检查实际平台在上传期间的切版。
        boolean unchanged = t.lastChange() <= u.started() &&
                (u.revision() == null || corrected || u.product() == null || u.revision() == t.revision());
        boolean publish = u.publish() && duplicate == null && !"enterprise".equals(meta.signing()) && unchanged;
        var evicted = new HashSet<>(evictions(all, t.currentId(), maxVersions));
        var removals = duplicate == null ? all.reversed().stream().filter(r -> evicted.contains(r.id()))
                .map(r -> new Removal(r.id(), r.version(), r.build(), r.sha256())).toList() : List.<Removal>of();
        return new Plan(target, owner == null ? meta.name() : owner.name(), reason, corrected,
                t.currentId(), t.revision(), duplicate, publish, t.paused() || owner != null && owner.paused(), removals);
    }

    @Transactional(rollbackFor = Exception.class)
    public Outcome insert(Upload u, PackageStore.Pending file, PackageInfo info, Plan expected) throws IOException {
        lockCatalog();
        var saved = replay(u.requestId(), u.intent());
        if (saved.isPresent()) return new Outcome(saved.get(), null);
        Metadata meta = info.meta();
        Plan actual = decide(u, file, meta);
        // 比较每一个待清理 ID，不能只比较总数或第一个 ID。
        if (expected != null && !actual.equals(expected)) return new Outcome(null, actual);
        String target = actual.productId();
        if (target == null) target = create(meta.name()).id();
        String id = actual.duplicateId();
        boolean duplicate = id != null;
        if (!duplicate) {
            db.update("UPDATE applications SET identifier=? WHERE product_id=? AND platform=?",
                    meta.identifier(), target, u.platform());
            id = UUID.randomUUID().toString();
            store.commit(file, id);
            db.update("INSERT INTO package_files(id,bytes,sha256) VALUES (?,?,?)", id, file.size(), file.sha256());
            db.update("""
                    INSERT INTO releases(id,product_id,platform,version,build,signing,fingerprint,
                        expires_at,notes,display_name,minimum) VALUES (?,?,?,?,?,?,?,?,?,?,?)
                    """, id, target, u.platform(), meta.version(), meta.build(), meta.signing(),
                    meta.fingerprint(), meta.expiresAt(), u.notes(), meta.name(), meta.minimum());
            if (info.icon() != null)
                db.update("INSERT INTO release_icons(release_id,png) VALUES (?,?)", id, info.icon());
            if (!meta.signing().equals("enterprise"))
                db.update("INSERT INTO share_links(release_id,token) VALUES (?,?)", id, Secrets.token());
            if (actual.willPublish()) point(target, u.platform(), id);
            refreshName(target);
            for (var removed : actual.removals()) {
                db.update("DELETE FROM releases WHERE id=?", removed.id());
                db.update("DELETE FROM package_files WHERE id=?", removed.id());
                db.update("INSERT INTO cleanup_tasks(file_id) VALUES (?)", removed.id());
            }
        }
        var removed = actual.removals().stream().map(Removal::id).toList();
        db.update("""
                INSERT INTO upload_requests(request_id,product_id,platform,intent,release_id,version,build,
                    duplicated,published,skipped,removed_id,removed_ids,identifier,corrected)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, u.requestId(), target, u.platform(), u.intent(), id, meta.version(), meta.build(),
                duplicate, actual.willPublish(), !duplicate && u.publish() && !actual.willPublish(),
                removed.isEmpty() ? null : removed.getFirst(), String.join(",", removed),
                meta.identifier(), actual.corrected());
        return new Outcome(receipt(u.requestId()).orElseThrow(), null);
    }

    // 由新到旧的快照只包含上传前的版本。上传并发布时也保留切换前的当前版。
    static List<String> evictions(List<Release> versions, String current, int maximum) {
        if (versions.size() < maximum) return List.of();
        return versions.reversed().stream()
                .map(Release::id)
                .filter(id -> !id.equals(current))
                .limit(versions.size() - maximum + 1L)
                .toList();
    }
}
