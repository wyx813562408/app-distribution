package internal.distribution;

import org.springframework.stereotype.Component;

import tools.jackson.databind.ObjectMapper;

import java.io.*;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.TimeUnit;

record Metadata(
        String identifier,
        String version,
        String build,
        String signing,
        String fingerprint,
        OffsetDateTime expiresAt,
        String name,
        String minimum,
        String iconEntry) {
    Metadata {
        if (name == null || name.isBlank() || name.length() > 255) name = identifier;
        if (minimum != null && (minimum.isBlank() || minimum.length() > 40)) minimum = null;
    }
}

@Component
class Inspector {
    private final Settings settings;
    private final ObjectMapper json;

    Inspector(Settings settings, ObjectMapper json) {
        this.settings = settings;
        this.json = json;
    }

    Metadata read(Path file, String platform) {
        var builder =
                new ProcessBuilder(
                        "python3",
                        "-I",
                        settings.inspector(),
                        platform,
                        file.toString(),
                        settings.appleRoots());
        // 子进程只接收运行工具所需变量，不继承数据库密码、初始口令等服务端配置。
        builder.environment()
                .keySet()
                .retainAll(Set.of("PATH", "JAVA_HOME", "LANG", "TMPDIR", "SYSTEMROOT"));
        builder.redirectError(ProcessBuilder.Redirect.DISCARD);
        Process process = null;
        try {
            process = builder.start();
            if (!process.waitFor(65, TimeUnit.SECONDS)) throw new Problem(422, "安装包解析超时");
            byte[] bytes = process.getInputStream().readNBytes(8192);
            if (process.exitValue() == 2) throw new Problem(503, "缺少校验工具或 Apple 根证书，请联系管理员");
            if (process.exitValue() != 0) throw new Problem(422, "安装包损坏、签名未通过、已过期或分发类型不支持");
            Metadata meta = json.readValue(bytes, Metadata.class);
            Problem.require(
                    platform.equals("ios")
                            ? Set.of("enterprise", "adhoc").contains(meta.signing())
                                    && meta.expiresAt() != null
                                    && meta.expiresAt().isAfter(OffsetDateTime.now())
                            : "apk".equals(meta.signing()),
                    "签名与平台不符");
            return meta;
        } catch (IOException e) {
            throw new Problem(503, "无法执行安装包校验工具");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Problem(503, "解析被中断，请稍后再试");
        } finally {
            if (process != null && process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
        }
    }
}
