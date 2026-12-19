package cn.hospital;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

/** 患者入口：只能读取本人报告，非本人报告按不存在处理。 */
@RestController
@RequestMapping("/api/reports")
public class ReportController {
    private final ReportService reports;

    public ReportController(ReportService reports) {
        this.reports = reports;
    }

    private int patient(HttpServletRequest request) {
        return SessionController.require(request, "patient").id();
    }

    @GetMapping("/mine")
    List<ReportService.PatientReport> mine(HttpServletRequest request) {
        return reports.patientReports(patient(request));
    }

    @GetMapping("/{id}")
    ReportService.PatientReport detail(@PathVariable long id, HttpServletRequest request) {
        return reports.patientReport(patient(request), id);
    }

    @GetMapping("/compare")
    ReportService.Comparison compare(@RequestParam(required = false) Long left,
                                     @RequestParam(required = false) Long right,
                                     HttpServletRequest request) {
        return reports.compare(patient(request), left, right);
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Map<String, String>> businessError(ResponseStatusException exception) {
        return ResponseEntity.status(exception.getStatusCode())
                .body(Map.of("message", exception.getReason() == null ? "操作失败" : exception.getReason()));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<Map<String, String>> badBody(HttpMessageNotReadableException exception) {
        return ResponseEntity.badRequest().body(Map.of("message", "请求内容格式不正确"));
    }
}
