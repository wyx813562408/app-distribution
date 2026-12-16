package internal.distribution;

import jakarta.servlet.*;
import jakarta.servlet.http.*;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.Semaphore;

@RestController
class Accounts implements ApplicationRunner {
    static final String SESSION = "adminVersion";
    private final JdbcTemplate db;
    private final Environment env;
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(12);
    private final Semaphore logins = new Semaphore(2);

    Accounts(JdbcTemplate db, Environment env) {
        this.db = db;
        this.env = env;
    }

    public void run(ApplicationArguments args) {
        if (db.queryForObject("SELECT count(*) FROM admin_users", Long.class) == 0) {
            String password = env.getProperty("ADMIN_PASSWORD");
            validate(password);
            db.update(
                    "INSERT INTO admin_users(username,password_hash) VALUES ('admin',?)",
                    encoder.encode(password));
        }
    }

    private void validate(String password) {
        Problem.require(
                password != null
                        && password.length() >= 12
                        && password.getBytes(StandardCharsets.UTF_8).length <= 72,
                "管理员密码至少 12 个字符，最多 72 字节");
    }

    boolean authorized(HttpSession session) {
        return session != null
                && session.getAttribute(SESSION) instanceof Long version
                && version.equals(
                        db.queryForObject(
                                "SELECT session_version FROM admin_users WHERE username='admin'",
                                Long.class));
    }

    boolean keyMatches(String header) {
        if (header == null || !header.startsWith("Bearer ")) return false;
        String digest = db.queryForObject("SELECT digest FROM api_keys WHERE id=1", String.class);
        return Secrets.matches(digest, Secrets.digest(header.substring(7)));
    }

    record Credentials(String username, String password, String newPassword) {}

    @PostMapping("/api/login")
    Map<String, String> login(@RequestBody Credentials c, HttpServletRequest request) {
        if (!logins.tryAcquire()) throw new Problem(429, "登录请求过多，请稍后再试");
        try {
            var row =
                    db.queryForMap(
                            "SELECT password_hash,session_version FROM admin_users WHERE"
                                + " username='admin'");
            if (!"admin".equals(c.username)
                    || c.password == null
                    || !encoder.matches(c.password, (String) row.get("password_hash"))) {
                throw new Problem(401, "管理员账号或密码不正确");
            }
            if (request.getSession(false) != null) request.getSession().invalidate();
            request.getSession().setAttribute(SESSION, row.get("session_version"));
            return Map.of("username", "admin");
        } finally {
            logins.release();
        }
    }

    @PostMapping("/api/logout")
    void logout(HttpSession session) {
        session.invalidate();
    }

    @PostMapping("/api/password")
    void change(@RequestBody Credentials c, HttpSession session) {
        validate(c.newPassword);
        String hash =
                db.queryForObject(
                        "SELECT password_hash FROM admin_users WHERE username='admin'",
                        String.class);
        Problem.require(c.password != null && encoder.matches(c.password, hash), "当前密码不正确");
        if (db.update(
                        "UPDATE admin_users SET password_hash=?,session_version=session_version+1"
                            + " WHERE password_hash=?",
                        encoder.encode(c.newPassword),
                        hash)
                != 1) throw new Problem(409, "密码已修改，请重新登录");
        session.invalidate();
    }

    @GetMapping("/api/key")
    Map<String, Object> key() {
        return db.queryForMap(
                "SELECT (digest IS NOT NULL) AS enabled,changed_at FROM api_keys WHERE id=1");
    }

    @PostMapping("/api/key/rotate")
    Map<String, String> rotate() {
        String key = Secrets.token();
        db.update(
                "UPDATE api_keys SET digest=?,changed_at=current_timestamp WHERE id=1",
                Secrets.digest(key));
        return Map.of("key", key);
    }

    @PostMapping("/api/key/disable")
    void disable() {
        db.update("UPDATE api_keys SET digest=NULL,changed_at=current_timestamp WHERE id=1");
    }

    @GetMapping("/health")
    Map<String, String> health() {
        // 首次启动时，HTTP 监听会早于管理员初始化。避免升级检查过早放行登录。
        if (db.queryForObject("SELECT count(*) FROM api_keys,admin_users WHERE id=1 AND username='admin'",
                Long.class) != 1) throw new Problem(503, "正在初始化分发服务");
        return Map.of("status", "UP");
    }
}

@Component
class Access extends OncePerRequestFilter {
    private final Accounts accounts;
    private final Semaphore uploads = new Semaphore(2);

    private final Catalog catalog;

    Access(Accounts accounts, Catalog catalog) {
        this.catalog = catalog;
        this.accounts = accounts;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        response.setHeader("Cache-Control", "no-store, private");
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("X-Robots-Tag", "noindex, nofollow, noarchive");
        response.setHeader(
                "Content-Security-Policy",
                "default-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:;"
                    + " frame-ancestors 'none'; base-uri 'none'; object-src 'none'");
        // 只接受规范路径，避免容器解码或路径参数改变控制器实际匹配的权限边界。
        String path = request.getRequestURI();
        if (!path.matches("/[A-Za-z0-9_./-]*") || path.contains("//") || path.contains("/.")) {
            reject(response, 400, "无效路径");
            return;
        }
        String method = request.getMethod();
        boolean upload = path.equals("/api/uploads") && method.equals("POST");
        if (path.startsWith("/api/")) {
            String auth = request.getHeader("Authorization");
            if (auth != null) {
                // 密钥永远不能借助同一请求中的 Cookie 升级成管理员。
                if (!(upload || method.equals("GET") && path.matches("/api/uploads/[a-f0-9-]{36}"))
                        || !accounts.keyMatches(auth)) {
                    reject(response, 401, "上传密钥无效或权限不足");
                    return;
                }
            } else {
                if (!method.equals("GET")
                        && !method.equals("HEAD")
                        && !"1".equals(request.getHeader("X-Distribution-Admin"))) {
                    reject(response, 403, "请求来源无效");
                    return;
                }
                if (!path.equals("/api/login") && !accounts.authorized(request.getSession(false))) {
                    reject(response, 401, "请重新登录");
                    return;
                }
            }
        }
        boolean parsing = upload || path.equals("/api/previews") && method.equals("POST");
        if (parsing && !uploads.tryAcquire()) {
            reject(response, 429, "同时上传的文件过多，请稍后再试");
            return;
        }
        try {
            // multipart 延迟解析，在读取大文件前记录时点，识别后仅比较实际平台的变更。
            if (upload) request.setAttribute("uploadStart", catalog.clock());
            chain.doFilter(request, response);
        } finally {
            if (parsing) uploads.release();
        }
    }

    private void reject(HttpServletResponse response, int status, String message)
            throws IOException {
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().print("{\"message\":\"" + message + "\"}");
    }
}
