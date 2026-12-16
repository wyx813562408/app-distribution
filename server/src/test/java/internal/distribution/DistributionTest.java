package internal.distribution;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import org.junit.jupiter.api.*;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.nio.file.*;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.*;

@SpringBootTest(
        properties = {
            "spring.datasource.url=${TEST_DB_URL:jdbc:h2:mem:dist;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1}",
            "spring.datasource.username=${TEST_DB_USER:sa}",
            "spring.datasource.password=${TEST_DB_PASSWORD:}",
            "ADMIN_PASSWORD=${random.uuid}",
            "distribution.storage=target/test-data-${random.uuid}",
            "distribution.origin=https://test.invalid",
            "distribution.reserve=0"
        })
class DistributionTest {
    @Autowired Management management;
    @Autowired Previews previews;
    @Autowired Catalog catalog;
    @Autowired org.springframework.jdbc.core.JdbcTemplate db;
    @Autowired Downloads downloads;
    @Autowired PackageStore store;
    @Autowired Accounts accounts;
    @Autowired Access access;
    @Autowired WebApplicationContext context;
    @MockitoBean Inspector inspector;
    MockMvc mvc;
    Product p;
    String tag;

    @BeforeEach
    void setup() {
        tag = UUID.randomUUID().toString();
        p = catalog.create("示例 & <应用>");
        mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(access).build();
        Mockito.when(inspector.read(any(), any()))
                .thenAnswer(
                        call -> {
                            String data = Files.readString(call.getArgument(0, Path.class));
                            if (data.equals("invalid")) throw new Problem(422, "解析失败");
                            boolean ios = call.getArgument(1).equals("ios");
                            return new Metadata(
                                    "app." + tag,
                                    "1.0",
                                    "10",
                                    ios ? (data.equals("ent") ? "enterprise" : "adhoc") : "apk",
                                    Secrets.digest("signer"),
                                    ios ? OffsetDateTime.now().plusDays(1) : null,
                                    "示例 & <应用>", ios ? "17.0" : "26", null);
                        });
    }

    Management.Result upload(String data, boolean publish) {
        return send(data, "x.apk", publish, UUID.randomUUID().toString());
    }

    Management.Result ios(String data) {
        return send(data, "x.ipa", true, UUID.randomUUID().toString());
    }

    Management.Result send(String data, String filename, boolean publish, String request) {
        return management.upload(
                p.id(),
                request,
                new MockMultipartFile("file", filename, null, data.getBytes()),
                "更新说明",
                publish,
                null,
                null, catalog.clock());
    }

    Track current() {
        return catalog.track(p.id(), "android");
    }

    List<Release> versions() {
        return catalog.versions(p.id(), "android");
    }

    void change(String id, String action, String replacement) {
        catalog.change(p.id(), id, action, current().revision(), replacement);
    }

    @Test
    void trialRollbackAndRetention() {
        var original = upload("0", true);
        var other = ios("test");
        var second = upload("1", true);
        for (int n = 2; n <= 4; n++) upload("" + n, true);
        change(original.releaseId(), "publish", null);
        assertThrows(Problem.class, () -> upload("invalid", true));
        var duplicate = send("1", "renamed.apk", true, UUID.randomUUID().toString());
        assertTrue(duplicate.duplicated());
        assertFalse(duplicate.published());
        assertEquals(5, versions().size());
        var result = upload("5", false);
        assertEquals(second.releaseId(), result.removedId());
        assertFalse(store.read(second.releaseId()).exists());
        assertEquals(original.releaseId(), current().currentId());
        assertEquals(other.releaseId(), catalog.track(p.id(), "ios").currentId());
        var removed = management.query(second.requestId());
        assertEquals("removed", removed.status());
        assertNull(removed.name());
        assertNull(removed.sha256());
        assertNull(removed.icon());
        assertNull(removed.link());
        assertEquals("removed", send("1", "x.apk", true, second.requestId()).status());
        assertEquals(5, versions().size());
        assertEquals(result.releaseId(), versions().getFirst().id());
        upload("6", true);
        assertTrue(versions().stream().anyMatch(r -> r.id().equals(original.releaseId())));
    }

    @Test
    void withdrawalRetryAndConflicts() {
        var a = upload("a", false);
        var b = upload("b", true);
        long stale = current().revision();
        change(b.releaseId(), "withdraw", a.releaseId());
        assertThrows(
                Problem.class, () -> catalog.change(p.id(), a.releaseId(), "publish", stale, null));
        assertThrows(Problem.class, () -> send("a", "x.apk", true, b.requestId()));
        assertThrows(Problem.class, () -> send("b", "x.apk", false, b.requestId()));
        var replay = send("b", "y.apk", true, b.requestId());
        assertTrue(replay.published());
        assertFalse(replay.current());
        assertNull(replay.link());
        assertNull(upload("b", true).link());
        assertEquals(a.releaseId(), current().currentId());
        var wrong = ios("ipa");
        assertThrows(Problem.class, () -> change(a.releaseId(), "withdraw", wrong.releaseId()));
        change(a.releaseId(), "withdraw", null);
        assertNull(current().currentId());
        assertEquals("empty", downloads.landing(p.token()).options().getFirst().status());
    }

    String path(String url) {
        return java.net.URI.create(url).getPath();
    }

    String entry(String token, int index) {
        return path(downloads.landing(token).options().get(index).url());
    }

    @Test
    void rangesPauseResetAndWithdraw() throws Exception {
        var a = upload("abcdef", true);
        String fixed = entry(p.token(), 0);
        String exact = entry(catalog.release(a.releaseId()).token(), 0);
        mvc.perform(get(fixed).header("Range", "bytes=1-3"))
                .andExpect(status().isPartialContent())
                .andExpect(content().string("bcd"));
        mvc.perform(get(fixed).header("Range", "bytes=50-"))
                .andExpect(status().isRequestedRangeNotSatisfiable());
        catalog.edit(p.id(), null, true, false);
        mvc.perform(get(exact).header("Range", "bytes=0-")).andExpect(status().isLocked());
        assertNull(management.query(a.requestId()).link());
        catalog.edit(p.id(), null, false, true);
        mvc.perform(get(fixed)).andExpect(status().isGone());
        mvc.perform(get(exact)).andExpect(status().isOk());
        change(a.releaseId(), "withdraw", null);
        mvc.perform(get(exact)).andExpect(status().isGone());
    }

    @Test
    void manifestPinningAndEnterpriseIsolation() throws Exception {
        var a = ios("ipa1");
        String fixed = entry(p.token(), 1);
        String exact = entry(catalog.release(a.releaseId()).token(), 0);
        var enterprise = ios("ent");
        assertNull(enterprise.link());
        assertNull(catalog.release(enterprise.releaseId()).token());
        assertFalse(enterprise.published());
        assertEquals(a.releaseId(), catalog.track(p.id(), "ios").currentId());
        assertThrows(
                Problem.class,
                () -> catalog.change(p.id(), enterprise.releaseId(), "publish", 1L, null));
        String text =
                mvc.perform(get(exact))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        assertTrue(text.contains("file.ipa") && text.contains("&amp;") && text.contains("&lt;"));
        catalog.change(p.id(), a.releaseId(), "reset", 1L, null);
        mvc.perform(get(exact.replace("manifest.plist", "file.ipa"))).andExpect(status().isGone());
        ios("ipa2");
        mvc.perform(get(fixed.replace("manifest.plist", "file.ipa")))
                .andExpect(content().string("ipa1"));
        mvc.perform(get(fixed.replace(a.releaseId(), enterprise.releaseId())))
                .andExpect(status().isGone());
    }

    @Test
    void parallelUploadsAndRetries() throws Exception {
        var active = upload("protected", true);
        try (var pool = Executors.newFixedThreadPool(4)) {
            List<Callable<Management.Result>> jobs =
                    IntStream.range(0, 10)
                            .mapToObj(
                                    i ->
                                            (Callable<Management.Result>)
                                                    () -> upload("pkg" + i, false))
                            .toList();
            for (var result : pool.invokeAll(jobs)) result.get();
            String request = UUID.randomUUID().toString();
            Callable<Management.Result> same = () -> send("same", "same.apk", false, request);
            var both = pool.invokeAll(List.of(same, same));
            assertEquals(both.get(0).get().releaseId(), both.get(1).get().releaseId());
        }
        assertEquals(5, versions().size());
        assertEquals(active.releaseId(), current().currentId());
        assertTrue(versions().stream().allMatch(r -> store.read(r.id()).exists()));
    }

    @Test
    void expirationIsCheckedAgainForTheFile() throws Exception {
        var a = ios("dated");
        String url = entry(p.token(), 1).replace("manifest.plist", "file.ipa");
        db.update(
                "UPDATE releases SET expires_at=? WHERE id=?",
                OffsetDateTime.now().minusDays(1),
                a.releaseId());
        assertEquals("expired", downloads.landing(p.token()).options().get(1).status());
        Mockito.clearInvocations(inspector);
        assertEquals("expired", ios("dated").status());
        Mockito.verifyNoInteractions(inspector);
        assertNull(management.query(a.requestId()).link());
        mvc.perform(get(url)).andExpect(status().isGone());
    }

    @Test
    void diskFailureDoesNotEvictOrReplace() throws Exception {
        var a = upload("disk-protected", true);
        for (int i = 0; i < 4; i++) upload("old" + i, false);
        var before = versions();
        var meta = new Metadata("app." + tag, "2", "2", "apk", Secrets.digest("signer"), null, "测试", "26", null);
        var u =
                new Catalog.Upload(
                        p.id(),
                        "android",
                        "",
                        true,
                        UUID.randomUUID().toString(),
                        current().revision(),
                        Secrets.digest("sample"), catalog.clock());
        // 暂存文件无法原子移动时，整个事务必须回滚。
        var pending =
                new PackageStore.Pending(
                        Path.of("target", UUID.randomUUID().toString()), Secrets.digest("file"), 5);
        assertThrows(java.io.IOException.class, () -> catalog.insert(u, pending, new Catalog.PackageInfo(meta, null), null));
        assertEquals(before, versions());
        assertTrue(catalog.receipt(u.requestId()).isEmpty());
        assertTrue(store.read(a.releaseId()).exists());
        assertEquals(a.releaseId(), current().currentId());
    }

    @Test
    void stalePublishIsTrialAndDifferentAppCannotReplace() {
        var active = upload("current", true);
        var result =
                management.upload(
                        p.id(),
                        UUID.randomUUID().toString(),
                        new MockMultipartFile("file", "new.apk", null, "new".getBytes()),
                        "",
                        true,
                        0L,
                        null, catalog.clock());
        assertTrue(result.skipped());
        assertFalse(result.published());
        assertEquals(active.releaseId(), current().currentId());
        var original = p;
        p = catalog.create("另一个应用");
        tag = UUID.randomUUID().toString();
        var other = upload("different", true);
        p = original;
        assertThrows(
                Problem.class, () -> change(active.releaseId(), "withdraw", other.releaseId()));
        assertEquals(active.releaseId(), current().currentId());
    }

    private MockMultipartFile file(String filename, String data) {
        return new MockMultipartFile("file", filename, null, data.getBytes());
    }

    private Management.Result automatic(String filename, String data, String product, boolean publish) {
        return management.upload(product, UUID.randomUUID().toString(), file(filename, data),
                "", publish, null, null, catalog.clock());
    }

    @Test
    void firstUploadsPairEvenWhenConcurrent() throws Exception {
        int before = catalog.list().size();
        try (var pool = Executors.newFixedThreadPool(2)) {
            var jobs = List.<Callable<Management.Result>>of(
                    () -> automatic("a.apk", "auto-android", null, true),
                    () -> automatic("a.ipa", "auto-ios", null, true));
            var both = pool.invokeAll(jobs);
            var a = both.getFirst().get();
            var b = both.getLast().get();
            assertEquals(a.productId(), b.productId());
            assertTrue(a.published() && b.published());
            assertEquals(before + 1, catalog.list().size());
            assertEquals(2, downloads.landing(catalog.product(a.productId()).token()).options()
                    .stream().filter(o -> o.url() != null).count());
            var retry = automatic("same.apk", "auto-android", p.id(), true);
            assertTrue(retry.corrected() && retry.duplicated() && !retry.published());
            assertEquals(a.releaseId(), retry.releaseId());
        }
    }

    @Test
    void realOwnerWinsAndOnlyItsChangesCanSkipPublish() {
        var first = upload("real-owner", true);
        var other = catalog.create("无关应用");
        var corrected = management.upload(other.id(), UUID.randomUUID().toString(),
                file("a.apk", "corrected"), "", true, 0L, null, catalog.clock());
        assertTrue(corrected.corrected() && corrected.published());
        assertEquals(p.id(), corrected.productId());
        assertNull(catalog.track(other.id(), "android").identifier());
        long start = catalog.clock();
        change(first.releaseId(), "publish", null);
        var stale = management.upload("deleted", UUID.randomUUID().toString(),
                file("a.apk", "stale"), "", true, null, null, start);
        assertTrue(stale.corrected() && stale.skipped() && !stale.published());
        assertEquals(first.releaseId(), current().currentId());
        tag = UUID.randomUUID().toString();
        var unbound = automatic("a.apk", "different-app", p.id(), false);
        assertNotEquals(p.id(), unbound.productId());
        assertFalse(unbound.published());
    }

    @Test
    void previewRequiresFreshDecisionAndOnlyConsumesOnce() {
        var session = new org.springframework.mock.web.MockHttpSession();
        int before = catalog.list().size();
        String id = UUID.randomUUID().toString();
        var preview = previews.start(session, id, file("app.apk", "preview"), null, true);
        assertEquals("new", preview.plan().reason());
        assertEquals(before, catalog.list().size());
        assertTrue(catalog.receipt(id).isEmpty());
        assertThrows(Problem.class, () -> previews.cancel(new org.springframework.mock.web.MockHttpSession(), id));
        var first = upload("preempt", true);
        var check = new Previews.Confirm(preview.check(), "备注");
        var changed = previews.confirm(session, id, check);
        assertNull(changed.result());
        assertEquals(p.id(), changed.changed().plan().productId());
        assertEquals(first.releaseId(), current().currentId());
        assertThrows(Problem.class, () -> previews.confirm(session, id, check));
        var result = previews.confirm(session, id, new Previews.Confirm(changed.changed().check(), "备注")).result();
        assertTrue(result.published());
        assertEquals("备注", catalog.release(result.releaseId()).notes());
        assertEquals(preview.name(), result.name());
        assertEquals(preview.minimum(), result.minimum());
        assertEquals(preview.sha256(), result.sha256());
        assertEquals(preview.bytes(), result.bytes());
        assertNotNull(result.uploadedAt());
        assertEquals(result, management.query(id));
        assertThrows(Problem.class, () -> previews.confirm(session, id, check));
        assertEquals(2, versions().size());
    }

    @Test
    void sameRemovalCountButDifferentFileRequiresConfirmation() {
        var first = upload("pr-0", true);
        for (int i=1; i<5; i++) upload("pr-"+i, false);
        var session = new org.springframework.mock.web.MockHttpSession();
        String id = UUID.randomUUID().toString();
        var preview = previews.start(session, id, file("app.apk", "pr-6"), null, false);
        assertEquals(1, preview.plan().removals().size());
        upload("pr-5", false);
        var changed = previews.confirm(session, id, new Previews.Confirm(preview.check(), "")).changed();
        assertEquals(1, changed.plan().removals().size());
        assertNotEquals(preview.plan().removals(), changed.plan().removals());
        assertTrue(catalog.receipt(id).isEmpty());
        previews.cancel(session, id);
        assertEquals(5, versions().size());
        assertEquals(first.releaseId(), current().currentId());
    }

    @Test
    void mergePreservesVersionsReceiptsAndPlatformRestrictions() throws Exception {
        var main = ios("merge-ipa");
        String manifest = entry(p.token(), 1);
        tag = UUID.randomUUID().toString();
        var other = automatic("a.apk", "merge-android", null, true);
        String source = other.productId();
        var old = catalog.product(source);
        String token = catalog.release(other.releaseId()).token();
        String download = entry(token, 0);
        catalog.edit(source, null, true, false);
        catalog.merge(p.id(), source);
        assertThrows(Problem.class, () -> downloads.landing(old.token()));
        assertEquals("paused", downloads.landing(p.token()).options().getFirst().status());
        assertEquals("paused", management.query(other.requestId()).status());
        assertEquals(p.id(), management.query(other.requestId()).productId());
        mvc.perform(get(download).header("Range","bytes=0-")).andExpect(status().isLocked());
        mvc.perform(get(manifest)).andExpect(status().isOk());
        catalog.edit(p.id(), null, true, false);
        catalog.edit(p.id(), null, false, false);
        assertTrue(current().paused());
        catalog.pause(p.id(), "android", false);
        assertEquals(downloads.landing(token).options().getFirst().version(), other.version());
        mvc.perform(get(download)).andExpect(content().string("merge-android"));
        catalog.pause(p.id(), "ios", true);
        mvc.perform(get(manifest)).andExpect(status().isLocked());
        mvc.perform(get(manifest.replace("manifest.plist","file.ipa"))).andExpect(status().isLocked());
        assertNull(management.query(main.requestId()).link());
        assertEquals(p.id(), automatic("x.apk", "after-merge", source, false).productId());
    }

    @Test
    void manualPairAndConflictPreserveBothApps() {
        ios("manual-ios");
        tag = UUID.randomUUID().toString();
        var android = automatic("a.apk", "manual-android", p.id(), true);
        assertEquals(p.id(), android.productId());
        tag = UUID.randomUUID().toString();
        var other = automatic("b.apk", "conflict-android", null, true);
        var before = catalog.product(other.productId());
        assertEquals(409, assertThrows(Problem.class, () -> catalog.merge(p.id(), other.productId())).status);
        assertEquals(before, catalog.product(other.productId()));
        assertEquals(android.releaseId(), current().currentId());
        assertTrue(management.query(other.requestId()).current());
    }

    @Test
    void appleIconIsDecodedAndInvalidIconIsOptional(@org.junit.jupiter.api.io.TempDir Path folder) throws Exception {
        // 本地生成的 1×1 CgBI，过滤字节后依次为蓝 11、绿 22、红 33、不透明。
        var sample = Base64.getDecoder().decode("iVBORw0KGgoAAAAEQ2dCSQAAAACbUvlTAAAADUlIRFIAAAABAAAAAQgGAAAAHxXEiQAAAAdJREFUY+AWU/wPAOgSwssAAAAASUVORK5CYII=");
        var path = folder.resolve("fixture.ipa");
        try (var archive = new java.util.zip.ZipOutputStream(Files.newOutputStream(path))) {
            archive.putNextEntry(new java.util.zip.ZipEntry("valid.png"));
            archive.write(sample);
            archive.closeEntry();
            archive.putNextEntry(new java.util.zip.ZipEntry("broken.png"));
            archive.write(sample, 0, 20);
        }
        assertNull(Thumbnails.read(path, "broken.png"));
        assertNull(Thumbnails.read(path, "missing.png"));
        var png = Thumbnails.read(path, "valid.png");
        var image = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(png));
        assertEquals(144, image.getWidth());
        assertEquals(0xff21160b, image.getRGB(0, 0));
    }

    @Test
    void trialAndRollbackDisplayOnlyTheSelectedVersion() {
        var original = upload("snapshot1", true);
        Mockito.doReturn(new Metadata("app." + tag, "2", "20", "apk", Secrets.digest("signer"),
                null, "新名称", null, null)).when(inspector).read(any(), any());
        var trial = upload("snapshot2", false);
        String trialToken = catalog.release(trial.releaseId()).token();
        assertEquals("示例 & <应用>", downloads.landing(p.token()).name());
        assertEquals("新名称", downloads.landing(trialToken).name());
        var old = management.query(original.requestId());
        assertEquals("新名称", old.productName());
        assertEquals("示例 & <应用>", old.name());
        assertEquals("26", old.minimum());
        var duplicate = upload("snapshot1", false);
        assertTrue(duplicate.duplicated());
        assertEquals(old.name(), duplicate.name());
        assertEquals(old.uploadedAt(), duplicate.uploadedAt());
        assertEquals(old.sha256(), duplicate.sha256());
        change(trial.releaseId(), "publish", null);
        assertEquals("新名称", downloads.landing(p.token()).name());
        assertNull(downloads.landing(p.token()).options().getFirst().minimum());
        change(original.releaseId(), "publish", null);
        assertEquals("26", downloads.landing(p.token()).options().getFirst().minimum());
        assertEquals("新名称", downloads.landing(trialToken).name());
    }

    @Test
    void rollbackAfterMoveRestoresPendingAndLeavesNoProduct() throws Exception {
        int products = catalog.list().size();
        var meta = new Metadata("app." + tag, "2", "3", "apk", null, null, "新应用", null, null);
        try (var pending = store.stage(file("app.apk", "rollback-after-move"))) {
            var u = Management.options(null, "android", UUID.randomUUID().toString(), "", true,
                    null, pending, catalog.clock());
            // 使用空证书指纹触发数据库非空约束，模拟文件移动之后才发生的写入失败。
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class,
                    () -> catalog.insert(u, pending, new Catalog.PackageInfo(meta, null), null));
            assertTrue(Files.isReadable(pending.path()));
            assertEquals(products, catalog.list().size());
            assertTrue(catalog.receipt(u.requestId()).isEmpty());
            assertTrue(catalog.stored("android", pending.sha256()).isEmpty());
        }
    }

    @Test
    void pausedPrimaryDoesNotBlockActiveIncomingAndReplayUsesNewOwner() {
        var original = ios("paused-primary");
        catalog.edit(p.id(), null, true, false);
        tag = UUID.randomUUID().toString();
        var other = automatic("x.apk", "incoming-active", null, true);
        catalog.merge(p.id(), other.productId());
        assertEquals("paused", management.query(original.requestId()).status());
        assertTrue(catalog.track(p.id(), "ios").paused());
        var replay = management.upload(null, other.requestId(), file("x.apk", "incoming-active"),
                "", true, null, null, catalog.clock());
        assertEquals(p.id(), replay.productId());
        assertEquals(other.link(), replay.link());
        assertTrue(replay.current() && replay.published());
    }

    @Test
    void receiptReturnsSignedPackageDetailsWithoutExposingInternalFields() throws Exception {
        String header = "Bearer " + accounts.rotate().get("key");
        String id = UUID.randomUUID().toString();
        mvc.perform(multipart("/api/uploads").file(file("receipt.ipa", "receipt-ipa")).param("requestId", id)
                        .header("Authorization", header))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("示例 & <应用>"))
                .andExpect(jsonPath("$.identifier").value("app." + tag))
                .andExpect(jsonPath("$.version").value("1.0"))
                .andExpect(jsonPath("$.build").value("10"))
                .andExpect(jsonPath("$.signing").value("adhoc"))
                .andExpect(jsonPath("$.minimum").value("17.0"))
                .andExpect(jsonPath("$.fingerprint").value(Secrets.digest("signer")))
                .andExpect(jsonPath("$.expiresAt").isNotEmpty())
                .andExpect(jsonPath("$.bytes").value(11))
                .andExpect(jsonPath("$.sha256").value(Secrets.digest("receipt-ipa")))
                .andExpect(jsonPath("$.uploadedAt").isNotEmpty())
                .andExpect(jsonPath("$.token").doesNotExist())
                .andExpect(jsonPath("$.intent").doesNotExist());
        var receipt = management.query(id);
        catalog.pause(receipt.productId(), "ios", true);
        mvc.perform(get("/api/uploads/" + id).header("Authorization", header))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("paused"))
                .andExpect(jsonPath("$.link").doesNotExist())
                .andExpect(jsonPath("$.name").value(receipt.name()))
                .andExpect(jsonPath("$.sha256").value(receipt.sha256()));
    }

    @Test
    void largeIconFitsOlderClientsAndPreservesOriginalPng() throws Exception {
        var r = upload("receipt-icon", false);
        var image = new java.awt.image.BufferedImage(144, 144, java.awt.image.BufferedImage.TYPE_INT_ARGB);
        var random = new Random(123);
        for (int x = 0; x < 144; x++)
            for (int y = 0; y < 144; y++) image.setRGB(x, y, random.nextInt());
        var png = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(image, "png", png);
        assertTrue(png.size() > 65536);
        db.update("INSERT INTO release_icons(release_id,png) VALUES (?,?)", r.releaseId(), png.toByteArray());
        String header = "Bearer " + accounts.rotate().get("key");
        var response = mvc.perform(get("/api/uploads/" + r.requestId()).header("Authorization", header))
                .andExpect(status().isOk()).andExpect(jsonPath("$.icon").isNotEmpty())
                .andReturn().getResponse();
        assertTrue(response.getContentAsByteArray().length < 65536);
        byte[] thumb = Base64.getDecoder().decode(management.query(r.requestId()).icon());
        assertNotNull(javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(thumb)));
        assertArrayEquals(png.toByteArray(), catalog.icon(r.releaseId()));
    }

    @Test
    void automaticApiAllowsNoProductButKeyCannotUsePreviews() throws Exception {
        String header = "Bearer " + accounts.rotate().get("key");
        String id = UUID.randomUUID().toString();
        mvc.perform(multipart("/api/uploads").file(file("x.apk","auto-api")).param("requestId", id)
                        .header("Authorization", header))
                .andExpect(status().isOk()).andExpect(jsonPath("$.published").value(false))
                .andExpect(jsonPath("$.identifier").value("app."+tag))
                .andExpect(jsonPath("$.productId").isNotEmpty());
        mvc.perform(multipart("/api/previews").file(file("x.apk","auto-api")).param("requestId", id)
                        .header("Authorization", header)).andExpect(status().isUnauthorized());
    }

    @Test
    void sessionCanCreateWithoutResetFlag() throws Exception {
        var session = new org.springframework.mock.web.MockHttpSession();
        session.setAttribute(Accounts.SESSION, 1L);
        mvc.perform(
                        post("/api/products")
                                .session(session)
                                .header("X-Distribution-Admin", "1")
                                .contentType("application/json")
                                .content("{\"name\":\"测试创建\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("测试创建"));
    }

    @Test
    void publicSettingsAreLimitedToDisplayValues() throws Exception {
        mvc.perform(get("/site"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("分发台"))
                .andExpect(jsonPath("$.maxVersions").value(5))
                .andExpect(jsonPath("$.*").value(org.hamcrest.Matchers.hasSize(2)));
        mvc.perform(get("/api/products")).andExpect(status().isUnauthorized());
    }

    @Test
    void configurableLimitPreservesCurrentWhenShrinking() {
        var first = upload("one", false);
        var pinned = upload("two", true);
        var third = upload("three", false);
        var last = upload("four", false);
        var snapshot = versions();
        assertEquals(List.of(), Catalog.evictions(snapshot, pinned.releaseId(), 5));
        assertEquals(List.of(first.releaseId(), third.releaseId(), last.releaseId()),
                Catalog.evictions(snapshot, pinned.releaseId(), 2));
        assertEquals(List.of(first.releaseId(), pinned.releaseId()),
                Catalog.evictions(snapshot, null, 3));
        assertThrows(IllegalArgumentException.class,
                () -> new Settings("https://test.invalid", "", "", "", false, 0, "测试", 1));
        assertThrows(IllegalArgumentException.class,
                () -> new Settings("https://test.invalid", "", "", "", false, 0, "  ", 5));
    }

    @Test
    void adminAndApiAreSeparate() throws Exception {
        var a = upload("auth-sample", true);
        String header = "Bearer " + accounts.rotate().get("key");
        mvc.perform(get("/api/products")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/login")).andExpect(status().isForbidden());
        mvc.perform(get("/api/products").header("Authorization", header))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/uploads/" + a.requestId()).header("Authorization", header))
                .andExpect(status().isOk());
        accounts.rotate();
        mvc.perform(get("/api/uploads/" + a.requestId()).header("Authorization", header))
                .andExpect(status().isUnauthorized());
        assertEquals("ready", downloads.landing(p.token()).options().getFirst().status());
        assertTrue(management.qr(p.token()).length > 300);
    }
}
