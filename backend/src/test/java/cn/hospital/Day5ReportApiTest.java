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

import java.time.LocalDate;
import java.util.List;

import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 第 5 天接口层：患者报告可见性、历史对比、审核退回/重新提交/通过发布与审核留痕。 */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:day5api;DB_CLOSE_DELAY=-1")
@AutoConfigureMockMvc
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class Day5ReportApiTest {
    @Autowired MockMvc mvc;
    @Autowired ReportService reports;
    @Autowired ObjectMapper json;
    @Autowired JdbcClient db;

    private MockHttpSession login(String key) throws Exception {
        var session = new MockHttpSession();
        mvc.perform(post("/api/session").session(session).contentType("application/json")
                        .content("{\"key\":\"" + key + "\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.current.key").value(key));
        return session;
    }

    private ReportService.StaffReport todayCbc() {
        LocalDate today = LocalDate.now();
        return reports.staffQueue(22).pending().stream()
                .filter(r -> "CBC".equals(r.examCode()) && today.equals(r.visitDate()))
                .findFirst().orElseThrow();
    }

    @Test
    @Order(1)
    void roleBoundaries() throws Exception {
        mvc.perform(get("/api/reports/mine")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/staff/reports")).andExpect(status().isUnauthorized());

        var patient = login("patient1");
        mvc.perform(get("/api/staff/reports").session(patient).header("X-Demo-Account", "patient1"))
                .andExpect(status().isForbidden());
        var staff = login("staff21");
        mvc.perform(get("/api/reports/mine").session(staff).header("X-Demo-Account", "staff21"))
                .andExpect(status().isForbidden());
        // 身份头与当前会话不一致时拒绝。
        mvc.perform(get("/api/reports/mine").session(patient).header("X-Demo-Account", "patient2"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @Order(2)
    void processingReportsHideBodyAndOtherPatientCannotRead() throws Exception {
        var patient = login("patient1");
        String body = mvc.perform(get("/api/reports/mine").session(patient)
                        .header("X-Demo-Account", "patient1"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        JsonNode list = json.readTree(body);
        assertTrue(list.size() >= 4, "应包含未出具、待审核、已退回和已发布样例");
        JsonNode processing = null;
        JsonNode published = null;
        for (JsonNode item : list) {
            if ("PROCESSING".equals(item.path("status").asText())) {
                assertEquals("报告出具中", item.path("statusText").asText());
                assertFalse(item.has("indicators"), "待审/未出具/已退回不得返回指标");
                assertFalse(item.has("summary"));
                assertFalse(item.has("conclusion"));
                assertFalse(item.has("reportDate"));
                assertFalse(item.has("publishedAt"));
                if ("CBC".equals(item.path("examCode").asText())) processing = item;
            }
            if ("PUBLISHED".equals(item.path("status").asText()) && published == null) published = item;
        }
        assertNotNull(processing, "当日待审核血常规应只显示报告出具中");
        assertNotNull(published, "应有两份已发布血常规供对比");
        assertTrue(published.has("indicators"));
        assertTrue(published.has("reportDate"));

        String detail = mvc.perform(get("/api/reports/" + processing.path("id").asLong()).session(patient)
                        .header("X-Demo-Account", "patient1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PROCESSING"))
                .andExpect(jsonPath("$.statusText").value("报告出具中"))
                .andExpect(jsonPath("$.indicators").doesNotExist())
                .andReturn().getResponse().getContentAsString();
        assertFalse(detail.contains("白细胞"), "接口正文不得泄露未发布内容");

        var other = login("patient2");
        mvc.perform(get("/api/reports/mine").session(other).header("X-Demo-Account", "patient2"))
                .andExpect(status().isOk()).andExpect(jsonPath("$", hasSize(0)));
        mvc.perform(get("/api/reports/" + published.path("id").asLong()).session(other)
                        .header("X-Demo-Account", "patient2"))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/reports/" + published.path("id").asLong()).session(patient)
                        .header("X-Demo-Account", "patient1"))
                .andExpect(status().isOk());
    }

    @Test
    @Order(3)
    void comparePublishedReportsAndRejectInvalid() throws Exception {
        var patient = login("patient1");
        var published = reports.patientReports(1).stream()
                .filter(r -> "PUBLISHED".equals(r.status()) && "CBC".equals(r.examCode())).toList();
        assertTrue(published.size() >= 2, "应有两份不同日期的已发布血常规");
        long newer = published.get(0).id();
        long older = published.get(1).id();

        // 参数顺序颠倒时服务端按报告日期从早到晚返回，对比表左右不颠倒。
        String body = mvc.perform(get("/api/reports/compare").param("left", String.valueOf(newer))
                        .param("right", String.valueOf(older)).session(patient)
                        .header("X-Demo-Account", "patient1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.examCode").value("CBC"))
                .andExpect(jsonPath("$.rows", hasSize(5)))
                .andReturn().getResponse().getContentAsString();
        JsonNode result = json.readTree(body);
        assertTrue(result.at("/left/reportDate").asText().compareTo(result.at("/right/reportDate").asText()) <= 0);
        boolean hasAbnormal = false;
        for (JsonNode row : result.path("rows")) {
            if ("HIGH".equals(row.path("leftFlag").asText()) || "HIGH".equals(row.path("rightFlag").asText())) {
                hasAbnormal = true;
            }
            assertTrue(row.has("name") && row.has("leftValue") && row.has("rightValue"));
        }
        assertTrue(hasAbnormal, "对比行应保留来源提供的异常标记");

        // 与出具中的报告对比被拒绝。
        long processingId = reports.patientReports(1).stream()
                .filter(r -> "PROCESSING".equals(r.status())).findFirst().orElseThrow().id();
        mvc.perform(get("/api/reports/compare").param("left", String.valueOf(newer))
                        .param("right", String.valueOf(processingId)).session(patient)
                        .header("X-Demo-Account", "patient1"))
                .andExpect(status().isConflict());
        // 缺参数、相同报告被拒绝。
        mvc.perform(get("/api/reports/compare").param("left", String.valueOf(newer)).session(patient)
                        .header("X-Demo-Account", "patient1"))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/reports/compare").param("left", String.valueOf(newer))
                        .param("right", String.valueOf(newer)).session(patient)
                        .header("X-Demo-Account", "patient1"))
                .andExpect(status().isBadRequest());
        // 其他患者拿别人报告 ID 对比按不存在处理。
        var other = login("patient2");
        mvc.perform(get("/api/reports/compare").param("left", String.valueOf(newer))
                        .param("right", String.valueOf(older)).session(other)
                        .header("X-Demo-Account", "patient2"))
                .andExpect(status().isNotFound());
    }

    @Test
    @Order(4)
    void staffQueueContainsOnlySubmittedReportsOfOwnDepartment() {
        var queue = reports.staffQueue(22);
        assertEquals("呼吸内科", queue.department());
        assertFalse(queue.pending().isEmpty());
        assertFalse(queue.returned().isEmpty());
        for (var item : queue.pending()) {
            assertEquals("PENDING_REVIEW", item.status());
            assertNotNull(item.indicators());
        }
        for (var item : queue.returned()) {
            assertEquals("RETURNED", item.status());
            assertNotNull(item.lastReturnReason());
            assertTrue(item.canResubmit());
            assertFalse(item.canReview());
        }
        for (var item : queue.pending()) {
            assertNotEquals("NOT_ISSUED", item.status(), "未出具报告不得入队");
        }
    }

    @Test
    @Order(5)
    void reviewReturnResubmitApproveAndAuditTrail() throws Exception {
        long reportId = todayCbc().id();
        var staff21 = login("staff21");
        var staff22 = login("staff22");
        var patient = login("patient1");

        // 本人提交的报告不能自己审核。
        mvc.perform(post("/api/staff/reports/" + reportId + "/approve").session(staff21)
                        .header("X-Demo-Account", "staff21").contentType("application/json")
                        .content("{\"comment\":\"自己通过\"}"))
                .andExpect(status().isForbidden());
        // 退回必须填写原因。
        mvc.perform(post("/api/staff/reports/" + reportId + "/return").session(staff22)
                        .header("X-Demo-Account", "staff22").contentType("application/json")
                        .content("{\"reason\":\"  \"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/staff/reports/" + reportId + "/return").session(staff22)
                        .header("X-Demo-Account", "staff22").contentType("application/json")
                        .content("{\"reason\":\"数值与影像不符，请核对后重新提交\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pending[?(@.id == " + reportId + ")]").isEmpty())
                .andExpect(jsonPath("$.returned[0].status").value("RETURNED"))
                .andExpect(jsonPath("$.returned[0].lastReturnReason").value("数值与影像不符，请核对后重新提交"));

        // 退回后患者端仍只显示报告出具中，且不返回正文。
        mvc.perform(get("/api/reports/" + reportId).session(patient).header("X-Demo-Account", "patient1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PROCESSING"))
                .andExpect(jsonPath("$.indicators").doesNotExist());

        // 同科医护重新提交，回到待审核。
        mvc.perform(post("/api/staff/reports/" + reportId + "/resubmit").session(staff21)
                        .header("X-Demo-Account", "staff21"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pending[0].status").value("PENDING_REVIEW"))
                .andExpect(jsonPath("$.pending[0].submittedBy").value(21));
        // 另一人审核通过并发布。
        mvc.perform(post("/api/staff/reports/" + reportId + "/approve").session(staff22)
                        .header("X-Demo-Account", "staff22").contentType("application/json")
                        .content("{\"comment\":\"复核无误，同意发布\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pending[?(@.id == " + reportId + ")]").isEmpty());

        var detail = reports.staffReport(22, reportId);
        assertEquals("PUBLISHED", detail.status());
        assertNotNull(detail.publishedAt());
        assertFalse(detail.reviews().isEmpty());
        var last = detail.reviews().get(detail.reviews().size() - 1);
        assertEquals("通过", last.conclusion());
        assertEquals("许言", last.reviewerName());
        assertEquals("复核无误，同意发布", last.reason());
        assertFalse(detail.publishedAt().isBefore(last.reviewedAt()), "发布时间不得早于审核时间");
        boolean hasReturn = detail.reviews().stream().anyMatch(r -> "退回".equals(r.conclusion())
                && "数值与影像不符，请核对后重新提交".equals(r.reason()) && "许言".equals(r.reviewerName()));
        assertTrue(hasReturn, "审核留痕必须保留退回记录，不能只留最新结论");

        // 审核日志只追加：退回与通过两条都保留，且带操作者与时间（重新提交不算审核结论）。
        assertEquals(2, detail.reviews().size());
        Integer reviewed = db.sql("""
                SELECT COUNT(*) FROM report_review_log WHERE report_id = ? AND reviewed_at IS NOT NULL
                  AND conclusion IN ('通过', '退回')
                """).param(reportId).query(Integer.class).single();
        assertEquals(2, reviewed);
        Integer operations = db.sql("""
                SELECT COUNT(*) FROM operation_log
                WHERE object_type = 'exam_report' AND object_id = ? AND actor_role = 'staff'
                """).param(reportId).query(Integer.class).single();
        assertEquals(3, operations, "退回、重新提交、通过各记一次操作日志");

        // 发布后本人可见指标与异常标记，并可和另一份已发布历史结果对比。
        String publishedBody = mvc.perform(get("/api/reports/" + reportId).session(patient)
                        .header("X-Demo-Account", "patient1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PUBLISHED"))
                .andExpect(jsonPath("$.statusText").value("已发布"))
                .andExpect(jsonPath("$.indicators", hasSize(5)))
                .andExpect(jsonPath("$.abnormalCount").value(2))
                .andExpect(jsonPath("$.reportDate").value(LocalDate.now().toString()))
                .andExpect(jsonPath("$.source").value("检验科"))
                .andReturn().getResponse().getContentAsString();
        assertNotNull(publishedBody);

        long historyCbc = reports.patientReports(1).stream()
                .filter(r -> "PUBLISHED".equals(r.status()) && "CBC".equals(r.examCode()) && r.id() != reportId)
                .findFirst().orElseThrow().id();
        mvc.perform(get("/api/reports/compare").param("left", String.valueOf(reportId))
                        .param("right", String.valueOf(historyCbc)).session(patient)
                        .header("X-Demo-Account", "patient1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rows", hasSize(5)))
                .andExpect(jsonPath("$.left.id").value(historyCbc))
                .andExpect(jsonPath("$.right.id").value(reportId));
    }
}
