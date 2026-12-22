package cn.hospital;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.util.Map;

@RestControllerAdvice
class PhaseSupport {
    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Map<String,String>> error(ResponseStatusException e) {
        return ResponseEntity.status(e.getStatusCode()).body(Map.of("message", e.getReason() == null ? "请求失败" : e.getReason()));
    }

    static ResponseStatusException bad(String reason) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, reason);
    }

    static String text(String value) {
        if (value == null || value.isBlank() || value.length() > 300) throw bad("请输入 1～300 字的内容");
        return value.strip();
    }

    static void range(LocalDate start, LocalDate end) {
        if (start == null || end == null || start.isAfter(end)) throw bad("请检查起止日期");
    }
}
