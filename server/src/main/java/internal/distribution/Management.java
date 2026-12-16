package internal.distribution;

import static internal.distribution.Problem.require;

import com.google.zxing.*;
import com.google.zxing.qrcode.QRCodeWriter;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.awt.image.BufferedImage;
import java.io.*;
import java.util.*;
import java.time.OffsetDateTime;

import javax.imageio.ImageIO;

@RestController
@RequestMapping("/api")
class Management {
    private final Catalog catalog;
    private final Settings settings;
    private final JdbcTemplate db;
    private final PackageStore store;
    private final Cleanup cleanup;
    private final Inspector inspector;
    private final Accounts accounts;

    Management(
            Catalog catalog,
            Settings settings,
            JdbcTemplate db,
            PackageStore store,
            Cleanup cleanup,
            Inspector inspector,
            Accounts accounts) {
        this.catalog = catalog;
        this.settings = settings;
        this.db = db;
        this.store = store;
        this.cleanup = cleanup;
        this.inspector = inspector;
        this.accounts = accounts;
    }

    record Edit(String name, Boolean paused, Boolean reset) {}

    record Merge(String source) {}

    @PostMapping("/products/{product}/merge")
    void merge(@PathVariable String product, @RequestBody Merge body) {
        catalog.merge(product, body.source());
    }

    @PostMapping("/products/{product}/channels/{platform}")
    void pause(@PathVariable String product, @PathVariable String platform, @RequestBody Edit body) {
        require(body.paused() != null, "请选择平台状态");
        catalog.pause(product, platform, body.paused());
    }

    @GetMapping(value="/icons/{id}", produces="image/png")
    byte[] icon(@PathVariable String id) {
        return catalog.icon(id);
    }

    record Change(String action, Long revision, String replacement) {}

    record Version(Release data, String status, String link) {}

    record Channel(Track track, List<Version> versions) {}

    record Detail(Product product, String link, List<Channel> channels) {}

    private Version view(Release r) {
        return new Version(r, r.status(), r.ready() ? settings.link(r.token()) : null);
    }

    @GetMapping("/products")
    Map<String, Object> list() {
        var products =
                catalog.list().stream()
                        .map(
                                p ->
                                        new Detail(
                                                p,
                                                settings.link(p.token()),
                                                Catalog.PLATFORMS.stream()
                                                        .map(
                                                                platform ->
                                                                        new Channel(
                                                                                catalog.track(
                                                                                        p.id(),
                                                                                        platform),
                                                                                catalog
                                                                                        .versions(
                                                                                                p
                                                                                                        .id(),
                                                                                                platform)
                                                                                        .stream()
                                                                                        .map(
                                                                                                this
                                                                                                        ::view)
                                                                                        .toList()))
                                                        .toList()))
                        .toList();
        return Map.of(
                "products",
                products,
                "pending",
                db.queryForObject("SELECT count(*) FROM cleanup_tasks", Long.class),
                "downloads",
                settings.downloads());
    }

    @PostMapping("/cleanup")
    void clean() {
        cleanup.drain();
    }

    @PostMapping("/products")
    Product create(@RequestBody Edit edit) {
        return catalog.create(edit.name());
    }

    @PostMapping("/products/{product}")
    void edit(@PathVariable String product, @RequestBody Edit edit) {
        catalog.edit(product, edit.name(), edit.paused(), Boolean.TRUE.equals(edit.reset()));
    }

    @PostMapping("/products/{product}/releases/{release}")
    void change(
            @PathVariable String product,
            @PathVariable String release,
            @RequestBody Change change) {
        catalog.change(product, release, change.action(), change.revision(), change.replacement());
    }

    @GetMapping(value = "/qr/{token}", produces = "image/png")
    byte[] qr(@PathVariable String token) throws WriterException, IOException {
        if (db.queryForObject("SELECT count(*) FROM share_links WHERE token=?", Long.class, token)
                == 0) throw new Problem(404, "链接已重置");
        var matrix =
                new QRCodeWriter().encode(settings.link(token), BarcodeFormat.QR_CODE, 600, 600);
        var image = new BufferedImage(600, 600, BufferedImage.TYPE_BYTE_BINARY);
        for (int y = 0; y < 600; ++y)
            for (int x = 0; x < 600; ++x) image.setRGB(x, y, matrix.get(x, y) ? 0 : 0xffffff);
        var bytes = new ByteArrayOutputStream();
        ImageIO.write(image, "png", bytes);
        return bytes.toByteArray();
    }

    static String platform(MultipartFile file) {
        String name = Objects.toString(file.getOriginalFilename(), "").toLowerCase(Locale.ROOT);
        require(name.endsWith(".apk") || name.endsWith(".ipa"), "请选择 APK 或 IPA 文件");
        return name.endsWith(".apk") ? "android" : "ios";
    }

    static void validateId(String requestId) {
        require(requestId != null && requestId.matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}"),
                "请提供小写 UUID 请求标识");
    }

    static Catalog.Upload options(String product, String platform, String requestId, String notes,
            boolean publish, Long revision, PackageStore.Pending pending, long started) {
        validateId(requestId);
        require(notes != null && notes.length() <= 4000 && !notes.contains("\0"), "更新说明最多 4000 字符");
        if (product != null && product.isBlank()) product = null;
        // 保留旧版指定 product 的请求摘要，回执重试不依赖当前归属。
        String intent = Secrets.digest(String.join("|", Objects.toString(product, ""), platform,
                pending.sha256(), Boolean.toString(publish), String.valueOf(revision), notes));
        return new Catalog.Upload(product, platform, notes, publish, requestId, revision, intent, started);
    }

    Catalog.PackageInfo inspect(String platform, PackageStore.Pending pending) {
        // 已验签过的相同字节直接复用原快照，过期或下架的重复包也不会再次发布。
        var known = catalog.stored(platform, pending.sha256());
        if (known.isPresent()) {
            Release r = known.get();
            return new Catalog.PackageInfo(new Metadata(r.identifier(), r.version(), r.build(),
                    r.signing(), r.fingerprint(), r.expiresAt(), r.displayName(), r.minimum(), null),
                    r.hasIcon() ? catalog.icon(r.id()) : null);
        }
        Metadata m = inspector.read(pending.path(), platform);
        return new Catalog.PackageInfo(m, Thumbnails.read(pending.path(), m.iconEntry()));
    }

    @PostMapping("/uploads")
    Result upload(
            @RequestParam(required = false) String product,
            @RequestParam String requestId,
            @RequestParam MultipartFile file,
            @RequestParam(defaultValue = "") String notes,
            @RequestParam(defaultValue = "false") boolean publish,
            @RequestParam(required = false) Long revision,
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestAttribute("uploadStart") long started) {
        validateId(requestId);
        String platform = platform(file);
        try (var pending = store.stage(file)) {
            var u = options(product, platform, requestId, notes, publish, revision, pending, started);
            var saved = catalog.replay(requestId, u.intent());
            if (saved.isPresent()) return result(saved.get());
            var info = inspect(platform, pending);
            if (auth != null && !accounts.keyMatches(auth)) throw new Problem(401, "上传密钥已失效");
            return completed(catalog.insert(u, pending, info, null).receipt());
        } catch (IOException e) {
            throw new Problem(507, "无法写入文件，请检查磁盘并查询上传结果");
        }
    }

    Result completed(Catalog.Receipt receipt) {
        // 只有事务代理返回成功后，旧文件才可被回收。
        if (receipt.removedId() != null) cleanup.drain();
        return result(receipt);
    }

    record Result(
            String requestId, String releaseId, String platform, String version, String build,
            boolean duplicated, boolean published, boolean skipped, String removedId, boolean current,
            String status, String link, String productId, String productName, String identifier,
            boolean corrected, List<String> removedIds,
            String name, String icon, String minimum, String signing, String fingerprint,
            OffsetDateTime expiresAt, Long bytes, String sha256, OffsetDateTime uploadedAt) {}

    @GetMapping("/uploads/{id}")
    Result query(@PathVariable String id) {
        return result(catalog.receipt(id).orElseThrow(() -> new Problem(404, "暂无回执，上传可能仍在处理中")));
    }

    private Result result(Catalog.Receipt r) {
        var product = catalog.product(r.productId());
        var track = catalog.track(product.id(), r.platform());
        Release release = catalog.versions(product.id(), r.platform()).stream()
                .filter(v -> v.id().equals(r.releaseId())).findFirst().orElse(null);
        String status = release == null ? "removed" : release.status();
        if ("ready".equals(status) && (product.paused() || track.paused() || !settings.downloads()))
            status = "paused";
        // 应用可能刚改名、切版或合并。回执只展示本次命中的版本，已清理时不借用其他版本的资料。
        String icon = release != null && release.hasIcon()
                ? catalog.findIcon(release.id()).map(Thumbnails::forReceipt).orElse(null) : null;
        return new Result(r.requestId(), r.releaseId(), r.platform(), r.version(), r.build(),
                r.duplicated(), r.published(), r.skipped(), r.removedId(),
                r.releaseId().equals(track.currentId()), status,
                "ready".equals(status) ? settings.link(release.token()) : null,
                product.id(), product.name(), r.identifier(), r.corrected(),
                r.removedIds() == null || r.removedIds().isEmpty() ? List.of() : List.of(r.removedIds().split(",")),
                release == null ? null : release.displayName(), icon,
                release == null ? null : release.minimum(),
                release == null ? null : release.signing(),
                release == null ? null : release.fingerprint(),
                release == null ? null : release.expiresAt(),
                release == null ? null : release.bytes(),
                release == null ? null : release.sha256(),
                release == null ? null : release.uploadedAt());
    }
}
