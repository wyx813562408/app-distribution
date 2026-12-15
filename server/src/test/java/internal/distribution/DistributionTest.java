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
                                    ios ? OffsetDateTime.now().plusDays(1) : null);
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
                null);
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
        assertEquals("removed", management.query(second.requestId()).status());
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
        var a = upload("protected", true);
        for (int i = 0; i < 4; i++) upload("old" + i, false);
        var before = versions();
        var meta = new Metadata("app." + tag, "2", "2", "apk", Secrets.digest("signer"), null);
        var u =
                new Catalog.Upload(
                        p.id(),
                        "android",
                        "",
                        true,
                        UUID.randomUUID().toString(),
                        current().revision(),
                        Secrets.digest("sample"));
        // 暂存文件无法原子移动时，整个事务必须回滚。
        var pending =
                new PackageStore.Pending(
                        Path.of("target", UUID.randomUUID().toString()), Secrets.digest("file"), 5);
        assertThrows(java.io.IOException.class, () -> catalog.insert(u, pending, meta));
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
                        null);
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
        var a = upload("a", true);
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
