package cn.hospital;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.springframework.http.HttpStatus.*;

/**
 * 第 3 天：上下午模板、放号规则、未来班次、医护发布/加号/停诊与初始演示数据。
 * 患者端查询与预约提交都读取同一张 schedule 表。
 */
@Service
public class ScheduleService {
    public record Rule(int horizonDays, int defaultCapacity, int maxAddPerShift) {}
    public record Template(int id, String name, Period period, String startTime, String endTime,
                           int capacity, boolean enabled) {}
    public record TemplateInput(String name, Period period, String startTime, String endTime,
                                Integer capacity, Boolean enabled) {}
    public record RuleInput(Integer horizonDays, Integer defaultCapacity, Integer maxAddPerShift) {}
    public record Shift(long id, int doctorId, String doctorName, int departmentId, String departmentName,
                        LocalDate date, Period period, int capacity, int booked, int remaining, int added,
                        String status, int maxAdd) {}
    public record GenerateResult(int created, int skipped, int horizonDays) {}

    private record Locked(long id, int doctorId, LocalDate date, Period period, int capacity, int added,
                          String status) {}

    private static final Pattern TIME = Pattern.compile("^([01]\\d|2[0-3]):[0-5]\\d$");

    private final JdbcClient db;
    private final Clock clock;
    private final OperationLog log;

    public ScheduleService(JdbcClient db, Clock clock, OperationLog log) {
        this.db = db;
        this.clock = clock;
        this.log = log;
    }

    // ---------- 规则与模板 ----------

    public Rule rule() {
        return db.sql("SELECT horizon_days, default_capacity, max_add_per_shift FROM schedule_rule WHERE id = 1")
                .query((rs, row) -> new Rule(rs.getInt("horizon_days"), rs.getInt("default_capacity"),
                        rs.getInt("max_add_per_shift")))
                .optional().orElse(new Rule(7, 12, 10));
    }

    public LocalDate firstDay() {
        return LocalDate.now(clock).plusDays(1);
    }

    public LocalDate lastDay() {
        return firstDay().plusDays(rule().horizonDays() - 1L);
    }

    public List<Template> templates() {
        return db.sql("""
                SELECT id, name, period, start_time, end_time, capacity, enabled
                FROM schedule_template ORDER BY CASE WHEN period = 'AM' THEN 0 ELSE 1 END, start_time, id
                """).query((rs, row) -> new Template(rs.getInt("id"), rs.getString("name"),
                Period.valueOf(rs.getString("period")), rs.getString("start_time"), rs.getString("end_time"),
                rs.getInt("capacity"), rs.getBoolean("enabled"))).list();
    }

    private Map<Period, Template> enabledTemplates() {
        var map = new EnumMap<Period, Template>(Period.class);
        for (Template template : templates()) {
            if (template.enabled()) map.putIfAbsent(template.period(), template);
        }
        return map;
    }

    @Transactional
    public Template createTemplate(int adminId, TemplateInput input) {
        validateTemplate(input, null);
        boolean enabled = input.enabled() == null || input.enabled();
        int id = nextTemplateId();
        db.sql("""
                INSERT INTO schedule_template(id, name, period, start_time, end_time, capacity, enabled)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """).params(id, input.name().trim(), input.period().name(), input.startTime(), input.endTime(),
                input.capacity(), enabled).update();
        log.record("admin", adminId, "template", id, "CREATE", "CREATED", "无", describe(input, enabled));
        return template(id);
    }

    @Transactional
    public Template updateTemplate(int adminId, int id, TemplateInput input) {
        Template current = template(id);
        validateTemplate(input, id);
        boolean enabled = input.enabled() == null || input.enabled();
        if (current.name().equals(input.name().trim()) && current.period() == input.period()
                && current.startTime().equals(input.startTime()) && current.endTime().equals(input.endTime())
                && current.capacity() == input.capacity() && current.enabled() == enabled) {
            return current;
        }
        db.sql("""
                UPDATE schedule_template SET name = ?, period = ?, start_time = ?, end_time = ?, capacity = ?, enabled = ?
                WHERE id = ?
                """).params(input.name().trim(), input.period().name(), input.startTime(), input.endTime(),
                input.capacity(), enabled, id).update();
        log.record("admin", adminId, "template", id, "UPDATE", "UPDATED", describe(current), describe(input, enabled));
        return template(id);
    }

    @Transactional
    public void deleteTemplate(int adminId, int id) {
        Template current = template(id);
        db.sql("DELETE FROM schedule_template WHERE id = ?").param(id).update();
        log.record("admin", adminId, "template", id, "DELETE", "DELETED", describe(current), "已删除");
    }

    private Template template(int id) {
        return templates().stream().filter(t -> t.id() == id).findFirst()
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "班次模板不存在"));
    }

    private int nextTemplateId() {
        return db.sql("SELECT COALESCE(MAX(id), 0) + 1 FROM schedule_template").query(Integer.class).single();
    }

    private void validateTemplate(TemplateInput input, Integer selfId) {
        if (input == null) throw bad("模板内容不能为空");
        String name = input.name() == null ? "" : input.name().trim();
        if (name.isEmpty()) throw bad("模板名称不能为空");
        if (name.length() > 32) throw bad("模板名称不能超过 32 个字符");
        if (input.period() == null) throw bad("请选择时段（上午或下午）");
        LocalTime start = parseTime(input.startTime(), "开始时间");
        LocalTime end = parseTime(input.endTime(), "结束时间");
        if (!start.isBefore(end)) throw bad("结束时间必须晚于开始时间");
        if (input.capacity() == null) throw bad("模板号量不能为空");
        if (input.capacity() < 1 || input.capacity() > 200) {
            throw bad("模板号量必须为 1～200 的整数" + (input.capacity() < 0 ? "，不能为负数" : ""));
        }
        boolean enabled = input.enabled() == null || input.enabled();
        if (!enabled) return;
        for (Template other : templates()) {
            if (!other.enabled()) continue;
            if (selfId != null && other.id() == selfId) continue;
            LocalTime otherStart = LocalTime.parse(other.startTime());
            LocalTime otherEnd = LocalTime.parse(other.endTime());
            if (start.isBefore(otherEnd) && otherStart.isBefore(end)) {
                throw bad("时段重叠：本模板 " + periodName(input.period()) + " " + input.startTime() + "-"
                        + input.endTime() + " 与已启用模板「" + other.name() + "」（" + periodName(other.period())
                        + " " + other.startTime() + "-" + other.endTime() + "）重叠");
            }
            if (other.period() == input.period()) {
                throw bad(periodName(input.period()) + "已启用模板「" + other.name()
                        + "」，同一时段仅可启用一个模板");
            }
        }
    }

    private LocalTime parseTime(String value, String field) {
        if (value == null || value.isBlank()) throw bad(field + "不能为空");
        if (!TIME.matcher(value).matches()) throw bad(field + "格式应为 HH:mm，例如 08:00");
        return LocalTime.parse(value);
    }

    @Transactional
    public Rule updateRule(int adminId, RuleInput input) {
        if (input == null) throw bad("放号规则不能为空");
        if (input.horizonDays() == null) throw bad("放号天数不能为空");
        if (input.horizonDays() < 1 || input.horizonDays() > 14) throw bad("放号天数必须为 1～14 的整数");
        if (input.defaultCapacity() == null) throw bad("默认号量不能为空");
        if (input.defaultCapacity() < 1 || input.defaultCapacity() > 200) {
            throw bad("默认号量必须为 1～200 的整数"
                    + (input.defaultCapacity() < 0 ? "，不能为负数" : ""));
        }
        if (input.maxAddPerShift() == null) throw bad("单班次加号上限不能为空");
        if (input.maxAddPerShift() < 0 || input.maxAddPerShift() > 50) throw bad("单班次加号上限必须为 0～50 的整数");
        Rule current = rule();
        Rule next = new Rule(input.horizonDays(), input.defaultCapacity(), input.maxAddPerShift());
        if (!current.equals(next)) {
            db.sql("UPDATE schedule_rule SET horizon_days = ?, default_capacity = ?, max_add_per_shift = ? WHERE id = 1")
                    .params(next.horizonDays(), next.defaultCapacity(), next.maxAddPerShift()).update();
            log.record("admin", adminId, "rule", 1, "UPDATE", "UPDATED", ruleText(current), ruleText(next));
        }
        return next;
    }

    private String ruleText(Rule rule) {
        return "放号" + rule.horizonDays() + "天；默认号量" + rule.defaultCapacity() + "；加号上限" + rule.maxAddPerShift();
    }

    private String describe(Template t) {
        return t.name() + "（" + periodName(t.period()) + " " + t.startTime() + "-" + t.endTime() + "，号量"
                + t.capacity() + (t.enabled() ? "，启用）" : "，停用）");
    }

    private String describe(TemplateInput t, boolean enabled) {
        return t.name().trim() + "（" + periodName(t.period()) + " " + t.startTime() + "-" + t.endTime() + "，号量"
                + t.capacity() + (enabled ? "，启用）" : "，停用）");
    }

    private ResponseStatusException bad(String message) {
        return new ResponseStatusException(BAD_REQUEST, message);
    }

    public static String periodName(Period period) {
        return period == Period.AM ? "上午" : "下午";
    }

    // ---------- 班次生成与初始演示数据 ----------

    /** 空库首次启动：按启用模板生成明天起 horizonDays 天班次，直接发布，保证开箱可预约。 */
    @Transactional
    public void seedIfEmpty() {
        int count = db.sql("SELECT COUNT(*) FROM schedule").query(Integer.class).single();
        if (count > 0) return;
        Map<Period, Template> templates = enabledTemplates();
        Rule rule = rule();
        LocalDate start = firstDay();
        LocalDate end = start.plusDays(rule.horizonDays() - 1L);
        for (int doctorId : doctorIds()) {
            for (LocalDate date = start; !date.isAfter(end); date = date.plusDays(1)) {
                for (Period period : Period.values()) {
                    Template template = templates.get(period);
                    int capacity = template != null ? template.capacity() : rule.defaultCapacity();
                    insertShift(doctorId, date, period, capacity, "OPEN");
                }
            }
        }
    }

    /**
     * 第 4 天签到样例：患者 1（李明）呼吸内科医生 21 当日有效预约。
     * 只在该患者当日没有任何预约记录时写入一次；普通预约仍只开放明天起。
     */
    @Transactional
    public void ensureTodaySample() {
        LocalDate today = LocalDate.now(clock);
        int existing = db.sql("SELECT COUNT(*) FROM appointment WHERE patient_id = 1 AND visit_date = ?")
                .param(today).query(Integer.class).single();
        if (existing > 0) return;
        Integer departmentId = db.sql("SELECT department_id FROM doctor WHERE id = 21")
                .query(Integer.class).optional().orElse(null);
        if (departmentId == null) return;
        int shiftExists = db.sql("SELECT COUNT(*) FROM schedule WHERE doctor_id = 21 AND visit_date = ? AND period = 'AM'")
                .param(today).query(Integer.class).single();
        if (shiftExists == 0) {
            Template template = enabledTemplates().get(Period.AM);
            int capacity = template != null ? template.capacity() : rule().defaultCapacity();
            insertShift(21, today, Period.AM, capacity, "OPEN");
        }
        long id = db.sql("""
                SELECT id FROM FINAL TABLE (
                    INSERT INTO appointment(patient_id, department_id, doctor_id, visit_date, period)
                    VALUES (1, ?, 21, ?, 'AM')
                )
                """).params(departmentId, today).query(Long.class).single();
        db.sql("INSERT INTO visit_order(appointment_id, status) VALUES (?, 'BOOKED')").param(id).update();
        log.record("system", 0, "appointment", id, "SEED", "BOOKED", "无",
                today + " 上午 呼吸内科 医生21（当日签到样例）");
    }

    /** 管理员按当前规则与启用模板生成缺失班次；已存在的班次一律不动，避免重复叠加号量。 */
    @Transactional
    public GenerateResult generateDrafts(int adminId) {
        Rule rule = rule();
        Map<Period, Template> templates = enabledTemplates();
        LocalDate start = firstDay();
        LocalDate end = start.plusDays(rule.horizonDays() - 1L);
        int created = 0, skipped = 0;
        for (int doctorId : doctorIds()) {
            for (LocalDate date = start; !date.isAfter(end); date = date.plusDays(1)) {
                for (Period period : Period.values()) {
                    boolean exists = db.sql("""
                            SELECT COUNT(*) FROM schedule WHERE doctor_id = ? AND visit_date = ? AND period = ?
                            """).params(doctorId, date, period.name()).query(Integer.class).single() > 0;
                    if (exists) {
                        skipped++;
                        continue;
                    }
                    Template template = templates.get(period);
                    int capacity = template != null ? template.capacity() : rule.defaultCapacity();
                    insertShift(doctorId, date, period, capacity, "DRAFT");
                    created++;
                }
            }
        }
        log.record("admin", adminId, "schedule", 0, "GENERATE", created > 0 ? "CREATED" : "SKIPPED",
                "已存在 " + skipped + " 个班次（保持不变）",
                "新建 " + created + " 个待发布班次（" + start + " 至 " + end + "）");
        return new GenerateResult(created, skipped, rule.horizonDays());
    }

    private void insertShift(int doctorId, LocalDate date, Period period, int capacity, String status) {
        db.sql("""
                INSERT INTO schedule(doctor_id, visit_date, period, capacity, added, status)
                VALUES (?, ?, ?, ?, 0, ?)
                """).params(doctorId, date, period.name(), capacity, status).update();
    }

    private List<Integer> doctorIds() {
        return db.sql("SELECT id FROM doctor ORDER BY id").query(Integer.class).list();
    }

    // ---------- 查询 ----------

    public List<Shift> adminShifts() {
        return queryShifts(null);
    }

    public List<Shift> staffShifts(int staffId) {
        return queryShifts(staffId);
    }

    private List<Shift> queryShifts(Integer doctorId) {
        Rule rule = rule();
        LocalDate start = firstDay();
        LocalDate end = start.plusDays(rule.horizonDays() - 1L);
        String sql = """
                SELECT s.id, s.doctor_id, d.name AS doctor_name, d.department_id, p.name AS department_name,
                       s.visit_date, s.period, s.capacity, s.added, s.status, s.updated_at,
                       (SELECT COUNT(*) FROM appointment a
                        WHERE a.doctor_id = s.doctor_id AND a.visit_date = s.visit_date
                          AND a.period = s.period AND a.cancelled_at IS NULL) AS booked
                FROM schedule s
                JOIN doctor d ON d.id = s.doctor_id
                JOIN department p ON p.id = d.department_id
                WHERE s.visit_date BETWEEN ? AND ?
                """ + (doctorId != null ? " AND s.doctor_id = ?" : "") + """
                 ORDER BY s.visit_date, CASE WHEN s.period = 'AM' THEN 0 ELSE 1 END, d.department_id, s.doctor_id
                """;
        var spec = db.sql(sql).params(start, end);
        if (doctorId != null) spec = spec.param(doctorId);
        return spec.query((rs, row) -> {
            int capacity = rs.getInt("capacity");
            int booked = rs.getInt("booked");
            String status = rs.getString("status");
            // 只有已发布班次可继续预约；待发布与已停诊班次的剩余号量对外按 0 计。
            int remaining = "OPEN".equals(status) ? Math.max(0, capacity - booked) : 0;
            return new Shift(rs.getLong("id"), rs.getInt("doctor_id"), rs.getString("doctor_name"),
                    rs.getInt("department_id"), rs.getString("department_name"),
                    rs.getObject("visit_date", LocalDate.class), Period.valueOf(rs.getString("period")),
                    capacity, booked, remaining, rs.getInt("added"),
                    status, rule.maxAddPerShift());
        }).list();
    }

    public Shift shiftById(long id) {
        return adminShifts().stream().filter(s -> s.id() == id).findFirst()
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "班次不存在"));
    }

    // ---------- 管理员调整班次号量 ----------

    @Transactional
    public Shift setCapacity(int adminId, long id, Integer capacity) {
        if (capacity == null) throw bad("班次号量不能为空");
        if (capacity < 1 || capacity > 200) {
            throw bad("班次号量必须为 1～200 的整数" + (capacity < 0 ? "，不能为负数" : ""));
        }
        Locked row = lockShift(id, null);
        if ("SUSPENDED".equals(row.status())) throw new ResponseStatusException(CONFLICT, "已停诊班次不能调整号量");
        int booked = booked(row.doctorId(), row.date(), row.period());
        if (capacity < booked) {
            throw bad("号量不能小于已预约数（当前已预约 " + booked + " 号）");
        }
        if (capacity == row.capacity()) return shiftById(id);
        db.sql("UPDATE schedule SET capacity = ?, updated_at = CURRENT_TIMESTAMP WHERE id = ?")
                .params(capacity, id).update();
        log.record("admin", adminId, "schedule", id, "SET_CAPACITY", row.status(),
                String.valueOf(row.capacity()), String.valueOf(capacity));
        return shiftById(id);
    }

    // ---------- 医护操作 ----------

    @Transactional
    public Shift publishByStaff(int staffId, long id) {
        publish(staffId, "staff", id, staffId);
        return shiftById(id);
    }

    @Transactional
    public Shift publishByAdmin(int adminId, long id) {
        publish(adminId, "admin", id, null);
        return shiftById(id);
    }

    private void publish(int actorId, String role, long id, Integer ownerId) {
        Locked row = lockShift(id, ownerId);
        if (!"DRAFT".equals(row.status())) {
            throw new ResponseStatusException(CONFLICT, "仅待发布班次可以发布，当前班次为" + statusName(row.status()));
        }
        db.sql("UPDATE schedule SET status = 'OPEN', updated_at = CURRENT_TIMESTAMP WHERE id = ?").param(id).update();
        log.record(role, actorId, "schedule", id, "PUBLISH", "OPEN", "DRAFT", "OPEN");
    }

    @Transactional
    public Shift addByStaff(int staffId, long id, Integer requested) {
        int count = requested == null ? 1 : requested;
        if (count < 1 || count > 20) throw bad("加号数量必须为 1～20 的整数");
        Rule rule = rule();
        Locked row = lockShift(id, staffId);
        if ("DRAFT".equals(row.status())) throw new ResponseStatusException(CONFLICT, "请先发布班次再加号");
        if (!"OPEN".equals(row.status())) throw new ResponseStatusException(CONFLICT, "已停诊班次不能加号");
        if (row.added() + count > rule.maxAddPerShift()) {
            throw new ResponseStatusException(CONFLICT,
                    "加号已达上限（每班次最多加 " + rule.maxAddPerShift() + " 号，已加 " + row.added() + " 号）");
        }
        int after = row.capacity() + count;
        if (after > 200) throw bad("班次总号量不能超过 200");
        db.sql("""
                UPDATE schedule SET capacity = ?, added = ?, updated_at = CURRENT_TIMESTAMP WHERE id = ?
                """).params(after, row.added() + count, id).update();
        log.record("staff", staffId, "schedule", id, "ADD", "OPEN",
                String.valueOf(row.capacity()), String.valueOf(after));
        return shiftById(id);
    }

    @Transactional
    public Shift suspend(int staffId, long id) {
        Locked row = lockShift(id, staffId);
        if ("DRAFT".equals(row.status())) throw new ResponseStatusException(CONFLICT, "待发布班次尚未开放，无需停诊");
        if (!"OPEN".equals(row.status())) throw new ResponseStatusException(CONFLICT, "班次已停诊，无需重复操作");
        int affected = booked(row.doctorId(), row.date(), row.period());
        db.sql("UPDATE schedule SET status = 'SUSPENDED', updated_at = CURRENT_TIMESTAMP WHERE id = ?")
                .param(id).update();
        log.record("staff", staffId, "schedule", id, "SUSPEND", "SUSPENDED", "OPEN",
                "SUSPENDED；受影响有效预约 " + affected + " 笔");
        return shiftById(id);
    }

    private Locked lockShift(long id, Integer ownerDoctorId) {
        Locked row = db.sql("""
                SELECT id, doctor_id, visit_date, period, capacity, added, status
                FROM schedule WHERE id = ? FOR UPDATE
                """).param(id).query((rs, n) -> new Locked(rs.getLong("id"), rs.getInt("doctor_id"),
                rs.getObject("visit_date", LocalDate.class), Period.valueOf(rs.getString("period")),
                rs.getInt("capacity"), rs.getInt("added"), rs.getString("status")))
                .optional().orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "班次不存在"));
        if (ownerDoctorId != null && row.doctorId() != ownerDoctorId) {
            throw new ResponseStatusException(NOT_FOUND, "班次不存在");
        }
        return row;
    }

    private int booked(int doctorId, LocalDate date, Period period) {
        return db.sql("""
                SELECT COUNT(*) FROM appointment
                WHERE doctor_id = ? AND visit_date = ? AND period = ? AND cancelled_at IS NULL
                """).params(doctorId, date, period.name()).query(Integer.class).single();
    }

    public static String statusName(String status) {
        return switch (status) {
            case "DRAFT" -> "待发布";
            case "OPEN" -> "已发布";
            case "SUSPENDED" -> "已停诊";
            default -> status;
        };
    }
}
