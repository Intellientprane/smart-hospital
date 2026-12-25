package cn.hospital;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

/** 医护叫号入口：只操作本人当日队列。 */
@RestController
@RequestMapping("/api/staff/queue")
public class StaffQueueController {
    public record SourceInput(Boolean available) {}

    private final QueueService queue;

    public StaffQueueController(QueueService queue) {
        this.queue = queue;
    }

    private int staff(HttpServletRequest request) {
        return SessionController.require(request, "staff").id();
    }

    @GetMapping
    QueueService.StaffQueue list(HttpServletRequest request) {
        return queue.staffQueue(staff(request));
    }

    @PostMapping("/call")
    QueueService.StaffQueue call(HttpServletRequest request) {
        return queue.callNext(staff(request));
    }

    @PostMapping("/{id}/no-show")
    QueueService.StaffQueue noShow(@PathVariable long id, HttpServletRequest request) {
        return queue.noShow(staff(request), id);
    }

    @PostMapping("/{id}/requeue")
    QueueService.StaffQueue requeue(@PathVariable long id, HttpServletRequest request) {
        return queue.requeue(staff(request), id);
    }

    @PostMapping("/{id}/done")
    QueueService.StaffQueue done(@PathVariable long id, HttpServletRequest request) {
        return queue.done(staff(request), id);
    }

    @PostMapping("/{id}/dispense")
    QueueService.StaffQueue dispense(@PathVariable long id, HttpServletRequest request) {
        return queue.dispense(staff(request), id);
    }

    @PostMapping("/source")
    QueueService.StaffQueue source(@RequestBody(required = false) SourceInput input,
                                   HttpServletRequest request) {
        boolean available = input == null || input.available() == null || input.available();
        return queue.source(staff(request), available);
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Map<String, String>> businessError(ResponseStatusException exception) {
        return ResponseEntity.status(exception.getStatusCode()).body(Map.of("message", exception.getReason()));
    }
}
