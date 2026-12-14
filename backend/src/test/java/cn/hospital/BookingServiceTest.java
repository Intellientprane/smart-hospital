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
    @Autowired JdbcClient db;

    @Test
    void cancellationReleasesOnlyOnceAndAllowsRebooking() {
        var slot = service.schedule(1).stream().filter(s -> s.remaining() >= 2).findFirst().orElseThrow();
        var booking = new BookingService.Booking(slot.doctorId(), slot.date(), slot.period());
        service.book(1, booking);
        assertThrows(ResponseStatusException.class, () -> service.book(1, booking));
        var id = service.appointments(1).getFirst().id();
        assertThrows(ResponseStatusException.class, () -> service.cancel(2, id));
        service.cancel(1, id);
        assertThrows(ResponseStatusException.class, () -> service.cancel(1, id));
        assertTrue(service.schedule(1).contains(slot));
        assertEquals("CANCELLED", db.sql("SELECT status FROM visit_order WHERE appointment_id = ?")
                .param(id).query(String.class).single());
        service.book(1, booking);
        assertEquals(1, service.appointments(1).stream().filter(a -> !a.cancelled()).count());
    }

    @Test
    void lastSlotHasOnlyOneWinner() throws Exception {
        var slot = service.schedule(2).stream().filter(s -> s.remaining() == 1).findFirst().orElseThrow();
        var booking = new BookingService.Booking(slot.doctorId(), slot.date(), slot.period());
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(attempt(3, booking, start));
            var second = pool.submit(attempt(4, booking, start));
            start.countDown();
            assertEquals(1, first.get() + second.get());
        }
        assertEquals(1, service.appointments(3).size() + service.appointments(4).size());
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
