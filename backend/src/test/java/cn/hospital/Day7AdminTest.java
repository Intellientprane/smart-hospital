package cn.hospital;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MockMvc;

import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 第 7 天：新增医生后可取消排班再删除；有预约时拒绝清除。 */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:day7admin;DB_CLOSE_DELAY=-1")
@AutoConfigureMockMvc
class Day7AdminTest {
    @Autowired MockMvc mvc;
    @Autowired JdbcClient db;
    @Autowired DirectoryService directory;

    private MockHttpSession login(String key) throws Exception {
        var s = new MockHttpSession();
        mvc.perform(post("/api/session").session(s).contentType("application/json")
                        .content("{\"key\":\"" + key + "\"}"))
                .andExpect(status().isOk());
        return s;
    }

    private int createDoctor(MockHttpSession admin, String name) throws Exception {
        String body = "{\"departmentId\":1,\"name\":\"" + name + "\",\"title\":\"主治医师\",\"specialty\":\"测试\"}";
        String res = mvc.perform(post("/api/admin/doctors").session(admin)
                        .header("X-Demo-Account", "admin1").contentType("application/json").content(body))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return Integer.parseInt(res.replaceAll(".*\"id\":(\\d+).*", "$1"));
    }

    @Test
    void clearSchedulesThenDeleteDoctor() throws Exception {
        var admin = login("admin1");
        int id = createDoctor(admin, "测试医生甲");
        // 造一条排班
        db.sql("""
                INSERT INTO schedule(doctor_id, visit_date, period, capacity, added, status)
                SELECT ?, CURRENT_DATE + 1, 'AM', 5, 0, 'DRAFT' FROM doctor WHERE id = ?
                """).params(id, id).update();

        // 医生列表应带排班数
        mvc.perform(get("/api/admin/doctors").session(admin).header("X-Demo-Account", "admin1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.id == " + id + ")].scheduleCount", hasItem(1)));

        // 有排班时不能直接删
        mvc.perform(delete("/api/admin/doctors/" + id).session(admin).header("X-Demo-Account", "admin1"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message", containsString("取消排班")));

        // 取消排班成功
        mvc.perform(post("/api/admin/doctors/" + id + "/clear-schedules").session(admin)
                        .header("X-Demo-Account", "admin1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deleted").value(1));
        assertEquals(0, db.sql("SELECT COUNT(*) FROM schedule WHERE doctor_id = ?")
                .param(id).query(Integer.class).single());

        // 现在可以删除
        mvc.perform(delete("/api/admin/doctors/" + id).session(admin).header("X-Demo-Account", "admin1"))
                .andExpect(status().isNoContent());
        assertEquals(0, db.sql("SELECT COUNT(*) FROM doctor WHERE id = ?")
                .param(id).query(Integer.class).single());
    }

    @Test
    void cannotClearSchedulesWhenAppointmentExists() throws Exception {
        var admin = login("admin1");
        int id = createDoctor(admin, "测试医生乙");
        // 造一条预约（当日样例即可）
        db.sql("""
                INSERT INTO appointment(patient_id, department_id, doctor_id, visit_date, period)
                SELECT 1, department_id, ?, CURRENT_DATE, 'AM' FROM doctor WHERE id = ?
                """).params(id, id).update();
        db.sql("""
                INSERT INTO schedule(doctor_id, visit_date, period, capacity, added, status)
                SELECT ?, CURRENT_DATE, 'AM', 5, 0, 'OPEN' FROM doctor WHERE id = ?
                """).params(id, id).update();

        mvc.perform(post("/api/admin/doctors/" + id + "/clear-schedules").session(admin)
                        .header("X-Demo-Account", "admin1"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message", containsString("有效预约")));
        assertTrue(db.sql("SELECT COUNT(*) FROM schedule WHERE doctor_id = ?")
                .param(id).query(Integer.class).single() >= 1);
    }
}
