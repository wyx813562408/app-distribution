package internal.distribution;

import org.springframework.core.io.*;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.util.HtmlUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

@RestController
class Downloads {
    private final JdbcTemplate db;
    private final Settings settings;
    private final PackageStore store;
    private final Catalog catalog;
    private final byte[] secret = Secrets.token().getBytes(StandardCharsets.US_ASCII);

    Downloads(JdbcTemplate db, Settings settings, PackageStore store, Catalog catalog) {
        this.db = db;
        this.settings = settings;
        this.store = store;
        this.catalog = catalog;
    }

    // 登录和安装前仅需公开显示参数，不能把整个 Settings 序列化给浏览器。
    @GetMapping("/site")
    Map<String, Object> site() {
        return Map.of("name", settings.siteName(), "maxVersions", settings.maxVersions());
    }

    record Source(Product product, Release version) {}

    record Option(
            String platform,
            String status,
            String version,
            String build,
            long bytes,
            String notes,
            String url,
            String name,
            String minimum,
            String icon) {}

    record Landing(String name, boolean fixed, List<Option> options) {}

    private Source source(String token) {
        if (!settings.downloads()) throw new Problem(503, "下载服务维护中");
        var links =
                db.queryForList(
                        "SELECT product_id,release_id FROM share_links WHERE token=?", token);
        if (links.size() != 1) throw new Problem(410, "分享链接已失效，请索取新二维码");
        String id = (String) links.getFirst().get("release_id");
        var release = id == null ? null : catalog.release(id);
        var product =
                catalog.product(
                        release == null
                                ? (String) links.getFirst().get("product_id")
                                : release.productId());
        if (product.paused()) throw new Problem(423, "已暂停分发");
        if (release != null && catalog.track(product.id(), release.platform()).paused())
            throw new Problem(423, "该平台已暂停分发");
        return new Source(product, release);
    }

    @GetMapping(value = "/s/{token}", produces = "text/html;charset=UTF-8")
    ResponseEntity<Resource> page(@PathVariable String token) {
        int status = 200;
        try {
            source(token);
        } catch (Problem p) {
            status = p.status;
        }
        return ResponseEntity.status(status)
                .body(new ClassPathResource("static/mobile/index.html"));
    }

    @GetMapping("/share/{token}")
    Landing landing(@PathVariable String token) {
        var src = source(token);
        List<Option> options = new ArrayList<>();
        if (src.version() != null) options.add(option(token, src.version()));
        else
            for (String platform : Catalog.PLATFORMS) {
                Track track = catalog.track(src.product().id(), platform);
                String id = track.currentId();
                options.add(
                        track.paused() || id == null
                                ? unavailable(platform, track.paused() ? "paused" : "empty")
                                : option(token, catalog.release(id)));
            }
        // 全局产品名可能来自刚上传的试装包，固定入口只使用可见版本的资料。
        String title = options.stream().map(Option::name).filter(Objects::nonNull)
                .findFirst().orElse("应用安装");
        return new Landing(title, src.version() == null, options);
    }

    private Option unavailable(String platform, String state) {
        return new Option(platform, state, null, null, 0, null, null, null, null, null);
    }

    private Option option(String token, Release r) {
        String state = r.status();
        if (r.ready() && !store.read(r.id()).isReadable()) state = "missing";
        if (!"ready".equals(state))
            return unavailable(r.platform(), state);
        long expires = Instant.now().getEpochSecond() + 7200;
        String base = base(token, r.id(), expires, sign(token, r.id(), expires));
        String url = base
                        + (r.platform().equals("ios") ? "/manifest.plist" : "/file.apk");
        return new Option(r.platform(), state, r.version(), r.build(), r.bytes(), r.notes(), url,
                r.displayName(), r.minimum(), r.hasIcon() ? base + "/icon.png" : null);
    }

    private String base(String token, String id, long expires, String mac) {
        return settings.origin() + "/share/" + token + "/" + id + "/" + expires + "/" + mac;
    }

    // 临时地址同时绑定入口和包。切版不会把旧清单指向新文件，重置入口则立即阻止后续请求。
    private String sign(String token, String id, long expires) {
        try {
            Mac hmac = Mac.getInstance("HmacSHA256");
            hmac.init(new SecretKeySpec(secret, "HmacSHA256"));
            byte[] data = (token + "." + id + "." + expires).getBytes(StandardCharsets.UTF_8);
            return Base64.getUrlEncoder().withoutPadding().encodeToString(hmac.doFinal(data));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private Release validate(String token, String id, long expires, String mac) {
        if (expires <= Instant.now().getEpochSecond()
                || !Secrets.matches(sign(token, id, expires), mac))
            throw new Problem(410, "安装地址过期，请重新扫码");
        var src = source(token);
        Release r = catalog.release(id);
        if (catalog.track(r.productId(), r.platform()).paused())
            throw new Problem(423, "该平台已暂停分发");
        if (!src.product().id().equals(r.productId())
                || src.version() != null && !src.version().id().equals(id)
                || !r.ready()
                || !store.read(id).isReadable()) throw new Problem(410, "该版本已不可下载");
        return r;
    }

    private static final String ENTRY = "/share/{token}/{id}/{expires}/{mac}";

    @GetMapping(value=ENTRY + "/icon.png", produces="image/png")
    byte[] image(@PathVariable String token, @PathVariable String id,
            @PathVariable long expires, @PathVariable String mac) {
        return catalog.icon(validate(token, id, expires, mac).id());
    }

    @GetMapping(ENTRY + "/manifest.plist")
    ResponseEntity<byte[]> manifest(
            @PathVariable String token,
            @PathVariable String id,
            @PathVariable long expires,
            @PathVariable String mac) {
        var r = validate(token, id, expires, mac);
        if (!r.signing().equals("adhoc")) throw new Problem(404, "没有安装清单");
        String xml =
                """
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict><key>items</key><array><dict>
<key>assets</key><array><dict><key>kind</key><string>software-package</string>
<key>url</key><string>%s</string></dict></array>
<key>metadata</key><dict>
<key>bundle-identifier</key><string>%s</string>
<key>bundle-version</key><string>%s</string>
<key>kind</key><string>software</string>
<key>title</key><string>%s</string>
</dict></dict></array></dict></plist>
"""
                        .formatted(
                                escape(base(token, id, expires, mac) + "/file.ipa"),
                                escape(r.identifier()),
                                escape(r.build()),
                                escape(r.displayName()));
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_XML)
                .body(xml.getBytes(StandardCharsets.UTF_8));
    }

    private String escape(String text) {
        return HtmlUtils.htmlEscape(text, StandardCharsets.UTF_8.name()).replace("&#39;", "&apos;");
    }

    @GetMapping(ENTRY + "/file.{ext}")
    ResponseEntity<Resource> file(
            @PathVariable String token,
            @PathVariable String id,
            @PathVariable long expires,
            @PathVariable String mac,
            @PathVariable String ext)
            throws IOException {
        Release r = validate(token, id, expires, mac);
        boolean apk = r.signing().equals("apk");
        if (!(apk ? "apk" : "ipa").equals(ext)) throw new Problem(404, "文件类型不符");
        Resource file = store.read(id);
        if (file.contentLength() != r.bytes()) throw new Problem(503, "文件不完整，请联系管理员");
        // Spring MVC 会把合法的单段 Range 转成 ResourceRegion，续传也必须先通过上面的校验。
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=app." + ext)
                .contentType(
                        apk
                                ? MediaType.parseMediaType(
                                        "application/vnd.android.package-archive")
                                : MediaType.APPLICATION_OCTET_STREAM)
                .body(file);
    }
}
