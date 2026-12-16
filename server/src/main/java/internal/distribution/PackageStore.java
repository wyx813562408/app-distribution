package internal.distribution;

import org.springframework.core.io.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.io.*;
import java.nio.file.*;
import java.security.DigestInputStream;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;

interface PackageStore {
    record Pending(Path path, String sha256, long size) implements AutoCloseable {
        public void close() throws IOException {
            Files.deleteIfExists(path);
        }
    }

    Pending stage(MultipartFile upload) throws IOException;

    void commit(Pending file, String id) throws IOException;

    Resource read(String id);

    void delete(String id) throws IOException;

    List<String> abandoned() throws IOException;
}

@Component
class LocalStore implements PackageStore {
    private final Path root;
    private final long reserve;

    LocalStore(Settings settings) throws IOException {
        this.root =
                Files.createDirectories(Path.of(settings.storage()).toAbsolutePath().normalize());
        this.reserve = settings.reserve();
    }

    private Path path(String id) {
        return root.resolve(UUID.fromString(id) + ".pkg");
    }

    public Pending stage(MultipartFile upload) throws IOException {
        Problem.require(upload.getSize() > 0 && upload.getSize() <= (512L << 20), "文件为空或超过 512 MB");
        if (Files.getFileStore(root).getUsableSpace() < reserve + upload.getSize())
            throw new Problem(507, "存储空间不足，请先检查磁盘");
        Path path = Files.createTempFile(root, "stage-", ".part");
        var digest = Secrets.sha256();
        try (var in = new DigestInputStream(upload.getInputStream(), digest);
                var out = new FileOutputStream(path.toFile())) {
            long bytes = in.transferTo(out);
            out.getFD().sync();
            Problem.require(bytes == upload.getSize(), "文件不完整");
            return new Pending(path, HexFormat.of().formatHex(digest.digest()), bytes);
        } catch (Exception e) {
            Files.deleteIfExists(path);
            throw e;
        }
    }

    public void commit(Pending file, String id) throws IOException {
        Files.move(file.path(), path(id), StandardCopyOption.ATOMIC_MOVE);
        // 仅在明确回滚时撤销原子移动。提交状态不明时由定期核对处理，避免误删已提交的包。
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status != STATUS_ROLLED_BACK) return;
                try {
                    Files.move(path(id), file.path(), StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException failure) {
                    org.slf4j.LoggerFactory.getLogger(LocalStore.class).warn("回滚文件等待后台核对");
                }
            }
        });
    }

    public Resource read(String id) {
        return new FileSystemResource(path(id));
    }

    public void delete(String id) throws IOException {
        Files.deleteIfExists(path(id));
    }

    public List<String> abandoned() throws IOException {
        Instant cutoff = Instant.now().minus(24, ChronoUnit.HOURS);
        List<String> candidates = new ArrayList<>();
        try (var files = Files.newDirectoryStream(root)) {
            for (Path path : files) {
                if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                        || !Files.getLastModifiedTime(path).toInstant().isBefore(cutoff)) continue;
                String name = path.getFileName().toString();
                if (name.matches("stage-[0-9]+[.]part")) Files.deleteIfExists(path);
                if (name.matches("[0-9a-f-]{36}[.]pkg")) candidates.add(name.substring(0, 36));
            }
        }
        return candidates;
    }
}

@Component
class Cleanup {
    private final PackageStore store;
    private final JdbcTemplate db;

    Cleanup(PackageStore store, JdbcTemplate db) {
        this.store = store;
        this.db = db;
    }

    @Scheduled(fixedDelay = 60000, initialDelay = 10000)
    synchronized void drain() {
        for (String id :
                db.queryForList(
                        "SELECT file_id FROM cleanup_tasks ORDER BY attempts,queued_at LIMIT 100",
                        String.class)) {
            try {
                if (!referenced(id)) store.delete(id);
                db.update("DELETE FROM cleanup_tasks WHERE file_id=?", id);
            } catch (IOException e) {
                db.update("UPDATE cleanup_tasks SET attempts=attempts+1 WHERE file_id=?", id);
            }
        }
    }

    private boolean referenced(String id) {
        return db.queryForObject("SELECT count(*) FROM package_files WHERE id=?", Long.class, id)
                > 0;
    }

    // 进程在改名和提交之间退出会留下孤儿文件。先隔离一天，再核对数据库，避免删除正在提交的包。
    @Scheduled(fixedDelay = 3600000, initialDelay = 30000)
    synchronized void reconcile() throws IOException {
        for (String id : store.abandoned()) {
            if (!referenced(id)
                    && db.queryForObject(
                                    "SELECT count(*) FROM cleanup_tasks WHERE file_id=?",
                                    Long.class,
                                    id)
                            == 0) db.update("INSERT INTO cleanup_tasks(file_id) VALUES (?)", id);
        }
    }
}
