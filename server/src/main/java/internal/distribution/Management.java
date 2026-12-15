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

    @PostMapping("/uploads")
    Result upload(
            @RequestParam String product,
            @RequestParam String requestId,
            @RequestParam MultipartFile file,
            @RequestParam(defaultValue = "") String notes,
            @RequestParam(defaultValue = "false") boolean publish,
            @RequestParam(required = false) Long revision,
            @RequestHeader(value = "Authorization", required = false) String auth) {
        require(requestId.matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}"), "请提供小写 UUID 请求标识");
        require(notes.length() <= 4000 && !notes.contains("\0"), "更新说明最多 4000 字符");
        String name = Objects.toString(file.getOriginalFilename(), "").toLowerCase(Locale.ROOT);
        require(name.endsWith(".apk") || name.endsWith(".ipa"), "请选择 APK 或 IPA 文件");
        String platform = name.endsWith(".apk") ? "android" : "ios";
        Track before = catalog.track(product, platform);
        try (var pending = store.stage(file)) {
            String intent =
                    Secrets.digest(
                            String.join(
                                    "|",
                                    product,
                                    platform,
                                    pending.sha256(),
                                    Boolean.toString(publish),
                                    String.valueOf(revision),
                                    notes));
            var upload =
                    new Catalog.Upload(
                            product,
                            platform,
                            notes,
                            publish,
                            requestId,
                            revision == null ? before.revision() : revision,
                            intent);
            var saved = catalog.existing(upload, pending);
            if (saved.isPresent()) return result(saved.get());
            var meta = inspector.read(pending.path(), platform);
            if (auth != null && !accounts.keyMatches(auth)) throw new Problem(401, "上传密钥已失效");
            var receipt = catalog.insert(upload, pending, meta);
            // 只有事务代理返回成功后，旧文件才可被回收。
            if (receipt.removedId() != null) cleanup.drain();
            return result(receipt);
        } catch (IOException e) {
            throw new Problem(507, "无法写入文件，请检查磁盘并查询上传结果");
        }
    }

    record Result(
            String requestId,
            String releaseId,
            String platform,
            String version,
            String build,
            boolean duplicated,
            boolean published,
            boolean skipped,
            String removedId,
            boolean current,
            String status,
            String link) {}

    @GetMapping("/uploads/{id}")
    Result query(@PathVariable String id) {
        return result(catalog.receipt(id).orElseThrow(() -> new Problem(404, "暂无回执，上传可能仍在处理中")));
    }

    private Result result(Catalog.Receipt r) {
        Release release =
                catalog.versions(r.productId(), r.platform()).stream()
                        .filter(v -> v.id().equals(r.releaseId()))
                        .findFirst()
                        .orElse(null);
        String status = release == null ? "removed" : release.status();
        boolean current =
                r.releaseId().equals(catalog.track(r.productId(), r.platform()).currentId());
        if ("ready".equals(status)
                && (catalog.product(r.productId()).paused() || !settings.downloads()))
            status = "paused";
        return new Result(
                r.requestId(),
                r.releaseId(),
                r.platform(),
                r.version(),
                r.build(),
                r.duplicated(),
                r.published(),
                r.skipped(),
                r.removedId(),
                current,
                status,
                "ready".equals(status) ? settings.link(release.token()) : null);
    }
}
