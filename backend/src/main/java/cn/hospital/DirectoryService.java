package cn.hospital;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

import static org.springframework.http.HttpStatus.*;

/** 管理员维护科室与医生资料，保存前后值写入 operation_log。 */
@Service
public class DirectoryService {
    public record DepartmentView(int id, String name, String location, int doctorCount) {}
    public record DoctorView(int id, int departmentId, String departmentName, String name, String title,
                             String specialty, int scheduleCount, int appointmentCount) {}
    public record DepartmentInput(String name, String location) {}
    public record DoctorInput(Integer departmentId, String name, String title, String specialty) {}

    private final JdbcClient db;
    private final OperationLog log;

    public DirectoryService(JdbcClient db, OperationLog log) {
        this.db = db;
        this.log = log;
    }

    public List<DepartmentView> departments() {
        return db.sql("""
                SELECT p.id, p.name, p.location,
                       (SELECT COUNT(*) FROM doctor d WHERE d.department_id = p.id) AS doctor_count
                FROM department p ORDER BY p.id
                """).query((rs, row) -> new DepartmentView(rs.getInt("id"), rs.getString("name"),
                rs.getString("location"), rs.getInt("doctor_count"))).list();
    }

    public List<DoctorView> doctors() {
        return db.sql("""
                SELECT d.id, d.department_id, p.name AS department_name, d.name, d.title, d.specialty,
                       (SELECT COUNT(*) FROM schedule s WHERE s.doctor_id = d.id) AS schedule_count,
                       (SELECT COUNT(*) FROM appointment a WHERE a.doctor_id = d.id) AS appointment_count
                FROM doctor d JOIN department p ON p.id = d.department_id ORDER BY d.department_id, d.id
                """).query((rs, row) -> new DoctorView(rs.getInt("id"), rs.getInt("department_id"),
                rs.getString("department_name"), rs.getString("name"), rs.getString("title"),
                rs.getString("specialty"), rs.getInt("schedule_count"), rs.getInt("appointment_count"))).list();
    }

    @Transactional
    public DepartmentView createDepartment(int adminId, DepartmentInput input) {
        validateDepartment(input, null);
        int id = db.sql("SELECT COALESCE(MAX(id), 0) + 1 FROM department").query(Integer.class).single();
        db.sql("INSERT INTO department(id, name, location) VALUES (?, ?, ?)")
                .params(id, input.name().trim(), input.location().trim()).update();
        DepartmentView created = department(id);
        log.record("admin", adminId, "department", id, "CREATE", "CREATED", "无", describe(created));
        return created;
    }

    @Transactional
    public DepartmentView updateDepartment(int adminId, int id, DepartmentInput input) {
        DepartmentView current = department(id);
        validateDepartment(input, id);
        if (current.name().equals(input.name().trim()) && current.location().equals(input.location().trim())) {
            return current;
        }
        db.sql("UPDATE department SET name = ?, location = ? WHERE id = ?")
                .params(input.name().trim(), input.location().trim(), id).update();
        DepartmentView updated = department(id);
        log.record("admin", adminId, "department", id, "UPDATE", "UPDATED", describe(current), describe(updated));
        return updated;
    }

    @Transactional
    public void deleteDepartment(int adminId, int id) {
        DepartmentView current = department(id);
        if (current.doctorCount() > 0) {
            throw new ResponseStatusException(CONFLICT,
                    "该科室下仍有 " + current.doctorCount() + " 名医生，请先调整医生所属科室");
        }
        int appointments = db.sql("SELECT COUNT(*) FROM appointment WHERE department_id = ?")
                .param(id).query(Integer.class).single();
        if (appointments > 0) {
            throw new ResponseStatusException(CONFLICT,
                    "该科室已有 " + appointments + " 条预约记录，不能删除");
        }
        db.sql("DELETE FROM department WHERE id = ?").param(id).update();
        log.record("admin", adminId, "department", id, "DELETE", "DELETED", describe(current), "已删除");
    }

    @Transactional
    public DoctorView createDoctor(int adminId, DoctorInput input) {
        validateDoctor(input);
        int id = db.sql("SELECT COALESCE(MAX(id), 0) + 1 FROM doctor").query(Integer.class).single();
        db.sql("""
                INSERT INTO doctor(id, department_id, name, title, specialty) VALUES (?, ?, ?, ?, ?)
                """).params(id, input.departmentId(), input.name().trim(), input.title().trim(),
                input.specialty().trim()).update();
        DoctorView created = doctor(id);
        log.record("admin", adminId, "doctor", id, "CREATE", "CREATED", "无", describe(created));
        return created;
    }

    @Transactional
    public DoctorView updateDoctor(int adminId, int id, DoctorInput input) {
        DoctorView current = doctor(id);
        validateDoctor(input);
        if (current.departmentId() == input.departmentId() && current.name().equals(input.name().trim())
                && current.title().equals(input.title().trim()) && current.specialty().equals(input.specialty().trim())) {
            return current;
        }
        db.sql("""
                UPDATE doctor SET department_id = ?, name = ?, title = ?, specialty = ? WHERE id = ?
                """).params(input.departmentId(), input.name().trim(), input.title().trim(),
                input.specialty().trim(), id).update();
        DoctorView updated = doctor(id);
        log.record("admin", adminId, "doctor", id, "UPDATE", "UPDATED", describe(current), describe(updated));
        return updated;
    }

    /** 清除某医生当日及未来的待发布班次（DRAFT/OPEN 且无预约占用），使其可被删除。 */
    @Transactional
    public int clearDoctorSchedules(int adminId, int id) {
        DoctorView current = doctor(id);
        int booked = db.sql("""
                SELECT COUNT(*) FROM appointment WHERE doctor_id = ? AND cancelled_at IS NULL
                """).param(id).query(Integer.class).single();
        if (booked > 0) {
            throw new ResponseStatusException(CONFLICT,
                    "该医生有 " + booked + " 笔有效预约，请先处理预约再清除排班");
        }
        int deleted = db.sql("DELETE FROM schedule WHERE doctor_id = ?").param(id).update();
        log.record("admin", adminId, "doctor", id, "CLEAR_SCHEDULES", "DELETED",
                "排班 " + deleted + " 条", "已清除（" + current.name() + "）");
        return deleted;
    }

    @Transactional
    public void deleteDoctor(int adminId, int id) {
        DoctorView current = doctor(id);
        int appointments = db.sql("SELECT COUNT(*) FROM appointment WHERE doctor_id = ?")
                .param(id).query(Integer.class).single();
        if (appointments > 0) {
            throw new ResponseStatusException(CONFLICT, "该医生已有预约记录，不能删除");
        }
        // 排班可在医生管理页用「取消排班」清除；若仍有排班，给出明确指引。
        int schedules = db.sql("SELECT COUNT(*) FROM schedule WHERE doctor_id = ?")
                .param(id).query(Integer.class).single();
        if (schedules > 0) {
            throw new ResponseStatusException(CONFLICT,
                    "该医生还有 " + schedules + " 条排班，请先在医生管理页点「取消排班」清除后再删除");
        }
        db.sql("DELETE FROM doctor WHERE id = ?").param(id).update();
        log.record("admin", adminId, "doctor", id, "DELETE", "DELETED", describe(current), "已删除");
    }

    private DepartmentView department(int id) {
        return departments().stream().filter(d -> d.id() == id).findFirst()
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "科室不存在"));
    }

    private DoctorView doctor(int id) {
        return doctors().stream().filter(d -> d.id() == id).findFirst()
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "医生不存在"));
    }

    private void validateDepartment(DepartmentInput input, Integer selfId) {
        if (input == null) throw bad("科室内容不能为空");
        String name = input.name() == null ? "" : input.name().trim();
        String location = input.location() == null ? "" : input.location().trim();
        if (name.isEmpty()) throw bad("科室名称不能为空");
        if (name.length() > 32) throw bad("科室名称不能超过 32 个字符");
        if (location.isEmpty()) throw bad("门诊位置不能为空");
        if (location.length() > 48) throw bad("门诊位置不能超过 48 个字符");
        if (departments().stream().anyMatch(d -> d.name().equals(name) && (selfId == null || d.id() != selfId))) {
            throw new ResponseStatusException(CONFLICT, "科室名称「" + name + "」已存在");
        }
    }

    private void validateDoctor(DoctorInput input) {
        if (input == null) throw bad("医生内容不能为空");
        if (input.departmentId() == null) throw bad("请选择所属科室");
        boolean departmentExists = db.sql("SELECT COUNT(*) FROM department WHERE id = ?")
                .param(input.departmentId()).query(Integer.class).single() > 0;
        if (!departmentExists) throw bad("所属科室不存在，请重新选择");
        String name = input.name() == null ? "" : input.name().trim();
        String title = input.title() == null ? "" : input.title().trim();
        String specialty = input.specialty() == null ? "" : input.specialty().trim();
        if (name.isEmpty()) throw bad("医生姓名不能为空");
        if (name.length() > 16) throw bad("医生姓名不能超过 16 个字符");
        if (title.isEmpty()) throw bad("职称不能为空");
        if (title.length() > 16) throw bad("职称不能超过 16 个字符");
        if (specialty.isEmpty()) throw bad("擅长方向不能为空");
        if (specialty.length() > 80) throw bad("擅长方向不能超过 80 个字符");
    }

    private String describe(DepartmentView d) {
        return "科室「" + d.name() + "」位置：" + d.location();
    }

    private String describe(DoctorView d) {
        return "医生" + d.id() + "「" + d.name() + "」" + d.title() + "，科室：" + d.departmentName() + "，擅长：" + d.specialty();
    }

    private ResponseStatusException bad(String message) {
        return new ResponseStatusException(BAD_REQUEST, message);
    }
}
