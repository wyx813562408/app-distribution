package internal.distribution;

import static internal.distribution.Problem.require;

import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpSession;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.time.*;
import java.util.*;

@RestController
@RequestMapping("/api/previews")
class Previews {
    private final Catalog catalog;
    private final PackageStore store;
    private final Management management;
    private final Map<String, Draft> drafts = new HashMap<>();

    Previews(Catalog catalog, PackageStore store, Management management) {
        this.catalog = catalog;
        this.store = store;
        this.management = management;
    }

    record Options(String product, boolean publish) {}
    record Confirm(String check, String notes) {}
    record Draft(String session, String id, Instant expires, String platform, PackageStore.Pending file,
                 Catalog.PackageInfo info, Options options, Catalog.Plan plan, String check) {}
    record Preview(String requestId, String check, Instant expires, String platform,
                   String name, String minimum, String icon, String identifier, String version,
                   String build, String signing, String fingerprint, OffsetDateTime expiresAt,
                   long bytes, String sha256, Catalog.Plan plan) {}
    record Submitted(Management.Result result, Preview changed) {}

    private Preview remember(Draft draft, Options options, Catalog.Plan plan) {
        var d = new Draft(draft.session(), draft.id(), draft.expires(), draft.platform(),
                draft.file(), draft.info(), options, plan, Secrets.token());
        drafts.put(d.id(), d);
        var m = d.info().meta();
        String icon = d.info().icon() == null ? null : Base64.getEncoder().encodeToString(d.info().icon());
        return new Preview(d.id(), d.check(), d.expires(), d.platform(), m.name(), m.minimum(),
                icon, m.identifier(), m.version(), m.build(), m.signing(), m.fingerprint(),
                m.expiresAt(), d.file().size(), d.file().sha256(), plan);
    }

    private Catalog.Upload upload(Draft d, Options options, String notes) {
        // 管理员可以查看新结果后再次确认，不能沿用 API 的静默降级逻辑。
        return Management.options(options.product(), d.platform(), d.id(), notes, options.publish(),
                null, d.file(), Long.MAX_VALUE);
    }

    private Preview plan(Draft d, Options options) {
        return remember(d, options, catalog.plan(upload(d, options, ""), d.file(), d.info().meta()));
    }

    @PostMapping
    Preview start(HttpSession session, @RequestParam String requestId, @RequestParam MultipartFile file,
            @RequestParam(required=false) String product, @RequestParam(defaultValue="false") boolean publish) {
        Management.validateId(requestId);
        String platform = Management.platform(file);
        try {
            var pending = store.stage(file);
            try {
                // 慢文件校验在锁外进行，只有登记、重算或消费暂存文件时才串行。
                var info = management.inspect(platform, pending);
                synchronized (this) {
                    expire();
                    if (drafts.containsKey(requestId) || catalog.receipt(requestId).isPresent())
                        throw new Problem(409, "本次请求已存在，请查询回执或重新选包");
                    long used = drafts.values().stream().mapToLong(d -> d.file().size()).sum();
                    if (drafts.size() >= 16 || used + pending.size() > (2L << 30))
                        throw new Problem(429, "暂存空间已满，请取消其他预览或稍后再试");
                    var d = new Draft(session.getId(), requestId, Instant.now().plusSeconds(1800),
                            platform, pending, info, null, null, null);
                    return plan(d, new Options(product, publish));
                }
            } catch (RuntimeException failure) {
                pending.close();
                throw failure;
            }
        } catch (IOException e) {
            throw new Problem(507, "暂存失败，请检查磁盘空间");
        }
    }

    private Draft requireDraft(HttpSession session, String id) {
        expire();
        var draft = drafts.get(id);
        if (draft == null || !draft.session().equals(session.getId()))
            throw new Problem(410, "预览已过期或不属于此会话，请重新选择安装包");
        return draft;
    }

    @PostMapping("/{id}/options")
    synchronized Preview update(HttpSession session, @PathVariable String id, @RequestBody Options options) {
        return plan(requireDraft(session, id), options);
    }

    @PostMapping("/{id}/confirm")
    synchronized Submitted confirm(HttpSession session, @PathVariable String id, @RequestBody Confirm data) {
        var d = requireDraft(session, id);
        require(Secrets.matches(d.check(), data.check()), "预览已更新，请核对最新结果");
        var upload = upload(d, d.options(), Objects.toString(data.notes(), ""));
        try {
            var result = catalog.insert(upload, d.file(), d.info(), d.plan());
            if (result.changed() != null)
                return new Submitted(null, remember(d, d.options(), result.changed()));
            discard(id);
            return new Submitted(management.completed(result.receipt()), null);
        } catch (IOException e) {
            throw new Problem(507, "无法保存文件，请检查磁盘并查询上传结果");
        }
    }

    @PostMapping("/{id}/cancel")
    synchronized void cancel(HttpSession session, @PathVariable String id) {
        discard(requireDraft(session, id).id());
    }

    private void discard(String id) {
        try {
            drafts.remove(id).file().close();
        } catch (IOException e) {
            org.slf4j.LoggerFactory.getLogger(Previews.class).warn("暂存文件等待后台回收");
        }
    }

    @Scheduled(fixedDelay=60000)
    synchronized void expire() {
        var now = Instant.now();
        drafts.values().stream().filter(d -> !d.expires().isAfter(now))
                .map(Draft::id).toList().forEach(this::discard);
    }

    @PreDestroy
    synchronized void shutdown() {
        List.copyOf(drafts.keySet()).forEach(this::discard);
    }
}
