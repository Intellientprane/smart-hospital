package cn.hospital;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api")
public class BookingController {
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
    List<BookingService.Appointment> appointments(HttpServletRequest request) {
        return service.appointments(SessionController.require(request, "patient").id());
    }

    @PostMapping("/appointments")
    @ResponseStatus(HttpStatus.CREATED)
    void book(@RequestBody BookingService.Booking booking, HttpServletRequest request) {
        service.book(SessionController.require(request, "patient").id(), booking);
    }

    @DeleteMapping("/appointments/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void cancel(@PathVariable long id, HttpServletRequest request) {
        service.cancel(SessionController.require(request, "patient").id(), id);
    }

    @PostMapping("/appointments/{id}/reschedule")
    Map<String, String> reschedule(@PathVariable long id, @RequestBody BookingService.Booking target,
                                   HttpServletRequest request) {
        service.reschedule(SessionController.require(request, "patient").id(), id, target);
        return Map.of("message", "改约成功");
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Map<String, String>> businessError(ResponseStatusException exception) {
        return ResponseEntity.status(exception.getStatusCode())
                .body(Map.of("message", exception.getReason()));
    }
}
