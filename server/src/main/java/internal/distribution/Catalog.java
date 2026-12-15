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
        String identifier) {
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

record Track(String platform, String identifier, String currentId, long revision) {}

record Product(String id, String name, boolean paused, String token) {}

@Service
class Catalog {
    static final List<String> PLATFORMS = List.of("android", "ios");
    private final JdbcTemplate db;
    private final PackageStore store;
    private static final String RELEASE =
            """
            SELECT r.*, f.bytes, f.sha256, l.token, a.identifier FROM releases r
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

    private void lock(String product) {
        if (db.queryForList("SELECT id FROM products WHERE id=? FOR UPDATE", product).isEmpty())
            throw new Problem(404, "应用不存在");
    }

    private String name(String name) {
        require(name != null && !name.isBlank() && name.length() <= 64, "请输入 1 至 64 个字符的应用名称");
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
        if (name != null) db.update("UPDATE products SET name=? WHERE id=?", name(name), id);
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
                "UPDATE applications SET current_id=?, revision=revision+1 WHERE product_id=? AND"
                    + " platform=?",
                id,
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

    record Receipt(
            String requestId,
            String productId,
            String platform,
            String intent,
            String releaseId,
            String version,
            String build,
            boolean duplicated,
            boolean published,
            boolean skipped,
            String removedId) {}

    Optional<Receipt> receipt(String id) {
        return db
                .query(
                        "SELECT * FROM upload_requests WHERE request_id=?",
                        DataClassRowMapper.newInstance(Receipt.class),
                        id)
                .stream()
                .findFirst();
    }

    Optional<Receipt> replay(String id, String intent) {
        var saved = receipt(id);
        if (saved.isPresent() && !saved.get().intent().equals(intent))
            throw new Problem(409, "请求标识已用于不同文件或上传选项");
        return saved;
    }

    private Receipt save(Receipt r) {
        db.update(
                """
INSERT INTO upload_requests(request_id,product_id,platform,intent,release_id,version,build,
    duplicated,published,skipped,removed_id) VALUES (?,?,?,?,?,?,?,?,?,?,?)
""",
                r.requestId(),
                r.productId(),
                r.platform(),
                r.intent(),
                r.releaseId(),
                r.version(),
                r.build(),
                r.duplicated(),
                r.published(),
                r.skipped(),
                r.removedId());
        return r;
    }

    record Upload(
            String product,
            String platform,
            String notes,
            boolean publish,
            String requestId,
            long revision,
            String intent) {}

    private Optional<Receipt> duplicate(Upload u, PackageStore.Pending file, List<Release> all) {
        return all.stream()
                .filter(old -> file.sha256().equals(old.sha256()))
                .findFirst()
                .map(
                        old ->
                                save(
                                        new Receipt(
                                                u.requestId(),
                                                u.product(),
                                                u.platform(),
                                                u.intent(),
                                                old.id(),
                                                old.version(),
                                                old.build(),
                                                true,
                                                false,
                                                false,
                                                null)));
    }

    @Transactional
    public Optional<Receipt> existing(Upload u, PackageStore.Pending file) {
        // 先按内容复用已保存的包，即使旧包后来过期，仍应返回原状态。
        lock(u.product());
        var saved = replay(u.requestId(), u.intent());
        if (saved.isPresent()) return saved;
        return duplicate(u, file, versions(u.product(), u.platform()));
    }

    @Transactional(rollbackFor = Exception.class)
    public Receipt insert(Upload u, PackageStore.Pending file, Metadata meta) throws IOException {
        // 文件解析在事务外，同一应用的名额、当前指针和链接则串行提交。
        lock(u.product());
        var saved = replay(u.requestId(), u.intent());
        if (saved.isPresent()) return saved.get();
        Track track = track(u.product(), u.platform());
        List<Release> all = versions(u.product(), u.platform());
        var duplicate = duplicate(u, file, all);
        if (duplicate.isPresent()) return duplicate.get();
        if (track.identifier() == null)
            db.update(
                    "UPDATE applications SET identifier=? WHERE product_id=? AND platform=?",
                    meta.identifier(),
                    u.product(),
                    u.platform());
        else require(track.identifier().equals(meta.identifier()), "包标识与该应用已绑定的标识不一致");

        String id = UUID.randomUUID().toString();
        store.commit(file, id);
        db.update(
                "INSERT INTO package_files(id,bytes,sha256) VALUES (?,?,?)",
                id,
                file.size(),
                file.sha256());
        db.update(
                """
INSERT INTO releases(id,product_id,platform,version,build,signing,fingerprint,expires_at,notes)
VALUES (?,?,?,?,?,?,?,?,?)
""",
                id,
                u.product(),
                u.platform(),
                meta.version(),
                meta.build(),
                meta.signing(),
                meta.fingerprint(),
                meta.expiresAt(),
                u.notes());
        boolean available = !meta.signing().equals("enterprise");
        if (available)
            db.update(
                    "INSERT INTO share_links(release_id,token) VALUES (?,?)", id, Secrets.token());
        // 慢上传期间若管理员切版，只生成试装版，回执标记未执行发布。
        boolean published = available && u.publish() && track.revision() == u.revision();
        if (published) point(u.product(), u.platform(), id);

        // 调低上限后在下一次有效上传中清理多余名额。回执沿用最早被淘汰的 ID。
        var evicted = evictions(all, track.currentId(), maxVersions);
        for (var removed : evicted) {
            db.update("DELETE FROM releases WHERE id=?", removed);
            db.update("DELETE FROM package_files WHERE id=?", removed);
            db.update("INSERT INTO cleanup_tasks(file_id) VALUES (?)", removed);
        }
        return save(
                new Receipt(
                        u.requestId(),
                        u.product(),
                        u.platform(),
                        u.intent(),
                        id,
                        meta.version(),
                        meta.build(),
                        false,
                        published,
                        u.publish() && !published,
                        evicted.isEmpty() ? null : evicted.getFirst()));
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
