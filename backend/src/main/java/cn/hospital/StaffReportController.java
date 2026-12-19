package cn.hospital;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

/** 医护报告审核入口：仅本科室报告；退回填原因，通过与发布由同科另一位医护完成。 */
@RestController
@RequestMapping("/api/staff/reports")
public class StaffReportController {
    public record ReturnInput(String reason) {}
    public record ApproveInput(String comment) {}

    private final ReportService reports;

    public StaffReportController(ReportService reports) {
        this.reports = reports;
    }

    private int staff(HttpServletRequest request) {
        return SessionController.require(request, "staff").id();
    }

    @GetMapping
    ReportService.StaffQueue queue(HttpServletRequest request) {
        return reports.staffQueue(staff(request));
    }

    @GetMapping("/{id}")
    ReportService.StaffReport detail(@PathVariable long id, HttpServletRequest request) {
        return reports.staffReport(staff(request), id);
    }

    @PostMapping("/{id}/return")
    ReportService.StaffQueue returnReport(@PathVariable long id,
                                          @RequestBody(required = false) ReturnInput input,
                                          HttpServletRequest request) {
        return reports.returnReport(staff(request), id, input == null ? null : input.reason());
    }

    @PostMapping("/{id}/approve")
    ReportService.StaffQueue approve(@PathVariable long id,
                                     @RequestBody(required = false) ApproveInput input,
                                     HttpServletRequest request) {
        return reports.approveReport(staff(request), id, input == null ? null : input.comment());
    }

    @PostMapping("/{id}/resubmit")
    ReportService.StaffQueue resubmit(@PathVariable long id, HttpServletRequest request) {
        return reports.resubmitReport(staff(request), id);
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
