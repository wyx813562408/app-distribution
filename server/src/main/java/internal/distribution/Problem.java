package internal.distribution;

import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

import java.util.Map;

class Problem extends RuntimeException {
    final int status;

    Problem(int status, String message) {
        super(message);
        this.status = status;
    }

    static void require(boolean condition, String message) {
        if (!condition) throw new Problem(400, message);
    }
}

@RestControllerAdvice
class Errors {
    @ExceptionHandler(Exception.class)
    ResponseEntity<Map<String, String>> error(Exception e) {
        if (e instanceof Problem p) return response(p.status, p.getMessage());
        if (e instanceof MaxUploadSizeExceededException) return response(413, "安装包不能超过 512 MB");
        if (e instanceof DataIntegrityViolationException)
            return response(409, "包标识已被使用或请求冲突，请刷新核对");
        if (e instanceof ErrorResponse r) return response(r.getStatusCode().value(), "请求参数或路径无效");
        if (e instanceof org.springframework.http.converter.HttpMessageNotReadableException)
            return response(400, "请检查提交的内容");
        // 数据库异常和请求路径可能包含分享令牌或密钥，只记错误类别。
        LoggerFactory.getLogger(Errors.class).error("处理请求失败 {}", e.getClass().getName());
        return response(500, "服务暂时不可用，请查询操作结果后再试");
    }

    private ResponseEntity<Map<String, String>> response(int code, String message) {
        return ResponseEntity.status(code).body(Map.of("message", message));
    }
}
