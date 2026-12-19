package cn.hospital;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * 第 6 天全流程联调：管理员配置生成/医护发布 → 患者预约次日（呼吸内科 宋嘉宁）→
 * 仅限演示的业务日期推进到就诊日 → 同一就诊单缴费、幂等入账与检查入队 → 当日签到/叫号/完成 →
 * 同科另一位医护审核发布 → 患者本人查看报告，另一患者不可读，重启日期偏移可持久化。
 */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:day6flow;DB_CLOSE_DELAY=-1")
@AutoConfigureMockMvc
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class Day6FullFlowTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcClient db;
    @Autowired DemoClock clock;

    private static final LocalDate REAL_TODAY = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"));
    private static long appointmentId;
    private static long visitOrderId;
    private static long orderId;
    private static String idemKey;
    private static long ticketId;
    private static final List<Long> reportIds = new ArrayList<>();

    private MockHttpSession login(String key) throws Exception {
        var session = new MockHttpSession();
        mvc.perform(post("/api/session").session(session).contentType("application/json")
                        .content("{\"key\":\"" + key + "\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.current.key").value(key));
        return session;
    }

    private JsonNode getJson(MockHttpSession session, String key, String url) throws Exception {
        MvcResult result = mvc.perform(get(url).session(session).header("X-Demo-Account", key))
                .andExpect(status().isOk()).andReturn();
        return json.readTree(result.getResponse().getContentAsString());
    }

    @Test
    @Order(1)
    void demoDateIsAdminOnlyAndValidated() throws Exception {
        var admin = login("admin1");
        var patient = login("patient1");
        mvc.perform(get("/api/admin/demo-date")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/admin/demo-date").session(patient).header("X-Demo-Account", "patient1"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/admin/demo-date/advance").session(patient).header("X-Demo-Account", "patient1"))
                .andExpect(status().isForbidden());
        // 当前偏移为 0，业务日期与真实日期一致。
        JsonNode state = getJson(admin, "admin1", "/api/admin/demo-date");
        assertEquals(REAL_TODAY.toString(), state.path("businessDate").asText());
        assertFalse(state.path("advanced").asBoolean());
        // 越界/非法天数被拒绝，且不改变偏移。
        mvc.perform(post("/api/admin/demo-date/advance").session(admin).header("X-Demo-Account", "admin1")
                        .contentType("application/json").content("{\"days\":8}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/admin/demo-date/advance").session(admin).header("X-Demo-Account", "admin1")
                        .contentType("application/json").content("{\"days\":0}"))
                .andExpect(status().isBadRequest());
        assertEquals(0, db.sql("SELECT offset_days FROM demo_clock WHERE id = 1").query(Integer.class).single());
        // 会话接口对三类角色都返回统一业务日期。
        JsonNode session = json.readTree(mvc.perform(get("/api/session").session(patient))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertEquals(REAL_TODAY.toString(), session.path("businessDate").asText());
        assertFalse(session.path("demoDateAdvanced").asBoolean());
    }

    @Test
    @Order(2)
    void advanceThenAdminGenerateAndStaffPublish() throws Exception {
        var admin = login("admin1");
        var staff21 = login("staff21");
        // 推进 1 天：业务日期 = 真实日期 + 1。
        JsonNode advanced = json.readTree(mvc.perform(post("/api/admin/demo-date/advance").session(admin)
                        .header("X-Demo-Account", "admin1").contentType("application/json")
                        .content("{\"days\":1}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.offsetDays").value(1))
                .andExpect(jsonPath("$.advanced").value(true))
                .andReturn().getResponse().getContentAsString());
        assertEquals(REAL_TODAY.plusDays(1).toString(), advanced.path("businessDate").asText());
        assertEquals(REAL_TODAY.toString(), advanced.path("realDate").asText());

        // 管理员按规则生成缺失班次：业务放号范围前进一天后，仅最后一天缺失，新建待发布且不叠加旧号量。
        JsonNode generated = json.readTree(mvc.perform(post("/api/admin/schedules/generate").session(admin)
                        .header("X-Demo-Account", "admin1"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertEquals(26, generated.path("created").asInt(), "13 名医生 × 2 时段应只补最后 1 天");
        assertTrue(generated.path("skipped").asInt() >= 26 * 6);
        String newDate = REAL_TODAY.plusDays(8).toString();
        Integer drafts = db.sql("""
                SELECT COUNT(*) FROM schedule WHERE visit_date = ? AND status = 'DRAFT'
                """).param(LocalDate.parse(newDate)).query(Integer.class).single();
        assertEquals(26, drafts);
        long shiftId = db.sql("""
                SELECT id FROM schedule WHERE doctor_id = 21 AND visit_date = ? AND period = 'AM'
                """).param(LocalDate.parse(newDate)).query(Long.class).single();
        // 待发布班次对患者不可见，也不能预约。
        var patient = login("patient1");
        mvc.perform(post("/api/appointments").session(patient).header("X-Demo-Account", "patient1")
                        .contentType("application/json")
                        .content("{\"doctorId\":21,\"date\":\"" + newDate + "\",\"period\":\"AM\"}"))
                .andExpect(status().isConflict());
        // 医护本人在“我的排班”看到待发布班次并发布。
        mvc.perform(post("/api/staff/schedules/" + shiftId + "/publish").session(staff21)
                        .header("X-Demo-Account", "staff21"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("OPEN"));
        mvc.perform(post("/api/staff/schedules/" + shiftId + "/publish").session(staff21)
                        .header("X-Demo-Account", "staff21"))
                .andExpect(status().isConflict());
        // 发布后患者端号源可见，余量等于模板号量。
        JsonNode slots = getJson(patient, "patient1", "/api/departments/2/slots");
        JsonNode published = null;
        for (JsonNode slot : slots) {
            if (slot.path("doctorId").asInt() == 21 && newDate.equals(slot.path("date").asText())
                    && "AM".equals(slot.path("period").asText())) published = slot;
        }
        assertNotNull(published, "发布后患者端应看到新班次");
        assertEquals(12, published.path("remaining").asInt());
        assertFalse(published.path("suspended").asBoolean());
        // 操作日志记录发布前后值、操作者与时间。
        assertEquals(1, db.sql("""
                SELECT COUNT(*) FROM operation_log WHERE object_type = 'schedule' AND object_id = ?
                  AND action = 'PUBLISH' AND actor_role = 'staff' AND actor_id = 21
                """).param(shiftId).query(Integer.class).single());
    }

    @Test
    @Order(3)
    void patientBooksTomorrowAndOtherPatientCannotSeeIt() throws Exception {
        var patient2 = login("patient2");
        var patient1 = login("patient1");
        // 当前业务日期 = 真实日期 + 1，可预约范围从业务日期次日起（+2 天）。
        String visitDate = REAL_TODAY.plusDays(2).toString();
        mvc.perform(post("/api/appointments").session(patient2).header("X-Demo-Account", "patient2")
                        .contentType("application/json")
                        .content("{\"doctorId\":21,\"date\":\"" + visitDate + "\",\"period\":\"AM\"}"))
                .andExpect(status().isCreated());
        // 同日同科重复预约被拒绝，不新增记录。
        mvc.perform(post("/api/appointments").session(patient2).header("X-Demo-Account", "patient2")
                        .contentType("application/json")
                        .content("{\"doctorId\":22,\"date\":\"" + visitDate + "\",\"period\":\"AM\"}"))
                .andExpect(status().isConflict());
        JsonNode list2 = getJson(patient2, "patient2", "/api/appointments");
        assertEquals(1, list2.size());
        JsonNode appointment = list2.get(0);
        appointmentId = appointment.path("id").asLong();
        assertEquals(visitDate, appointment.path("date").asText());
        assertEquals(21, appointment.path("doctorId").asInt());
        assertTrue(appointment.path("canReschedule").asBoolean());
        visitOrderId = db.sql("SELECT id FROM visit_order WHERE appointment_id = ?")
                .param(appointmentId).query(Long.class).single();
        // 患者 1 看不到患者 2 的预约。
        JsonNode list1 = getJson(patient1, "patient1", "/api/appointments");
        for (JsonNode item : list1) assertNotEquals(appointmentId, item.path("id").asLong());
        // 号源余量按预约占用减少 1。
        JsonNode slots = getJson(patient2, "patient2", "/api/departments/2/slots");
        for (JsonNode slot : slots) {
            if (slot.path("doctorId").asInt() == 21 && visitDate.equals(slot.path("date").asText())
                    && "AM".equals(slot.path("period").asText())) {
                assertEquals(11, slot.path("remaining").asInt());
            }
        }
    }

    @Test
    @Order(4)
    void advanceToVisitDayThenPayIdempotentlyAndEnqueueOnce() throws Exception {
        var admin = login("admin1");
        var patient2 = login("patient2");
        // 再推进 1 天到就诊日（真实日期 + 2）。
        mvc.perform(post("/api/admin/demo-date/advance").session(admin).header("X-Demo-Account", "admin1")
                        .contentType("application/json").content("{\"days\":1}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.offsetDays").value(2))
                .andExpect(jsonPath("$.businessDate").value(REAL_TODAY.plusDays(2).toString()));
        assertEquals(2, clock.offsetDays());

        // 预约页状态变为已到就诊日，不能取消/改约；缴费页只读取同一就诊单。
        JsonNode list2 = getJson(patient2, "patient2", "/api/appointments");
        JsonNode appointment = list2.get(0);
        assertFalse(appointment.path("canCancel").asBoolean());
        assertFalse(appointment.path("canReschedule").asBoolean());

        JsonNode bill = getJson(patient2, "patient2", "/api/payments/bill");
        assertEquals(visitOrderId, bill.path("visitOrderId").asLong());
        assertEquals(appointmentId, bill.path("appointmentId").asLong());
        assertEquals(3, bill.path("items").size());
        assertEquals(12500, bill.path("total").asInt());
        assertEquals(7500, bill.path("insurance").asInt());
        assertEquals(5000, bill.path("self").asInt());
        for (JsonNode item : bill.path("items")) {
            assertEquals(item.path("amount").asInt(), item.path("insurance").asInt() + item.path("self").asInt(),
                    "金额=医保+自费");
        }
        // 创建订单（同一就诊单重复创建返回原单）。
        JsonNode created = json.readTree(mvc.perform(post("/api/payments/orders").session(patient2)
                        .header("X-Demo-Account", "patient2").contentType("application/json")
                        .content("{\"visitOrderId\":" + visitOrderId + "}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.orderStatus").value("PENDING"))
                .andReturn().getResponse().getContentAsString());
        orderId = created.path("orderId").asLong();
        idemKey = created.path("idemKey").asText();
        assertTrue(orderId > 0 && !idemKey.isBlank());
        mvc.perform(post("/api/payments/orders").session(patient2).header("X-Demo-Account", "patient2")
                        .contentType("application/json").content("{\"visitOrderId\":" + visitOrderId + "}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.orderId").value(orderId));
        assertEquals(1, db.sql("SELECT COUNT(*) FROM payment_order WHERE visit_order_id = ?")
                .param(visitOrderId).query(Integer.class).single());

        // 首次支付成功：入账一次，CBC/CXR 两次检查入队。
        mvc.perform(post("/api/payments/orders/" + orderId + "/pay").session(patient2)
                        .header("X-Demo-Account", "patient2").contentType("application/json")
                        .content("{\"outcome\":\"SUCCESS\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("PAID"))
                .andExpect(jsonPath("$.duplicate").value(false))
                .andExpect(jsonPath("$.enqueued").value(2));
        // 重复支付与重复成功通知都只忽略，不重复入账/入队。
        mvc.perform(post("/api/payments/orders/" + orderId + "/pay").session(patient2)
                        .header("X-Demo-Account", "patient2").contentType("application/json")
                        .content("{\"outcome\":\"SUCCESS\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.duplicate").value(true))
                .andExpect(jsonPath("$.enqueued").value(0));
        mvc.perform(post("/api/payments/callbacks").session(patient2).header("X-Demo-Account", "patient2")
                        .contentType("application/json")
                        .content("{\"orderId\":" + orderId + ",\"idemKey\":\"" + idemKey + ":SUCCESS\",\"result\":\"SUCCESS\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.duplicate").value(true))
                .andExpect(jsonPath("$.enqueued").value(0));
        assertEquals(1, db.sql("SELECT COUNT(*) FROM payment_order WHERE visit_order_id = ?")
                .param(visitOrderId).query(Integer.class).single());
        assertEquals(1, db.sql("SELECT COUNT(*) FROM payment_callback WHERE order_id = ? AND result = 'SUCCESS'")
                .param(orderId).query(Integer.class).single());
        assertEquals(2, db.sql("SELECT COUNT(*) FROM exam_request WHERE visit_order_id = ? AND status = 'QUEUED'")
                .param(visitOrderId).query(Integer.class).single());
        assertEquals(3, db.sql("SELECT COUNT(*) FROM payment_item WHERE visit_order_id = ? AND status = 'PAID'")
                .param(visitOrderId).query(Integer.class).single());
        JsonNode paidBill = getJson(patient2, "patient2", "/api/payments/bill");
        assertEquals("PAID", paidBill.path("orderStatus").asText());
        assertEquals(2, paidBill.path("queuedExams").size());

        // 同一就诊单生成两份待审核报告（CBC/CXR），患者此时只看到“报告出具中”。
        var rows = db.sql("""
                SELECT id, exam_code, status, visit_order_id, patient_id, submitted_by
                FROM exam_report WHERE visit_order_id = ? ORDER BY id
                """).param(visitOrderId).query((rs, n) -> new Object[]{rs.getLong("id"), rs.getString("exam_code"),
                rs.getString("status"), rs.getLong("visit_order_id"), rs.getInt("patient_id"),
                rs.getInt("submitted_by")}).list();
        assertEquals(2, rows.size(), "缴费后应为同一就诊单准备两份报告");
        for (Object[] row : rows) {
            reportIds.add((Long) row[0]);
            assertEquals("PENDING_REVIEW", row[2]);
            assertEquals(visitOrderId, row[3]);
            assertEquals(2, row[4]);
            assertEquals(21, row[5], "提交人应为该就诊单的接诊医生宋嘉宁");
        }
        JsonNode mine = getJson(patient2, "patient2", "/api/reports/mine");
        assertEquals(2, mine.size());
        for (JsonNode report : mine) {
            assertEquals("PROCESSING", report.path("status").asText());
            assertEquals("报告出具中", report.path("statusText").asText());
            assertFalse(report.has("indicators"));
            assertFalse(report.has("summary"));
            assertFalse(report.has("conclusion"));
            assertFalse(report.has("reportDate"));
        }
        mvc.perform(get("/api/reports/" + reportIds.get(0)).session(patient2)
                        .header("X-Demo-Account", "patient2"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("PROCESSING"))
                .andExpect(jsonPath("$.indicators").doesNotExist());
    }

    @Test
    @Order(5)
    void checkInCallCompleteAndSourceGuard() throws Exception {
        var patient2 = login("patient2");
        var staff21 = login("staff21");
        // 仅用同一就诊单签到一次。
        String ticket = mvc.perform(post("/api/queue/checkin").session(patient2)
                        .header("X-Demo-Account", "patient2").contentType("application/json")
                        .content("{\"visitOrderId\":" + visitOrderId + "}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("WAITING"))
                .andExpect(jsonPath("$.visitOrderId").value(visitOrderId))
                .andReturn().getResponse().getContentAsString();
        ticketId = json.readTree(ticket).path("id").asLong();
        mvc.perform(post("/api/queue/checkin").session(patient2).header("X-Demo-Account", "patient2")
                        .contentType("application/json").content("{\"visitOrderId\":" + visitOrderId + "}"))
                .andExpect(status().isConflict());
        JsonNode mine = getJson(patient2, "patient2", "/api/queue/mine");
        assertTrue(mine.path("checkedIn").asBoolean());
        assertTrue(mine.path("available").asBoolean());

        // 医护叫下一号：只推进本人队列。
        JsonNode called = json.readTree(mvc.perform(post("/api/staff/queue/call").session(staff21)
                        .header("X-Demo-Account", "staff21"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertEquals(1, called.path("currentNo").asInt());
        boolean found = false;
        for (JsonNode t : called.path("tickets")) {
            if (t.path("id").asLong() == ticketId) {
                found = true;
                assertEquals("CALLED", t.path("status").asText());
                assertEquals(visitOrderId, t.path("visitOrderId").asLong());
            }
        }
        assertTrue(found, "医护队列应出现同一就诊单的候诊票据");
        JsonNode progress = getJson(patient2, "patient2", "/api/queue/mine");
        assertEquals("CALLED", progress.path("ticket").path("status").asText());
        assertEquals(1, progress.path("currentNo").asInt());
        assertEquals(1, progress.path("myNo").asInt());

        // 数据源中断时不返回当前号与等待时间，也不允许继续叫号；恢复后正常完成就诊。
        mvc.perform(post("/api/staff/queue/source").session(staff21).header("X-Demo-Account", "staff21")
                        .contentType("application/json").content("{\"available\":false}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.sourceAvailable").value(false));
        mvc.perform(get("/api/queue/mine").session(patient2).header("X-Demo-Account", "patient2"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.currentNo").value(nullValue()))
                .andExpect(jsonPath("$.estimatedMinutes").value(nullValue()))
                .andExpect(jsonPath("$.message", containsString("暂不可用")));
        mvc.perform(post("/api/staff/queue/call").session(staff21).header("X-Demo-Account", "staff21"))
                .andExpect(status().isConflict());
        mvc.perform(post("/api/staff/queue/source").session(staff21).header("X-Demo-Account", "staff21")
                        .contentType("application/json").content("{\"available\":true}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.sourceAvailable").value(true));
        mvc.perform(post("/api/staff/queue/" + ticketId + "/done").session(staff21)
                        .header("X-Demo-Account", "staff21"))
                .andExpect(status().isOk());
        mvc.perform(get("/api/queue/mine").session(patient2).header("X-Demo-Account", "patient2"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.ticket.status").value("DONE"));
    }

    @Test
    @Order(6)
    void anotherStaffReviewsPublishesThenPatientSeesOwnReportsOnly() throws Exception {
        var patient2 = login("patient2");
        var patient1 = login("patient1");
        var staff21 = login("staff21");
        var staff22 = login("staff22");

        // 待审队列只含本科室；宋嘉宁是提交人，不能自审/退回。
        JsonNode q21 = getJson(staff21, "staff21", "/api/staff/reports");
        JsonNode q22 = getJson(staff22, "staff22", "/api/staff/reports");
        assertEquals("呼吸内科", q22.path("department").asText());
        for (JsonNode item : q21.path("pending")) {
            if (reportIds.contains(item.path("id").asLong())) {
                assertFalse(item.path("canReview").asBoolean(), "本人提交的报告不能自审");
            }
        }
        for (JsonNode item : q22.path("pending")) {
            if (reportIds.contains(item.path("id").asLong())) {
                assertTrue(item.path("canReview").asBoolean());
                assertEquals(visitOrderId, item.path("visitOrderId").asLong());
                assertEquals(2, item.path("patientId").asInt());
            }
        }
        mvc.perform(post("/api/staff/reports/" + reportIds.get(0) + "/approve").session(staff21)
                        .header("X-Demo-Account", "staff21").contentType("application/json")
                        .content("{\"comment\":\"自审\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/staff/reports/" + reportIds.get(0) + "/return").session(staff21)
                        .header("X-Demo-Account", "staff21").contentType("application/json")
                        .content("{\"reason\":\"自退\"}"))
                .andExpect(status().isForbidden());
        // 退回必须填写原因。
        mvc.perform(post("/api/staff/reports/" + reportIds.get(0) + "/return").session(staff22)
                        .header("X-Demo-Account", "staff22").contentType("application/json")
                        .content("{\"reason\":\"   \"}"))
                .andExpect(status().isBadRequest());
        // 许言退回 CBC：患者仍为“报告出具中”，重提后由许言通过。
        mvc.perform(post("/api/staff/reports/" + reportIds.get(0) + "/return").session(staff22)
                        .header("X-Demo-Account", "staff22").contentType("application/json")
                        .content("{\"reason\":\"请核对采血管标识后重新提交\"}"))
                .andExpect(status().isOk());
        mvc.perform(get("/api/reports/" + reportIds.get(0)).session(patient2)
                        .header("X-Demo-Account", "patient2"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("PROCESSING"))
                .andExpect(jsonPath("$.indicators").doesNotExist());
        mvc.perform(post("/api/staff/reports/" + reportIds.get(0) + "/resubmit").session(staff21)
                        .header("X-Demo-Account", "staff21"))
                .andExpect(status().isOk());
        mvc.perform(post("/api/staff/reports/" + reportIds.get(0) + "/approve").session(staff22)
                        .header("X-Demo-Account", "staff22").contentType("application/json")
                        .content("{\"comment\":\"复核无误，同意发布\"}"))
                .andExpect(status().isOk());
        // 另一份 CXR 由许言直接通过发布。
        mvc.perform(post("/api/staff/reports/" + reportIds.get(1) + "/approve").session(staff22)
                        .header("X-Demo-Account", "staff22").contentType("application/json")
                        .content("{\"comment\":\"影像清晰，同意发布\"}"))
                .andExpect(status().isOk());

        // 患者本人可见两份已发布报告：日期、指标、来源与异常标记均对应同一就诊单。
        JsonNode mine = getJson(patient2, "patient2", "/api/reports/mine");
        assertEquals(2, mine.size());
        for (JsonNode report : mine) {
            long id = report.path("id").asLong();
            assertTrue(reportIds.contains(id));
            assertEquals("PUBLISHED", report.path("status").asText());
            assertEquals("已发布", report.path("statusText").asText());
            assertEquals(REAL_TODAY.plusDays(2).toString(), report.path("reportDate").asText());
            assertTrue(report.path("publishedAt").asText().compareTo(REAL_TODAY.plusDays(2).toString()) >= 0);
            assertTrue(report.has("indicators") && report.path("indicators").size() > 0);
            assertTrue(report.has("summary") && report.has("conclusion") && report.has("source"));
        }
        JsonNode cbc = getJson(patient2, "patient2", "/api/reports/" + reportIds.get(0));
        assertEquals("CBC", cbc.path("examCode").asText());
        assertEquals(5, cbc.path("indicators").size());
        assertEquals(2, cbc.path("abnormalCount").asInt());
        JsonNode cxr = getJson(patient2, "patient2", "/api/reports/" + reportIds.get(1));
        assertEquals("CXR", cxr.path("examCode").asText());
        assertEquals(2, cxr.path("indicators").size());

        // 审核留痕：退回与通过都保留，含审核人、时间与结论。
        assertEquals(2, db.sql("SELECT COUNT(*) FROM report_review_log WHERE report_id = ?")
                .param(reportIds.get(0)).query(Integer.class).single());
        assertEquals(1, db.sql("SELECT COUNT(*) FROM report_review_log WHERE report_id = ?")
                .param(reportIds.get(1)).query(Integer.class).single());
        assertEquals("通过", db.sql("""
                SELECT conclusion FROM report_review_log WHERE report_id = ? ORDER BY reviewed_at DESC, id DESC LIMIT 1
                """).param(reportIds.get(0)).query(String.class).single());

        // 另一患者不能读取或对比患者 2 的报告，自己的列表也不串入。
        for (long id : reportIds) {
            mvc.perform(get("/api/reports/" + id).session(patient1).header("X-Demo-Account", "patient1"))
                    .andExpect(status().isNotFound());
        }
        mvc.perform(get("/api/reports/compare").param("left", String.valueOf(reportIds.get(0)))
                        .param("right", String.valueOf(reportIds.get(1))).session(patient1)
                        .header("X-Demo-Account", "patient1"))
                .andExpect(status().isNotFound());
        for (JsonNode item : getJson(patient1, "patient1", "/api/reports/mine")) {
            assertFalse(reportIds.contains(item.path("id").asLong()));
        }
        // 同一就诊单的多份报告标识与患者标识在数据库中一致。
        assertEquals(2, db.sql("""
                SELECT COUNT(*) FROM exam_report r JOIN exam_request e ON e.visit_order_id = r.visit_order_id
                    AND e.exam_code = r.exam_code
                WHERE r.visit_order_id = ? AND r.patient_id = 2 AND e.patient_id = 2 AND e.status = 'QUEUED'
                """).param(visitOrderId).query(Integer.class).single());
    }

    @Test
    @Order(7)
    void resetDemoDateRestoresRealDayAndPersistsOffset() throws Exception {
        var admin = login("admin1");
        // 推进后偏移已写入数据库（重启可恢复），恢复真实日期后归零。
        assertEquals(2, db.sql("SELECT offset_days FROM demo_clock WHERE id = 1").query(Integer.class).single());
        JsonNode reset = json.readTree(mvc.perform(post("/api/admin/demo-date/reset").session(admin)
                        .header("X-Demo-Account", "admin1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.offsetDays").value(0))
                .andExpect(jsonPath("$.advanced").value(false))
                .andReturn().getResponse().getContentAsString());
        assertEquals(REAL_TODAY.toString(), reset.path("businessDate").asText());
        assertEquals(0, db.sql("SELECT offset_days FROM demo_clock WHERE id = 1").query(Integer.class).single());
        assertEquals(0, clock.offsetDays());
        // 重复恢复是幂等的，不再追加操作日志。
        int logsBefore = db.sql("SELECT COUNT(*) FROM operation_log WHERE object_type = 'demo_clock'")
                .query(Integer.class).single();
        mvc.perform(post("/api/admin/demo-date/reset").session(admin).header("X-Demo-Account", "admin1"))
                .andExpect(status().isOk());
        assertEquals(logsBefore, db.sql("SELECT COUNT(*) FROM operation_log WHERE object_type = 'demo_clock'")
                .query(Integer.class).single());
        // 数据已在“未来业务日”落库：预约、缴费、审核记录重启后仍可查（由持久化文件/内存库保留）。
        assertEquals(1, db.sql("SELECT COUNT(*) FROM payment_order WHERE visit_order_id = ? AND status = 'PAID'")
                .param(visitOrderId).query(Integer.class).single());
        assertEquals(2, db.sql("SELECT COUNT(*) FROM exam_report WHERE visit_order_id = ? AND status = 'PUBLISHED'")
                .param(visitOrderId).query(Integer.class).single());
    }
}
