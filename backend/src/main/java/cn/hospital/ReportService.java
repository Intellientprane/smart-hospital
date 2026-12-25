package cn.hospital;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.springframework.http.HttpStatus.*;

/**
 * 第 5 天 UC-11 医护审核发布、UC-04 患者报告查询。
 * 患者只能看到本人已发布的报告正文；待审核、已退回、未出具一律只返回“报告出具中”。
 * 审核必须由同科室其他医护完成，退回必须填写原因，每次审核追加一条不可覆盖的记录。
 */
@Service
public class ReportService {
    public record Indicator(long id, String name, String value, String unit, String referenceRange, String flag) {}
    public record ReviewLog(long id, int reviewerId, String reviewerName, LocalDateTime reviewedAt,
                            String conclusion, String reason) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PatientReport(long id, String examCode, String examName, String status, String statusText,
                                LocalDate reportDate, LocalDate visitDate, String department, String doctor,
                                LocalDateTime publishedAt, Integer abnormalCount, List<Indicator> indicators,
                                String source, String summary, String conclusion) {}
    public record CompareRow(String name, String unit, String referenceRange, String leftValue, String rightValue,
                             String leftFlag, String rightFlag) {}
    public record Comparison(String examCode, String examName, PatientReport left, PatientReport right,
                             List<CompareRow> rows) {}
    public record StaffReport(long id, long visitOrderId, int patientId, String patientName, String examCode,
                              String examName, LocalDate visitDate, String department, String doctor,
                              String status, String statusText, LocalDate reportDate, String summary,
                              String conclusion, String source, List<Indicator> indicators,
                              List<ReviewLog> reviews, Integer submittedBy, String submittedByName,
                              LocalDateTime submittedAt, LocalDateTime publishedAt,
                              boolean canReview, boolean canResubmit, String lastReturnReason) {}
    public record StaffQueue(String department, List<StaffReport> pending, List<StaffReport> returned) {}

    private record ReportRow(long id, long visitOrderId, int patientId, String examCode, String examName,
                             LocalDate reportDate, LocalDate visitDate, String status, String summary,
                             String conclusion, String source, Integer submittedBy, String submittedByName,
                             LocalDateTime submittedAt, LocalDateTime publishedAt, String department,
                             String doctor) {}
    private record VisitRow(long visitOrderId, long appointmentId, int doctorId, int patientId,
                            String department, String doctor, LocalDate visitDate) {}
    private record AppointmentRow(long id, int doctorId, int patientId, LocalDate visitDate,
                                  String department, String doctor) {}
    private record IndicatorSeed(String name, String value, String unit, String referenceRange, String flag) {}
    private record MockReport(String summary, String conclusion, String source, List<IndicatorSeed> indicators) {}

    private static final String REPORT_SELECT = """
            SELECT r.id, r.visit_order_id, r.patient_id, r.exam_code, r.exam_name, r.report_date, r.status,
                   r.summary, r.conclusion, r.source, r.submitted_by, r.submitted_at, r.published_at,
                   a.visit_date, p.name AS department, d.name AS doctor, sd.name AS submitted_by_name
            FROM exam_report r
            JOIN visit_order vo ON vo.id = r.visit_order_id
            JOIN appointment a ON a.id = vo.appointment_id
            JOIN department p ON p.id = a.department_id
            JOIN doctor d ON d.id = a.doctor_id
            LEFT JOIN doctor sd ON sd.id = r.submitted_by
            """;

    private final JdbcClient db;
    private final Clock clock;
    private final OperationLog log;
    private final Inbox inbox;
    private final VisitOrderStateService states;

    public ReportService(JdbcClient db, Clock clock, OperationLog log, Inbox inbox,
                         VisitOrderStateService states) {
        this.inbox = inbox;
        this.db = db;
        this.clock = clock;
        this.log = log;
        this.states = states;
    }

    // ----- 患者端：报告查询与历史对比（UC-04）-----

    public List<PatientReport> patientReports(int patientId) {
        return query("WHERE r.patient_id = ? ORDER BY COALESCE(r.report_date, a.visit_date) DESC, r.id DESC",
                patientId).stream().map(this::toPatient).toList();
    }

    public PatientReport patientReport(int patientId, long reportId) {
        var detail = query("WHERE r.id = ? AND r.patient_id = ?", reportId, patientId).stream().findFirst()
                .map(this::toPatient)
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "报告不存在"));
        if ("PUBLISHED".equals(detail.status())) viewed(patientId, reportId);
        return detail;
    }

    private void viewed(int patientId, long reportId) {
        log.record("patient", patientId, "exam_report", reportId, "VIEW", "READ", "已发布", "已查阅");
    }

    public Comparison compare(int patientId, Long leftId, Long rightId) {
        if (leftId == null || rightId == null) throw bad("请选择两份已发布的报告进行对比");
        if (leftId.equals(rightId)) throw bad("请选择两份不同的报告进行对比");
        var leftRow = requirePatientRow(patientId, leftId);
        var rightRow = requirePatientRow(patientId, rightId);
        if (!"PUBLISHED".equals(leftRow.status()) || !"PUBLISHED".equals(rightRow.status())) {
            throw new ResponseStatusException(CONFLICT, "仅已发布的报告可以对比");
        }
        if (!leftRow.examCode().equals(rightRow.examCode())) {
            throw bad("请选择同一检查项目的两份报告进行对比");
        }
        PatientReport left = toPatient(leftRow);
        PatientReport right = toPatient(rightRow);
        viewed(patientId, leftId);
        viewed(patientId, rightId);
        if (left.reportDate() != null && right.reportDate() != null
                && left.reportDate().isAfter(right.reportDate())) {
            PatientReport swap = left;
            left = right;
            right = swap;
        }
        Map<String, Indicator> leftMap = indexIndicators(left.indicators());
        Map<String, Indicator> rightMap = indexIndicators(right.indicators());
        Set<String> names = new LinkedHashSet<>(leftMap.keySet());
        names.addAll(rightMap.keySet());
        List<CompareRow> rows = new ArrayList<>();
        for (String name : names) {
            Indicator l = leftMap.get(name);
            Indicator r = rightMap.get(name);
            Indicator base = l != null ? l : r;
            rows.add(new CompareRow(name, base.unit(), base.referenceRange(),
                    l == null ? null : l.value(), r == null ? null : r.value(),
                    l == null ? null : l.flag(), r == null ? null : r.flag()));
        }
        return new Comparison(left.examCode(), left.examName(), left, right, rows);
    }

    // ----- 医护端：待审队列与审核发布（UC-11）-----

    public StaffQueue staffQueue(int staffId) {
        int departmentId = staffDepartment(staffId);
        String department = db.sql("SELECT name FROM department WHERE id = ?")
                .param(departmentId).query(String.class).single();
        var rows = query("""
                WHERE a.department_id = ? AND r.status IN ('PENDING_REVIEW', 'RETURNED')
                ORDER BY r.updated_at DESC, r.id DESC
                """, departmentId);
        List<StaffReport> pending = new ArrayList<>();
        List<StaffReport> returned = new ArrayList<>();
        for (ReportRow row : rows) {
            StaffReport item = toStaff(row, staffId);
            if ("PENDING_REVIEW".equals(row.status())) pending.add(item);
            else returned.add(item);
        }
        return new StaffQueue(department, pending, returned);
    }

    public StaffReport staffReport(int staffId, long reportId) {
        int departmentId = staffDepartment(staffId);
        return query("WHERE r.id = ? AND a.department_id = ?", reportId, departmentId).stream().findFirst()
                .map(row -> toStaff(row, staffId))
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "报告不存在"));
    }

    @Transactional
    public StaffQueue returnReport(int staffId, long reportId, String reason) {
        String text = reason == null ? "" : reason.trim();
        if (text.isEmpty()) throw bad("请填写退回原因");
        if (text.length() > 300) throw bad("退回原因不能超过 300 字");
        ReportRow row = requireStaffRow(staffId, reportId);
        if (!"PENDING_REVIEW".equals(row.status())) {
            throw new ResponseStatusException(CONFLICT, "当前报告不在待审核状态");
        }
        requireOtherReviewer(row, staffId);
        LocalDateTime now = LocalDateTime.now(clock);
        int changed = db.sql("""
                UPDATE exam_report SET status = 'RETURNED', updated_at = ?
                WHERE id = ? AND status = 'PENDING_REVIEW'
                """).params(now, reportId).update();
        if (changed == 0) throw new ResponseStatusException(CONFLICT, "报告状态已变化，请刷新后重试");
        insertReview(reportId, staffId, staffName(staffId), "退回", text,
                "PENDING_REVIEW", "RETURNED", now);
        log.record("staff", staffId, "exam_report", reportId, "RETURN", "RETURNED",
                "PENDING_REVIEW", "退回原因：" + text);
        return staffQueue(staffId);
    }

    @Transactional
    public StaffQueue approveReport(int staffId, long reportId, String comment) {
        String text = comment == null ? "" : comment.trim();
        if (text.length() > 300) throw bad("审核意见不能超过 300 字");
        ReportRow row = requireStaffRow(staffId, reportId);
        if (!"PENDING_REVIEW".equals(row.status())) {
            throw new ResponseStatusException(CONFLICT, "当前报告不在待审核状态");
        }
        requireOtherReviewer(row, staffId);
        LocalDateTime now = LocalDateTime.now(clock);
        int changed = db.sql("""
                UPDATE exam_report SET status = 'PUBLISHED', published_at = ?, updated_at = ?
                WHERE id = ? AND status = 'PENDING_REVIEW'
                """).params(now, now, reportId).update();
        if (changed == 0) throw new ResponseStatusException(CONFLICT, "报告状态已变化，请刷新后重试");
        insertReview(reportId, staffId, staffName(staffId), "通过", text,
                "PENDING_REVIEW", "PUBLISHED", now);
        inbox.send(row.patientId(), "REPORT", reportId);
        log.record("staff", staffId, "exam_report", reportId, "APPROVE", "PUBLISHED",
                "PENDING_REVIEW", text.isEmpty() ? "审核通过并发布" : "审核通过并发布；意见：" + text);
        states.onExamsPublished(row.visitOrderId(), staffId);
        return staffQueue(staffId);
    }

    @Transactional
    public StaffQueue resubmitReport(int staffId, long reportId) {
        ReportRow row = requireStaffRow(staffId, reportId);
        if (!"RETURNED".equals(row.status())) {
            throw new ResponseStatusException(CONFLICT, "只有已退回的报告可以重新提交");
        }
        LocalDateTime now = LocalDateTime.now(clock);
        int changed = db.sql("""
                UPDATE exam_report SET status = 'PENDING_REVIEW', submitted_by = ?, submitted_at = ?, updated_at = ?
                WHERE id = ? AND status = 'RETURNED'
                """).params(staffId, now, now, reportId).update();
        if (changed == 0) throw new ResponseStatusException(CONFLICT, "报告状态已变化，请刷新后重试");
        log.record("staff", staffId, "exam_report", reportId, "RESUBMIT", "PENDING_REVIEW",
                "RETURNED", "重新提交待审核");
        return staffQueue(staffId);
    }

    // ----- 第 6 天：缴费后同一就诊单的检查报告进入审核队列（跨日串联）-----

    /**
     * 支付成功且检查项目已入队（exam_request=QUEUED）后调用：为同一 visit_order_id 的每个检查项目
     * 准备待审核报告，提交人取该就诊单的接诊医生；已有已退回/已发布/待审核报告不覆盖，
     * 第 5 天种子的“未出具”报告在缴费后补齐指标并转入待审核。重复回调不会重复生成。
     */
    @Transactional
    public void onExamsPaid(long visitOrderId) {
        VisitRow visit = db.sql("""
                SELECT vo.id AS visit_order_id, vo.appointment_id, a.doctor_id, a.patient_id,
                       a.visit_date, p.name AS department, d.name AS doctor
                FROM visit_order vo
                JOIN appointment a ON a.id = vo.appointment_id
                JOIN department p ON p.id = a.department_id
                JOIN doctor d ON d.id = a.doctor_id
                WHERE vo.id = ?
                """).param(visitOrderId).query((rs, row) -> new VisitRow(rs.getLong("visit_order_id"),
                rs.getLong("appointment_id"), rs.getInt("doctor_id"), rs.getInt("patient_id"),
                rs.getString("department"), rs.getString("doctor"),
                rs.getObject("visit_date", LocalDate.class))).optional().orElse(null);
        if (visit == null) return;
        var exams = db.sql("""
                SELECT exam_code, exam_name FROM exam_request
                WHERE visit_order_id = ? AND status = 'QUEUED' ORDER BY id
                """).param(visitOrderId).query((rs, row) -> new String[]{rs.getString("exam_code"),
                rs.getString("exam_name")}).list();
        LocalDateTime now = LocalDateTime.now(clock);
        for (String[] exam : exams) {
            String code = exam[0];
            String name = exam[1];
            MockReport mock = mockReport(code, name);
            var existing = db.sql("""
                    SELECT id, status FROM exam_report WHERE visit_order_id = ? AND exam_code = ?
                    """).params(visitOrderId, code)
                    .query((rs, row) -> new Object[]{rs.getLong("id"), rs.getString("status")})
                    .optional().orElse(null);
            if (existing == null) {
                long id = insertReport(visit, code, name, visit.visitDate(), "PENDING_REVIEW",
                        mock.summary(), mock.conclusion(), mock.source(), visit.doctorId(), now, null);
                insertIndicators(id, mock.indicators());
                log.record("staff", visit.doctorId(), "exam_report", id, "SUBMIT", "PENDING_REVIEW", "无",
                        "缴费后检查完成，提交同科另一位医护审核");
            } else if ("NOT_ISSUED".equals(existing[1])) {
                long id = (Long) existing[0];
                int changed = db.sql("""
                        UPDATE exam_report SET status = 'PENDING_REVIEW', summary = ?, conclusion = ?, source = ?,
                                               submitted_by = ?, submitted_at = ?, updated_at = ?
                        WHERE id = ? AND status = 'NOT_ISSUED'
                        """).params(mock.summary(), mock.conclusion(), mock.source(), visit.doctorId(), now, now, id)
                        .update();
                if (changed > 0) {
                    if (indicators(id).isEmpty()) insertIndicators(id, mock.indicators());
                    log.record("staff", visit.doctorId(), "exam_report", id, "SUBMIT", "PENDING_REVIEW",
                            "NOT_ISSUED", "缴费后检查完成，补录结果并提交同科另一位医护审核");
                }
            }
        }
    }

    private MockReport mockReport(String examCode, String examName) {
        if ("CBC".equals(examCode)) {
            return new MockReport("血常规检验结果", "白细胞计数及 C 反应蛋白轻度升高，建议结合临床症状随访复查。",
                    "检验科", List.of(
                    new IndicatorSeed("白细胞计数 (WBC)", "9.8", "×10⁹/L", "3.5–9.5", "HIGH"),
                    new IndicatorSeed("中性粒细胞比例", "72.0", "%", "40–75", "NORMAL"),
                    new IndicatorSeed("血红蛋白 (HGB)", "141", "g/L", "130–175", "NORMAL"),
                    new IndicatorSeed("血小板计数 (PLT)", "205", "×10⁹/L", "125–350", "NORMAL"),
                    new IndicatorSeed("C反应蛋白 (CRP)", "18.2", "mg/L", "0–10", "HIGH")));
        }
        if ("CXR".equals(examCode)) {
            return new MockReport("胸部正位片", "双肺纹理增粗，请结合临床。", "影像科", List.of(
                    new IndicatorSeed("肺野", "双肺纹理增粗", "—", "双肺纹理清晰", "HIGH"),
                    new IndicatorSeed("心影", "大小形态正常", "—", "大小形态正常", "NORMAL")));
        }
        return new MockReport(examName + "检查结果", "未见明显异常，请结合临床。", "医技科", List.of(
                new IndicatorSeed(examName + "结果", "未见明显异常", "—", "未见明显异常", "NORMAL")));
    }

    // ----- 第 5 天演示种子：只在报告表为空时写入一次 -----

    @Transactional
    public void seedReports() {
        int count = db.sql("SELECT COUNT(*) FROM exam_report").query(Integer.class).single();
        if (count > 0) return;
        LocalDate today = LocalDate.now(clock);
        VisitRow todayVisit = todayVisit(1, today);
        if (todayVisit != null) {
            long cbcId = insertReport(todayVisit, "CBC", "血常规检查", today, "PENDING_REVIEW",
                    "血常规检验结果", "白细胞计数及 C 反应蛋白轻度升高，建议结合临床症状随访复查。",
                    "检验科", todayVisit.doctorId(), today.atTime(9, 30), null);
            insertIndicators(cbcId, List.of(
                    new IndicatorSeed("白细胞计数 (WBC)", "9.8", "×10⁹/L", "3.5–9.5", "HIGH"),
                    new IndicatorSeed("中性粒细胞比例", "72.0", "%", "40–75", "NORMAL"),
                    new IndicatorSeed("血红蛋白 (HGB)", "141", "g/L", "130–175", "NORMAL"),
                    new IndicatorSeed("血小板计数 (PLT)", "205", "×10⁹/L", "125–350", "NORMAL"),
                    new IndicatorSeed("C反应蛋白 (CRP)", "18.2", "mg/L", "0–10", "HIGH")));
            insertReport(todayVisit, "CXR", "胸部 X 线检查", today, "NOT_ISSUED",
                    null, null, "影像科", null, null, null);
        }
        var day14 = ensureVisit(1, 21, today.minusDays(14));
        if (day14 != null) {
            long id = insertReport(day14, "CBC", "血常规检查", today.minusDays(14), "PUBLISHED",
                    "血常规检验结果", "各项指标均在参考范围内。", "检验科", day14.doctorId(),
                    today.minusDays(14).atTime(9, 20), today.minusDays(14).atTime(15, 0));
            insertIndicators(id, List.of(
                    new IndicatorSeed("白细胞计数 (WBC)", "6.8", "×10⁹/L", "3.5–9.5", "NORMAL"),
                    new IndicatorSeed("中性粒细胞比例", "61.5", "%", "40–75", "NORMAL"),
                    new IndicatorSeed("血红蛋白 (HGB)", "142", "g/L", "130–175", "NORMAL"),
                    new IndicatorSeed("血小板计数 (PLT)", "210", "×10⁹/L", "125–350", "NORMAL"),
                    new IndicatorSeed("C反应蛋白 (CRP)", "3.1", "mg/L", "0–10", "NORMAL")));
            insertReview(id, 22, staffName(22), "通过", "", "PENDING_REVIEW", "PUBLISHED", today.minusDays(14).atTime(15, 0));
        }
        var day7 = ensureVisit(1, 21, today.minusDays(7));
        if (day7 != null) {
            long cbc = insertReport(day7, "CBC", "血常规检查", today.minusDays(7), "PUBLISHED",
                    "血常规检验结果", "白细胞计数及 C 反应蛋白升高，建议复查。", "检验科", day7.doctorId(),
                    today.minusDays(7).atTime(9, 40), today.minusDays(7).atTime(15, 10));
            insertIndicators(cbc, List.of(
                    new IndicatorSeed("白细胞计数 (WBC)", "9.6", "×10⁹/L", "3.5–9.5", "HIGH"),
                    new IndicatorSeed("中性粒细胞比例", "74.0", "%", "40–75", "NORMAL"),
                    new IndicatorSeed("血红蛋白 (HGB)", "138", "g/L", "130–175", "NORMAL"),
                    new IndicatorSeed("血小板计数 (PLT)", "205", "×10⁹/L", "125–350", "NORMAL"),
                    new IndicatorSeed("C反应蛋白 (CRP)", "16.8", "mg/L", "0–10", "HIGH")));
            insertReview(cbc, 22, staffName(22), "通过", "复查结果与临床相符。", "PENDING_REVIEW", "PUBLISHED",
                    today.minusDays(7).atTime(15, 10));
            long cxr = insertReport(day7, "CXR", "胸部 X 线检查", today.minusDays(7), "RETURNED",
                    "胸部正位片", "双肺纹理增粗，请结合临床。", "影像科", day7.doctorId(),
                    today.minusDays(7).atTime(10, 5), null);
            insertIndicators(cxr, List.of(
                    new IndicatorSeed("肺野", "双肺纹理增粗", "—", "双肺纹理清晰", "HIGH"),
                    new IndicatorSeed("心影", "大小形态正常", "—", "大小形态正常", "NORMAL")));
            insertReview(cxr, 22, staffName(22), "退回", "影像体位欠佳，请重新拍摄后提交。", "PENDING_REVIEW",
                    "RETURNED", today.minusDays(7).atTime(10, 40));
        }
    }

    // ----- 内部查询与映射 -----

    private PatientReport toPatient(ReportRow r) {
        if ("PUBLISHED".equals(r.status())) {
            List<Indicator> items = indicators(r.id());
            int abnormal = (int) items.stream().filter(i -> !"NORMAL".equals(i.flag())).count();
            return new PatientReport(r.id(), r.examCode(), r.examName(), "PUBLISHED", "已发布",
                    r.reportDate(), r.visitDate(), r.department(), r.doctor(), r.publishedAt(),
                    abnormal, items, r.source(), r.summary(), r.conclusion());
        }
        return new PatientReport(r.id(), r.examCode(), r.examName(), "PROCESSING", "报告出具中",
                null, r.visitDate(), r.department(), r.doctor(), null, null, null, null, null, null);
    }

    private StaffReport toStaff(ReportRow r, int staffId) {
        List<Indicator> items = indicators(r.id());
        List<ReviewLog> logs = reviews(r.id());
        String lastReturn = null;
        for (ReviewLog item : logs) {
            if ("退回".equals(item.conclusion())) lastReturn = item.reason();
        }
        boolean canReview = "PENDING_REVIEW".equals(r.status())
                && (r.submittedBy() == null || r.submittedBy() != staffId);
        return new StaffReport(r.id(), r.visitOrderId(), r.patientId(), patientName(r.patientId()),
                r.examCode(), r.examName(), r.visitDate(), r.department(), r.doctor(), r.status(),
                staffStatusText(r.status()), r.reportDate(), r.summary(), r.conclusion(), r.source(),
                items, logs, r.submittedBy(), r.submittedByName(), r.submittedAt(), r.publishedAt(),
                canReview, "RETURNED".equals(r.status()), lastReturn);
    }

    private static String staffStatusText(String status) {
        return switch (status) {
            case "NOT_ISSUED" -> "未出具";
            case "PENDING_REVIEW" -> "待审核";
            case "RETURNED" -> "已退回";
            case "PUBLISHED" -> "已发布";
            default -> status;
        };
    }

    private static String patientName(int patientId) {
        return switch (patientId) {
            case 1 -> "李明";
            case 2 -> "王悦";
            default -> "患者" + patientId;
        };
    }

    private static Map<String, Indicator> indexIndicators(List<Indicator> items) {
        Map<String, Indicator> map = new LinkedHashMap<>();
        if (items != null) for (Indicator item : items) map.put(item.name(), item);
        return map;
    }

    private ReportRow requirePatientRow(int patientId, long reportId) {
        return query("WHERE r.id = ? AND r.patient_id = ?", reportId, patientId).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "报告不存在"));
    }

    private ReportRow requireStaffRow(int staffId, long reportId) {
        int departmentId = staffDepartment(staffId);
        return query("WHERE r.id = ? AND a.department_id = ?", reportId, departmentId).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "报告不存在"));
    }

    private void requireOtherReviewer(ReportRow row, int staffId) {
        if (row.submittedBy() != null && row.submittedBy() == staffId) {
            throw new ResponseStatusException(FORBIDDEN, "需由同科另一位医护审核");
        }
    }

    private int staffDepartment(int staffId) {
        return db.sql("SELECT department_id FROM doctor WHERE id = ?").param(staffId)
                .query(Integer.class).optional()
                .orElseThrow(() -> new ResponseStatusException(FORBIDDEN, "当前身份无报告审核权限"));
    }

    private String staffName(int staffId) {
        return db.sql("SELECT name FROM doctor WHERE id = ?").param(staffId).query(String.class)
                .optional().orElse("医护");
    }

    private List<ReportRow> query(String where, Object... params) {
        return db.sql(REPORT_SELECT + where).params(params)
                .query((rs, rowNum) -> mapRow(rs)).list();
    }

    private ReportRow mapRow(ResultSet rs) throws SQLException {
        return new ReportRow(rs.getLong("id"), rs.getLong("visit_order_id"), rs.getInt("patient_id"),
                rs.getString("exam_code"), rs.getString("exam_name"),
                rs.getObject("report_date", LocalDate.class), rs.getObject("visit_date", LocalDate.class),
                rs.getString("status"), rs.getString("summary"), rs.getString("conclusion"),
                rs.getString("source"), rs.getObject("submitted_by", Integer.class),
                rs.getString("submitted_by_name"), rs.getObject("submitted_at", LocalDateTime.class),
                rs.getObject("published_at", LocalDateTime.class), rs.getString("department"),
                rs.getString("doctor"));
    }

    private List<Indicator> indicators(long reportId) {
        return db.sql("""
                SELECT id, indicator_name, indicator_value, unit, reference_range, abnormal_flag
                FROM report_indicator WHERE report_id = ? ORDER BY sort_order, id
                """).param(reportId).query((rs, row) -> new Indicator(rs.getLong("id"),
                rs.getString("indicator_name"), rs.getString("indicator_value"), rs.getString("unit"),
                rs.getString("reference_range"), rs.getString("abnormal_flag"))).list();
    }

    private List<ReviewLog> reviews(long reportId) {
        return db.sql("""
                SELECT id, reviewer_id, reviewer_name, reviewed_at, conclusion, reason
                FROM report_review_log WHERE report_id = ? ORDER BY reviewed_at, id
                """).param(reportId).query((rs, row) -> new ReviewLog(rs.getLong("id"),
                rs.getInt("reviewer_id"), rs.getString("reviewer_name"),
                rs.getObject("reviewed_at", LocalDateTime.class), rs.getString("conclusion"),
                rs.getString("reason"))).list();
    }

    private void insertReview(long reportId, int reviewerId, String reviewerName, String conclusion,
                              String reason, String before, String after, LocalDateTime at) {
        db.sql("""
                INSERT INTO report_review_log(report_id, reviewer_id, reviewer_name, conclusion, reason,
                                              before_status, after_status, reviewed_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """).params(reportId, reviewerId, reviewerName, conclusion, reason == null ? "" : reason,
                before, after, at).update();
    }

    private VisitRow todayVisit(int patientId, LocalDate today) {
        return db.sql("""
                SELECT vo.id AS visit_order_id, vo.appointment_id, a.doctor_id, a.patient_id,
                       p.name AS department, d.name AS doctor, a.visit_date
                FROM visit_order vo
                JOIN appointment a ON a.id = vo.appointment_id
                JOIN department p ON p.id = a.department_id
                JOIN doctor d ON d.id = a.doctor_id
                WHERE a.patient_id = ? AND vo.status <> 'CANCELLED' AND a.visit_date = ?
                  AND a.cancelled_at IS NULL
                ORDER BY vo.id DESC
                """).params(patientId, today).query((rs, row) -> new VisitRow(rs.getLong("visit_order_id"),
                rs.getLong("appointment_id"), rs.getInt("doctor_id"), rs.getInt("patient_id"),
                rs.getString("department"), rs.getString("doctor"),
                rs.getObject("visit_date", LocalDate.class))).list().stream().findFirst().orElse(null);
    }

    private VisitRow ensureVisit(int patientId, int preferredDoctorId, LocalDate date) {
        Integer departmentId = db.sql("SELECT department_id FROM doctor WHERE id = ?")
                .param(preferredDoctorId).query(Integer.class).optional().orElse(null);
        if (departmentId == null) return null;
        Long appointmentId = db.sql("""
                SELECT id FROM appointment
                WHERE patient_id = ? AND department_id = ? AND visit_date = ? AND cancelled_at IS NULL
                ORDER BY id
                """).params(patientId, departmentId, date).query(Long.class).list().stream()
                .findFirst().orElse(null);
        if (appointmentId == null) {
            db.sql("""
                    INSERT INTO appointment(patient_id, department_id, doctor_id, visit_date, period)
                    VALUES (?, ?, ?, ?, 'AM')
                    """).params(patientId, departmentId, preferredDoctorId, date).update();
            appointmentId = db.sql("""
                    SELECT id FROM appointment
                    WHERE patient_id = ? AND department_id = ? AND visit_date = ? AND cancelled_at IS NULL
                    ORDER BY id
                    """).params(patientId, departmentId, date).query(Long.class).list().stream()
                    .findFirst().orElse(null);
        }
        if (appointmentId == null) return null;
        Long visitOrderId = db.sql("SELECT id FROM visit_order WHERE appointment_id = ?")
                .param(appointmentId).query(Long.class).optional().orElse(null);
        if (visitOrderId == null) {
            db.sql("INSERT INTO visit_order(appointment_id, status) VALUES (?, 'BOOKED')")
                    .param(appointmentId).update();
            visitOrderId = db.sql("SELECT id FROM visit_order WHERE appointment_id = ?")
                    .param(appointmentId).query(Long.class).optional().orElse(null);
        }
        if (visitOrderId == null) return null;
        long finalVisitOrderId = visitOrderId;
        return db.sql("""
                SELECT a.id, a.doctor_id, a.patient_id, a.visit_date, p.name AS department, d.name AS doctor
                FROM appointment a
                JOIN department p ON p.id = a.department_id
                JOIN doctor d ON d.id = a.doctor_id
                WHERE a.id = ?
                """).param(appointmentId).query((rs, row) -> new AppointmentRow(rs.getLong("id"),
                rs.getInt("doctor_id"), rs.getInt("patient_id"),
                rs.getObject("visit_date", LocalDate.class), rs.getString("department"),
                rs.getString("doctor"))).optional()
                .map(a -> new VisitRow(finalVisitOrderId, a.id(), a.doctorId(), a.patientId(),
                        a.department(), a.doctor(), a.visitDate()))
                .orElse(null);
    }

    private long insertReport(VisitRow visit, String examCode, String examName, LocalDate reportDate,
                              String status, String summary, String conclusion, String source,
                              Integer submittedBy, LocalDateTime submittedAt, LocalDateTime publishedAt) {
        LocalDateTime now = LocalDateTime.now(clock);
        db.sql("""
                INSERT INTO exam_report(visit_order_id, patient_id, exam_code, exam_name, report_date, status,
                                        summary, conclusion, source, submitted_by, submitted_at, published_at,
                                        created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """).params(visit.visitOrderId(), visit.patientId(), examCode, examName, reportDate, status,
                summary, conclusion, source, submittedBy, submittedAt, publishedAt, now, now).update();
        return db.sql("SELECT id FROM exam_report WHERE visit_order_id = ? AND exam_code = ?")
                .params(visit.visitOrderId(), examCode).query(Long.class).single();
    }

    private void insertIndicators(long reportId, List<IndicatorSeed> items) {
        int order = 0;
        for (IndicatorSeed item : items) {
            db.sql("""
                    INSERT INTO report_indicator(report_id, indicator_name, indicator_value, unit,
                                                 reference_range, abnormal_flag, sort_order)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    """).params(reportId, item.name(), item.value(), item.unit(), item.referenceRange(),
                    item.flag(), order++).update();
        }
    }

    private ResponseStatusException bad(String message) {
        return new ResponseStatusException(BAD_REQUEST, message);
    }
}
