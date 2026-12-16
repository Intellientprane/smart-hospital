package cn.hospital;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

/** 医护入口：只允许查看和操作本人的班次。 */
@RestController
@RequestMapping("/api/staff")
public class StaffController {
    public record AddInput(Integer count) {}

    private final ScheduleService schedules;

    public StaffController(ScheduleService schedules) {
        this.schedules = schedules;
    }

    private int staff(HttpServletRequest request) {
        return SessionController.require(request, "staff").id();
    }

    @GetMapping("/schedules")
    List<ScheduleService.Shift> shifts(HttpServletRequest request) {
        return schedules.staffShifts(staff(request));
    }

    @PostMapping("/schedules/{id}/publish")
    ScheduleService.Shift publish(@PathVariable long id, HttpServletRequest request) {
        return schedules.publishByStaff(staff(request), id);
    }

    @PostMapping("/schedules/{id}/add")
    ScheduleService.Shift add(@PathVariable long id, @RequestBody(required = false) AddInput input,
                              HttpServletRequest request) {
        return schedules.addByStaff(staff(request), id, input == null ? null : input.count());
    }

    @PostMapping("/schedules/{id}/suspend")
    ScheduleService.Shift suspend(@PathVariable long id, HttpServletRequest request) {
        return schedules.suspend(staff(request), id);
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Map<String, String>> businessError(ResponseStatusException exception) {
        return ResponseEntity.status(exception.getStatusCode()).body(Map.of("message", exception.getReason()));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<Map<String, String>> badBody(HttpMessageNotReadableException exception) {
        return ResponseEntity.badRequest().body(Map.of("message", "请求内容格式不正确"));
    }
}
