package cn.hospital;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MockMvc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:accounts;DB_CLOSE_DELAY=-1")
@AutoConfigureMockMvc
class SessionTest {
    @Autowired MockMvc mvc;
    @Autowired BookingService bookings;
    @Autowired JdbcClient db;

    private void login(MockHttpSession session, String key) throws Exception {
        mvc.perform(post("/api/session").session(session).contentType("application/json")
                .content("{\"key\":\"" + key + "\"}")).andExpect(status().isOk())
                .andExpect(jsonPath("$.current.key").value(key));
    }

    @Test
    void onlyPatientsCanManageAppointments() throws Exception {
        var session = new MockHttpSession();
        mvc.perform(get("/api/appointments")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/session")).andExpect(jsonPath("$.accounts.length()").value(5));
        for (String key : new String[]{"staff21", "staff22", "admin1"}) {
            login(session, key);
            mvc.perform(get("/api/appointments").session(session)).andExpect(status().isForbidden());
            mvc.perform(delete("/api/appointments/1").session(session)).andExpect(status().isForbidden());
        }
        mvc.perform(delete("/api/session").session(session)).andExpect(status().isNoContent());
        assertEquals(true, session.isInvalid());
    }

    @Test
    void switchingKeepsOnlyTheOwnersRecordsAndLogsEachChangeOnce() throws Exception {
        var session = new MockHttpSession();
        login(session, "patient1");
        var slot = bookings.schedule(2).stream().filter(s -> s.remaining() > 0).findFirst().orElseThrow();
        String body = """
                {"doctorId":%d,"date":"%s","period":"%s"}
                """.formatted(slot.doctorId(), slot.date(), slot.period());
        mvc.perform(post("/api/appointments").session(session).contentType("application/json")
                .content(body)).andExpect(status().isCreated());
        long id = bookings.appointments(1).getFirst().id();
        login(session, "patient2");
        mvc.perform(get("/api/appointments").session(session)).andExpect(content().json("[]"));
        mvc.perform(delete("/api/appointments/" + id).session(session)).andExpect(status().isConflict());
        mvc.perform(get("/api/appointments").session(session).header("X-Demo-Account", "patient1"))
                .andExpect(status().isUnauthorized());
        login(session, "patient1");
        mvc.perform(get("/api/appointments").session(session)).andExpect(jsonPath("$[0].id").value(id));
        mvc.perform(delete("/api/appointments/" + id).session(session)).andExpect(status().isNoContent());
        mvc.perform(delete("/api/appointments/" + id).session(session)).andExpect(status().isConflict());
        assertEquals(java.util.List.of("BOOKED", "CANCELLED"), db.sql("""
                SELECT result FROM operation_log WHERE actor_role='patient' AND actor_id=1
                AND object_type='appointment' AND object_id=? AND operated_at IS NOT NULL ORDER BY id
                """).param(id).query(String.class).list());
    }
}
