package cn.hospital;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.server.ResponseStatusException;

import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:booking;DB_CLOSE_DELAY=-1")
class BookingServiceTest {
    @Autowired BookingService service;
    @Autowired ScheduleService schedules;
    @Autowired JdbcClient db;

    @Test
    void cancellationReleasesOnlyOnceAndAllowsRebooking() {
        var slot = service.schedule(1).stream().filter(s -> s.remaining() >= 2).findFirst().orElseThrow();
        var booking = new BookingService.Booking(slot.doctorId(), slot.date(), slot.period());
        service.book(1, booking);
        assertEquals(slot.remaining() - 1, shift(slot.doctorId(), slot.date(), slot.period()).remaining());
        assertThrows(ResponseStatusException.class, () -> service.book(1, booking));
        var id = service.appointments(1).stream()
                .filter(a -> a.doctorId() == slot.doctorId() && a.date().equals(slot.date()) && !a.cancelled())
                .findFirst().orElseThrow().id();
        assertThrows(ResponseStatusException.class, () -> service.cancel(2, id));
        service.cancel(1, id);
        assertThrows(ResponseStatusException.class, () -> service.cancel(1, id));
        assertEquals(slot.remaining(), shift(slot.doctorId(), slot.date(), slot.period()).remaining());
        assertEquals("CANCELLED", db.sql("SELECT status FROM visit_order WHERE appointment_id = ?")
                .param(id).query(String.class).single());
        service.book(1, booking);
        long active = service.appointments(1).stream()
                .filter(a -> !a.cancelled() && a.doctorId() == slot.doctorId()
                        && a.date().equals(slot.date()) && a.period() == slot.period())
                .count();
        assertEquals(1, active);
    }

    @Test
    void lastSlotHasOnlyOneWinner() throws Exception {
        var shift = schedules.adminShifts().stream()
                .filter(s -> s.doctorId() == 22 && s.status().equals("OPEN")).findFirst().orElseThrow();
        schedules.setCapacity(1, shift.id(), 1);
        assertEquals(1, schedules.shiftById(shift.id()).remaining());
        var booking = new BookingService.Booking(shift.doctorId(), shift.date(), shift.period());
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(attempt(3, booking, start));
            var second = pool.submit(attempt(4, booking, start));
            start.countDown();
            assertEquals(1, first.get() + second.get());
        }
        var after = schedules.shiftById(shift.id());
        assertEquals(1, after.booked());
        assertEquals(0, after.remaining());
        assertEquals(1, service.appointments(3).size() + service.appointments(4).size());
    }

    private ScheduleService.Shift shift(int doctorId, java.time.LocalDate date, Period period) {
        return schedules.adminShifts().stream()
                .filter(s -> s.doctorId() == doctorId && s.date().equals(date) && s.period() == period)
                .findFirst().orElseThrow();
    }

    private Callable<Integer> attempt(int patient, BookingService.Booking booking, CountDownLatch start) {
        return () -> {
            start.await();
            try {
                service.book(patient, booking);
                return 1;
            } catch (ResponseStatusException conflict) {
                assertEquals(409, conflict.getStatusCode().value());
                return 0;
            }
        };
    }
}
