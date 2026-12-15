package internal.distribution;

import org.springframework.boot.*;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;

@SpringBootApplication
@EnableScheduling
@EnableConfigurationProperties(Settings.class)
public class Distribution {
    public static void main(String[] args) {
        SpringApplication.run(Distribution.class, args);
    }
}

@ConfigurationProperties("distribution")
record Settings(
        String origin,
        String storage,
        String inspector,
        String appleRoots,
        boolean downloads,
        long reserve,
        String siteName,
        int maxVersions) {
    Settings {
        if (siteName == null || siteName.isBlank() || siteName.length() > 48
                || siteName.chars().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("SITE_NAME 需要 1 至 48 个可显示字符");
        siteName = siteName.strip();
        // 至少留出当前版和一个试装名额，避免上传后刚生成的链接就失效。
        if (maxVersions < 2)
            throw new IllegalArgumentException("MAX_VERSIONS 不能小于 2");
        if (reserve < 0) throw new IllegalArgumentException("RESERVE_BYTES 不能为负数");
        URI uri = URI.create(origin);
        if (uri.getHost() == null
                || uri.getUserInfo() != null
                || uri.getQuery() != null
                || uri.getFragment() != null
                || uri.getPort() == 0 || uri.getPort() > 65535
                || uri.getRawAuthority().endsWith(":")
                || !uri.getPath().isEmpty()
                || !("https".equals(uri.getScheme())
                        || ("http".equals(uri.getScheme())
                                && Set.of("localhost", "127.0.0.1").contains(uri.getHost())))) {
            throw new IllegalArgumentException("PUBLIC_ORIGIN 应为无路径的 HTTPS 地址，本机开发可使用 HTTP");
        }
    }

    String link(String token) {
        return token == null ? null : origin + "/s/" + token;
    }
}

final class Secrets {
    private static final SecureRandom RANDOM = new SecureRandom();

    static String token() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static String digest(String value) {
        return HexFormat.of().formatHex(sha256().digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    static boolean matches(String left, String right) {
        return left != null
                && right != null
                && MessageDigest.isEqual(
                        left.getBytes(StandardCharsets.UTF_8),
                        right.getBytes(StandardCharsets.UTF_8));
    }
}
