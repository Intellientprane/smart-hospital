package cn.hospital;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.time.LocalDate;
import java.time.ZoneId;

import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 第 3 天接口层：角色边界、配置校验、患者改约、医护停诊与患者端同步。 */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:day3api;DB_CLOSE_DELAY=-1")
@AutoConfigureMockMvc
class Day3ApiTest {
    @Autowired MockMvc mvc;
    @Autowired ScheduleService schedules;
    @Autowired BookingService bookings;

    private MockHttpSession login(String key) throws Exception {
        var session = new MockHttpSession();
        mvc.perform(post("/api/session").session(session).contentType("application/json")
                        .content("{\"key\":\"" + key + "\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.current.key").value(key));
        return session;
    }

    private String adminBody(int horizon, int defaultCapacity, int maxAdd) {
        return "{\"horizonDays\":" + horizon + ",\"defaultCapacity\":" + defaultCapacity
                + ",\"maxAddPerShift\":" + maxAdd + "}";
    }

    @Test
    void roleBoundariesAndOwnership() throws Exception {
        mvc.perform(get("/api/admin/rules")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/staff/schedules")).andExpect(status().isUnauthorized());

        var patient = login("patient1");
        mvc.perform(get("/api/admin/departments").session(patient).header("X-Demo-Account", "patient1"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/staff/schedules").session(patient).header("X-Demo-Account", "patient1"))
                .andExpect(status().isForbidden());

        var staff21 = login("staff21");
        mvc.perform(get("/api/admin/schedules").session(staff21).header("X-Demo-Account", "staff21"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/staff/schedules").session(staff21).header("X-Demo-Account", "staff21"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(greaterThan(0))))
                .andExpect(jsonPath("$[*].doctorId", everyItem(is(21))));

        var other = schedules.staffShifts(22).getFirst();
        mvc.perform(post("/api/staff/schedules/" + other.id() + "/publish").session(staff21)
                        .header("X-Demo-Account", "staff21"))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/staff/schedules/" + other.id() + "/add").session(staff21)
                        .header("X-Demo-Account", "staff21").contentType("application/json").content("{\"count\":1}"))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/staff/schedules/" + other.id() + "/suspend").session(staff21)
                        .header("X-Demo-Account", "staff21"))
                .andExpect(status().isNotFound());

        var admin = login("admin1");
        mvc.perform(get("/api/admin/rules").session(admin).header("X-Demo-Account", "admin1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.horizonDays").value(7));
        mvc.perform(get("/api/staff/schedules").session(admin).header("X-Demo-Account", "admin1"))
                .andExpect(status().isForbidden());
        // 其他标签页换人后，旧页面携带的过期身份不能继续操作。
        mvc.perform(get("/api/admin/rules").session(admin).header("X-Demo-Account", "patient1"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void configValidationOverHttpPointsToField() throws Exception {
        var admin = login("admin1");
        String json = "application/json";

        mvc.perform(post("/api/admin/templates").session(admin).header("X-Demo-Account", "admin1")
                        .contentType(json)
                        .content("{\"name\":\"重叠模板\",\"period\":\"AM\",\"startTime\":\"10:30\",\"endTime\":\"13:00\",\"capacity\":8,\"enabled\":true}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("时段重叠")));

        mvc.perform(post("/api/admin/templates").session(admin).header("X-Demo-Account", "admin1")
                        .contentType(json)
                        .content("{\"name\":\"负号量\",\"period\":\"PM\",\"startTime\":\"18:00\",\"endTime\":\"20:00\",\"capacity\":-2,\"enabled\":false}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("模板号量")))
                .andExpect(jsonPath("$.message", containsString("负数")));

        mvc.perform(post("/api/admin/templates").session(admin).header("X-Demo-Account", "admin1")
                        .contentType(json)
                        .content("{\"name\":\"\",\"period\":\"PM\",\"startTime\":\"18:00\",\"endTime\":\"20:00\",\"capacity\":5}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("模板名称")));

        mvc.perform(put("/api/admin/rules").session(admin).header("X-Demo-Account", "admin1")
                        .contentType(json).content(adminBody(0, 12, 10)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("放号天数")));

        mvc.perform(put("/api/admin/rules").session(admin).header("X-Demo-Account", "admin1")
                        .contentType(json).content(adminBody(7, -5, 10)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("默认号量")))
                .andExpect(jsonPath("$.message", containsString("负数")));

        mvc.perform(put("/api/admin/rules").session(admin).header("X-Demo-Account", "admin1")
                        .contentType(json).content(adminBody(7, 12, 10)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.maxAddPerShift").value(10));

        // 模板新增、修改、停用与删除。
        String created = mvc.perform(post("/api/admin/templates").session(admin).header("X-Demo-Account", "admin1")
                        .contentType(json)
                        .content("{\"name\":\"夜间门诊\",\"period\":\"PM\",\"startTime\":\"18:00\",\"endTime\":\"20:00\",\"capacity\":6,\"enabled\":false}"))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.id").value(greaterThan(2)))
                .andReturn().getResponse().getContentAsString();
        int templateId = Integer.parseInt(created.replaceAll(".*\"id\":(\\d+).*", "$1"));
        mvc.perform(put("/api/admin/templates/" + templateId).session(admin).header("X-Demo-Account", "admin1")
                        .contentType(json)
                        .content("{\"name\":\"夜间门诊\",\"period\":\"PM\",\"startTime\":\"18:30\",\"endTime\":\"20:30\",\"capacity\":8,\"enabled\":false}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.capacity").value(8));
        mvc.perform(delete("/api/admin/templates/" + templateId).session(admin).header("X-Demo-Account", "admin1"))
                .andExpect(status().isNoContent());

        // 科室与医生维护及删除保护。
        String dept = mvc.perform(post("/api/admin/departments").session(admin).header("X-Demo-Account", "admin1")
                        .contentType(json).content("{\"name\":\"   \",\"location\":\"门诊楼 4 层\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("科室名称")))
                .andReturn().getResponse().getContentAsString();
        assertTrue(dept.contains("message"));
        String createdDept = mvc.perform(post("/api/admin/departments").session(admin).header("X-Demo-Account", "admin1")
                        .contentType(json).content("{\"name\":\"康复医学科\",\"location\":\"门诊楼 4 层 A 区\"}"))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.doctorCount").value(0))
                .andReturn().getResponse().getContentAsString();
        int deptId = Integer.parseInt(createdDept.replaceAll(".*\"id\":(\\d+).*", "$1"));
        mvc.perform(post("/api/admin/doctors").session(admin).header("X-Demo-Account", "admin1")
                        .contentType(json).content("{\"departmentId\":9999,\"name\":\"测试\",\"title\":\"医师\",\"specialty\":\"康复\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("所属科室")));
        String createdDoctor = mvc.perform(post("/api/admin/doctors").session(admin).header("X-Demo-Account", "admin1")
                        .contentType(json)
                        .content("{\"departmentId\":" + deptId + ",\"name\":\"测试医生\",\"title\":\"主治医师\",\"specialty\":\"运动康复\"}"))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.departmentName").value("康复医学科"))
                .andReturn().getResponse().getContentAsString();
        int doctorId = Integer.parseInt(createdDoctor.replaceAll(".*\"id\":(\\d+).*", "$1"));
        mvc.perform(delete("/api/admin/departments/" + deptId).session(admin).header("X-Demo-Account", "admin1"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message", containsString("仍有 1 名医生")));
        mvc.perform(delete("/api/admin/doctors/21").session(admin).header("X-Demo-Account", "admin1"))
                .andExpect(status().isConflict());
        mvc.perform(delete("/api/admin/doctors/" + doctorId).session(admin).header("X-Demo-Account", "admin1"))
                .andExpect(status().isNoContent());
        mvc.perform(delete("/api/admin/departments/" + deptId).session(admin).header("X-Demo-Account", "admin1"))
                .andExpect(status().isNoContent());

        mvc.perform(post("/api/admin/schedules/generate").session(admin).header("X-Demo-Account", "admin1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.created").value(0))
                .andExpect(jsonPath("$.horizonDays").value(7));
    }

    @Test
    void patientSeesTodaySampleAndReschedulesOverHttp() throws Exception {
        var patient = login("patient1");
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Shanghai"));
        LocalDate firstDay = today.plusDays(1);
        mvc.perform(get("/api/appointments").session(patient).header("X-Demo-Account", "patient1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.date == '" + today + "')].suspended", contains(false)))
                .andExpect(jsonPath("$[?(@.date == '" + today + "')].canCancel", contains(false)))
                .andExpect(jsonPath("$[?(@.date == '" + today + "')].canReschedule", contains(false)))
                .andExpect(jsonPath("$[?(@.date == '" + today + "')].doctorId", contains(21)));

        // 患者端看到真实班次与余量：医生 31 明天上午。
        String body = "{\"doctorId\":31,\"date\":\"" + firstDay + "\",\"period\":\"AM\"}";
        mvc.perform(post("/api/appointments").session(patient).header("X-Demo-Account", "patient1")
                        .contentType("application/json").content(body))
                .andExpect(status().isCreated());
        long firstId = bookings.appointments(1).stream()
                .filter(a -> a.doctorId() == 31 && a.date().equals(firstDay) && !a.cancelled())
                .findFirst().orElseThrow().id();

        mvc.perform(post("/api/appointments/" + firstId + "/reschedule").session(patient)
                        .header("X-Demo-Account", "patient1").contentType("application/json").content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("相同")));

        mvc.perform(post("/api/appointments/" + firstId + "/reschedule").session(patient)
                        .header("X-Demo-Account", "patient1").contentType("application/json")
                        .content("{\"doctorId\":31,\"date\":\"" + firstDay + "\",\"period\":\"PM\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.message").value("改约成功"));
        var moved = bookings.appointments(1).stream().filter(a -> a.id() == firstId).findFirst().orElseThrow();
        assertEquals(Period.PM, moved.period());
        assertEquals(firstDay, moved.date());

        // 同一天同一科室只能有一条有效预约：先约心血管内科，再改约到已约的呼吸内科会冲突。
        mvc.perform(post("/api/appointments").session(patient).header("X-Demo-Account", "patient1")
                        .contentType("application/json")
                        .content("{\"doctorId\":11,\"date\":\"" + firstDay + "\",\"period\":\"AM\"}"))
                .andExpect(status().isCreated());
        long cardioId = bookings.appointments(1).stream()
                .filter(a -> a.doctorId() == 11 && a.date().equals(firstDay) && !a.cancelled())
                .findFirst().orElseThrow().id();
        mvc.perform(post("/api/appointments/" + firstId + "/reschedule").session(patient)
                        .header("X-Demo-Account", "patient1").contentType("application/json")
                        .content("{\"doctorId\":12,\"date\":\"" + firstDay + "\",\"period\":\"PM\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message", containsString("当天已预约该科室")));
        mvc.perform(post("/api/appointments/" + firstId + "/reschedule").session(login("patient2"))
                        .header("X-Demo-Account", "patient2").contentType("application/json")
                        .content("{\"doctorId\":22,\"date\":\"" + firstDay + "\",\"period\":\"AM\"}"))
                .andExpect(status().isNotFound());
        assertTrue(bookings.appointments(1).stream().anyMatch(a -> a.id() == cardioId && !a.cancelled()));
        mvc.perform(delete("/api/appointments/" + cardioId).session(patient).header("X-Demo-Account", "patient1"))
                .andExpect(status().isNoContent());
    }

    @Test
    void suspendThenPatientReschedulesOrRefunds() throws Exception {
        LocalDate day = LocalDate.now(ZoneId.of("Asia/Shanghai")).plusDays(5);
        var shiftAm = schedules.adminShifts().stream()
                .filter(s -> s.doctorId() == 21 && s.date().equals(day) && s.period() == Period.AM)
                .findFirst().orElseThrow();
        var patient1 = login("patient1");
        mvc.perform(post("/api/appointments").session(patient1).header("X-Demo-Account", "patient1")
                        .contentType("application/json")
                        .content("{\"doctorId\":21,\"date\":\"" + day + "\",\"period\":\"AM\"}"))
                .andExpect(status().isCreated());
        long id = bookings.appointments(1).stream()
                .filter(a -> a.doctorId() == 21 && a.date().equals(day) && !a.cancelled())
                .findFirst().orElseThrow().id();

        var staff21 = login("staff21");
        mvc.perform(post("/api/staff/schedules/" + shiftAm.id() + "/suspend").session(staff21)
                        .header("X-Demo-Account", "staff21"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUSPENDED"))
                .andExpect(jsonPath("$.remaining").value(0))
                .andExpect(jsonPath("$.booked").value(1));
        mvc.perform(post("/api/staff/schedules/" + shiftAm.id() + "/suspend").session(staff21)
                        .header("X-Demo-Account", "staff21"))
                .andExpect(status().isConflict());

        // 原记录仍在、带停诊标记；其他患者不能再约该班次。
        mvc.perform(get("/api/appointments").session(patient1).header("X-Demo-Account", "patient1"))
                .andExpect(jsonPath("$[?(@.id == " + id + ")].suspended", contains(true)))
                .andExpect(jsonPath("$[?(@.id == " + id + ")].cancelled", contains(false)))
                .andExpect(jsonPath("$[?(@.id == " + id + ")].canReschedule", contains(true)));
        var patient2 = login("patient2");
        mvc.perform(post("/api/appointments").session(patient2).header("X-Demo-Account", "patient2")
                        .contentType("application/json")
                        .content("{\"doctorId\":21,\"date\":\"" + day + "\",\"period\":\"AM\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message", containsString("停诊")));

        // 患者端号源同步停诊状态。
        mvc.perform(get("/api/departments/2/slots"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.doctorId == 21 && @.date == '" + day + "' && @.period == 'AM')].suspended", contains(true)))
                .andExpect(jsonPath("$[?(@.doctorId == 21 && @.date == '" + day + "' && @.period == 'AM')].remaining", contains(0)));

        // 改约后原停诊班次释放占用，患者记录更新到新班次。
        mvc.perform(post("/api/appointments/" + id + "/reschedule").session(patient1)
                        .header("X-Demo-Account", "patient1").contentType("application/json")
                        .content("{\"doctorId\":21,\"date\":\"" + day + "\",\"period\":\"PM\"}"))
                .andExpect(status().isOk());
        mvc.perform(get("/api/appointments").session(patient1).header("X-Demo-Account", "patient1"))
                .andExpect(jsonPath("$[?(@.id == " + id + ")].period", contains("PM")))
                .andExpect(jsonPath("$[?(@.id == " + id + ")].suspended", contains(false)));
        var after = schedules.adminShifts().stream().filter(s -> s.id() == shiftAm.id()).findFirst().orElseThrow();
        assertEquals(0, after.booked());
        assertEquals("SUSPENDED", after.status());
    }
}
