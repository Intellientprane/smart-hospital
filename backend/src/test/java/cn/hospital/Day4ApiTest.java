package cn.hospital;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDate;

import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 第 4 天接口层：角色边界、HTTP 缴费回调幂等、签到叫号与数据源中断。 */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:day4api;DB_CLOSE_DELAY=-1")
@AutoConfigureMockMvc
class Day4ApiTest {
    @Autowired MockMvc mvc;
    @Autowired PaymentService payments;

    private MockHttpSession login(String key) throws Exception {
        var session = new MockHttpSession();
        mvc.perform(post("/api/session").session(session).contentType("application/json")
                        .content("{\"key\":\"" + key + "\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.current.key").value(key));
        return session;
    }

    private long todayVisit() {
        return payments.bill(1).visitOrderId();
    }

    @Test
    void roleBoundaries() throws Exception {
        mvc.perform(get("/api/payments/bill")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/queue/mine")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/staff/queue")).andExpect(status().isUnauthorized());

        var patient = login("patient1");
        mvc.perform(get("/api/staff/queue").session(patient).header("X-Demo-Account", "patient1"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/payments/bill").session(patient).header("X-Demo-Account", "patient1"))
                .andExpect(status().isOk());
        var staff = login("staff21");
        var other = login("patient2");
        for (String path : new String[]{"/api/payments/bills", "/api/queue/visits"}) {
            mvc.perform(get(path).session(patient)).andExpect(status().isOk())
                    .andExpect(jsonPath("$", hasSize(1)))
                    .andExpect(jsonPath("$[0].visitOrderId").value((int) todayVisit()));
            mvc.perform(get(path).session(other)).andExpect(jsonPath("$", hasSize(0)));
            mvc.perform(get(path).session(staff)).andExpect(status().isForbidden());
        }
        mvc.perform(get("/api/payments/bill").session(staff).header("X-Demo-Account", "staff21"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/staff/queue").session(staff).header("X-Demo-Account", "staff21"))
                .andExpect(status().isOk());
    }

    @Test
    void paymentFlowOverHttpAndDuplicateCallback() throws Exception {
        var patient = login("patient1");
        long visitId = todayVisit();
        String created = mvc.perform(post("/api/payments/orders").session(patient)
                        .header("X-Demo-Account", "patient1").contentType("application/json")
                        .content("{\"visitOrderId\":" + visitId + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.orderStatus").value("PENDING"))
                .andReturn().getResponse().getContentAsString();
        long orderId = Long.parseLong(created.replaceAll(".*\"orderId\":(\\d+).*", "$1"));

        mvc.perform(post("/api/payments/callbacks").session(patient).header("X-Demo-Account", "patient1")
                        .contentType("application/json")
                        .content("{\"orderId\":" + orderId + ",\"idemKey\":\"cb-http-1\",\"result\":\"SUCCESS\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PAID"))
                .andExpect(jsonPath("$.enqueued").value(2));
        mvc.perform(post("/api/payments/callbacks").session(patient).header("X-Demo-Account", "patient1")
                        .contentType("application/json")
                        .content("{\"orderId\":" + orderId + ",\"idemKey\":\"cb-http-1\",\"result\":\"SUCCESS\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.duplicate").value(true))
                .andExpect(jsonPath("$.enqueued").value(0));
        mvc.perform(get("/api/payments/bill").session(patient).header("X-Demo-Account", "patient1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.orderStatus").value("PAID"))
                .andExpect(jsonPath("$.queuedExams", hasSize(2)));
        // 其他患者不能读取或操作该缴费单。
        var other = login("patient2");
        mvc.perform(post("/api/payments/orders/" + orderId + "/pay").session(other)
                        .header("X-Demo-Account", "patient2").contentType("application/json")
                        .content("{\"outcome\":\"SUCCESS\"}"))
                .andExpect(status().isNotFound());
    }

    @Test
    void checkinAndCallingOverHttp() throws Exception {
        var patient = login("patient1");
        long visitId = todayVisit();
        mvc.perform(post("/api/queue/checkin").session(patient)
                        .header("X-Demo-Account", "patient1").contentType("application/json")
                        .content("{\"visitOrderId\":" + visitId + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("WAITING"));
        mvc.perform(post("/api/queue/checkin").session(patient)
                        .header("X-Demo-Account", "patient1").contentType("application/json")
                        .content("{\"visitOrderId\":" + visitId + "}"))
                .andExpect(status().isConflict());

        mvc.perform(get("/api/queue/mine").session(patient).header("X-Demo-Account", "patient1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.checkedIn").value(true))
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.myNo").value(greaterThan(0)));

        var staff = login("staff21");
        mvc.perform(post("/api/staff/queue/call").session(staff).header("X-Demo-Account", "staff21"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currentNo").value(greaterThan(0)));
        mvc.perform(get("/api/queue/mine").session(patient).header("X-Demo-Account", "patient1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ticket.status").value("CALLED"));

        mvc.perform(post("/api/staff/queue/source").session(staff).header("X-Demo-Account", "staff21")
                        .contentType("application/json").content("{\"available\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sourceAvailable").value(false));
        mvc.perform(get("/api/queue/mine").session(patient).header("X-Demo-Account", "patient1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.message", containsString("暂不可用")))
                .andExpect(jsonPath("$.currentNo").value(nullValue()))
                .andExpect(jsonPath("$.estimatedMinutes").value(nullValue()));
        mvc.perform(post("/api/staff/queue/source").session(staff).header("X-Demo-Account", "staff21")
                        .contentType("application/json").content("{\"available\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sourceAvailable").value(true));
    }
}
