package cn.hospital;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api")
public class BookingController {
    // 第一版固定一个本地演示患者，由服务端选择就诊人。
    private static final int DEMO_PATIENT = 1;
    private final BookingService service;

    public BookingController(BookingService service) {
        this.service = service;
    }

    @GetMapping("/departments")
    List<BookingService.Department> departments() {
        return service.departments();
    }

    @GetMapping("/departments/{id}/slots")
    List<BookingService.Slot> schedule(@PathVariable int id) {
        return service.schedule(id);
    }

    @GetMapping("/appointments")
    List<BookingService.Appointment> appointments() {
        return service.appointments(DEMO_PATIENT);
    }

    @PostMapping("/appointments")
    @ResponseStatus(HttpStatus.CREATED)
    void book(@RequestBody BookingService.Booking booking) {
        service.book(DEMO_PATIENT, booking);
    }

    @DeleteMapping("/appointments/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void cancel(@PathVariable long id) {
        service.cancel(DEMO_PATIENT, id);
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Map<String, String>> businessError(ResponseStatusException exception) {
        return ResponseEntity.status(exception.getStatusCode())
                .body(Map.of("message", exception.getReason()));
    }
}
