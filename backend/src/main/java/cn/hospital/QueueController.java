package cn.hospital;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

/** 患者签到与候诊入口。 */
@RestController
@RequestMapping("/api/queue")
public class QueueController {
    public record CheckInInput(Long visitOrderId) {}

    private final QueueService queue;

    public QueueController(QueueService queue) {
        this.queue = queue;
    }

    @GetMapping("/visits")
    List<QueueService.PatientQueue> myQueues(HttpServletRequest request) {
        return queue.myQueues(SessionController.require(request, "patient").id());
    }

    @GetMapping("/mine")
    QueueService.PatientQueue mine(HttpServletRequest request) {
        return queue.myQueue(SessionController.require(request, "patient").id());
    }

    @PostMapping("/checkin")
    QueueService.Ticket checkin(@RequestBody CheckInInput input, HttpServletRequest request) {
        if (input == null || input.visitOrderId() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择当日就诊单");
        }
        return queue.checkIn(SessionController.require(request, "patient").id(), input.visitOrderId());
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Map<String, String>> businessError(ResponseStatusException exception) {
        return ResponseEntity.status(exception.getStatusCode()).body(Map.of("message", exception.getReason()));
    }
}
