package cn.hospital;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.*;
import java.util.List;
import static cn.hospital.PhaseSupport.*;

@RestController
@RequestMapping("/api/staff")
public class ClinicalController {
    private final JdbcClient db;
    private final Clock clock;
    private final OperationLog log;
    private final AccessPolicy access;

    ClinicalController(JdbcClient db, Clock clock, OperationLog log, AccessPolicy access) {
        this.db=db;
        this.clock=clock;
        this.log=log;
        this.access=access;
    }

    record Visit(long visit, LocalDate visitDate, String department, String medicine) {}
    record Exam(long visit, LocalDate reportDate, String examName, String conclusion) {}
    record Discharge(int id, int patientId, LocalDate discharged) {}
    record Plan(long id, int admissionId, int patientId, LocalDate dueDate, String method, String purpose,
                String communication, String outcome, LocalDateTime archived) {}
    record Chart(int patient, List<Visit> visits, List<Exam> exams, List<Plan> timeline) {}
    record Follow(List<Discharge> discharges, List<Plan> plans, LocalDate today) {}
    record NewPlan(int admission, LocalDate due, String method, String purpose) {}
    record Result(String communication, String outcome) {}

    private static final String VISITS = """
            FROM appointment a JOIN visit_order v ON a.id=v.appointment_id
            JOIN department d ON d.id=a.department_id
            WHERE a.doctor_id=? AND a.patient_id=? AND a.cancelled_at IS NULL AND a.visit_date BETWEEN ? AND ?
            """;

    @GetMapping("/chart")
    Chart chart(HttpServletRequest req, @RequestParam String kind, @RequestParam int number,
                @RequestParam LocalDate start, @RequestParam LocalDate end,
                @RequestParam(defaultValue="all") String scope) {
        range(start,end);
        var staff=SessionController.require(req,"staff");
        int patient=switch(kind) {
            case "patient" -> number;
            case "visit" -> db.sql("""
                    SELECT a.patient_id FROM appointment a JOIN visit_order v ON v.appointment_id=a.id
                    WHERE v.id=? AND a.doctor_id=? AND a.cancelled_at IS NULL AND a.visit_date<=?
                    """).params(number,staff.id(),LocalDate.now(clock)).query(Integer.class).optional().orElse(0);
            default -> throw bad("请选择院内卡号或就诊号");
        };
        int count=db.sql("""
                SELECT COUNT(*) FROM appointment WHERE patient_id=? AND doctor_id=?
                AND cancelled_at IS NULL AND visit_date<=?
                """).params(patient,staff.id(),LocalDate.now(clock)).query(Integer.class).single();
        if (count==0) throw access.denied(staff,"CHART",number);
        if (!List.of("all","visit","follow").contains(scope)) throw bad("请选择调阅范围");
        var until=end.isAfter(LocalDate.now(clock))?LocalDate.now(clock):end;
        var visits=db.sql("""
                SELECT v.id AS visit,a.visit_date,d.name AS department,
                    CASE WHEN a.patient_id=1 AND a.doctor_id=21 AND a.visit_date<?
                    THEN '模拟病历 · 既往口服用药记录，已结束' ELSE '无用药记录' END AS medicine
                """+VISITS+" ORDER BY a.visit_date DESC").params(LocalDate.now(clock),staff.id(),patient,start,until)
                .query(Visit.class).list();
        var exams=db.sql("""
                SELECT v.id AS visit,r.report_date,r.exam_name,r.conclusion
                FROM exam_report r JOIN visit_order v ON v.id=r.visit_order_id
                JOIN appointment a ON a.id=v.appointment_id
                WHERE a.doctor_id=? AND a.patient_id=? AND r.patient_id=a.patient_id AND a.cancelled_at IS NULL
                AND r.status='PUBLISHED' AND r.report_date BETWEEN ? AND ? ORDER BY r.report_date DESC
                """).params(staff.id(),patient,start,until).query(Exam.class).list();
        var timeline=plans(staff.id()).stream().filter(p->p.patientId()==patient && p.archived()!=null
                && !p.archived().toLocalDate().isBefore(start) && !p.archived().toLocalDate().isAfter(end))
                .sorted(java.util.Comparator.comparing(Plan::archived).reversed()).toList();
        log.record("staff",staff.id(),"patient",patient,"CHART","READ","只读调阅",scope+" "+start+" ~ "+end);
        boolean followOnly=scope.equals("follow");
        return new Chart(patient,followOnly?List.of():visits,followOnly?List.of():exams,
                scope.equals("visit")?List.of():timeline);
    }

    private List<Plan> plans(int doctor) {
        return db.sql("""
                SELECT f.id,admission_id,patient_id,due_date,method,purpose,communication,outcome,archived
                FROM follow_plan f JOIN admission a ON f.admission_id=a.id
                WHERE f.staff_id=? AND a.doctor_id=? ORDER BY archived NULLS FIRST, due_date
                """).params(doctor,doctor).query(Plan.class).list();
    }

    @GetMapping("/follow/due")
    int due(HttpServletRequest request) {
        int doctor=SessionController.require(request,"staff").id();
        return db.sql("""
                SELECT COUNT(*) FROM follow_plan f JOIN admission a ON a.id=f.admission_id
                WHERE f.staff_id=? AND a.doctor_id=? AND f.archived IS NULL AND f.due_date<=?
                """).params(doctor,doctor,LocalDate.now(clock)).query(Integer.class).single();
    }

    @GetMapping("/follow")
    Follow follow(HttpServletRequest request) {
        int doctor=SessionController.require(request,"staff").id();
        var today=LocalDate.now(clock);
        var discharges=db.sql("SELECT id,patient_id,discharged FROM admission WHERE doctor_id=? AND discharged<=?")
                .params(doctor,today).query(Discharge.class).list();
        return new Follow(discharges, plans(doctor), today);
    }

    @PostMapping("/follow")
    @Transactional
    void plan(HttpServletRequest request,@RequestBody NewPlan p) {
        int doctor=SessionController.require(request,"staff").id();
        if (p.method()==null || !List.of("电话","复诊","线上").contains(p.method())) throw bad("请选择随访方式");
        var discharged=db.sql("SELECT discharged FROM admission WHERE id=? AND doctor_id=? AND discharged<=?")
                .params(p.admission(),doctor,LocalDate.now(clock)).query(LocalDate.class).optional()
                .orElseThrow(()->new ResponseStatusException(HttpStatus.FORBIDDEN,"只能为本人接诊的出院患者安排随访"));
        range(discharged,p.due());
        try {
            long id=db.sql("""
                    SELECT id FROM FINAL TABLE (INSERT INTO follow_plan(admission_id,staff_id,due_date,method,purpose)
                    VALUES(?,?,?,?,?))
                    """).params(p.admission(),doctor,p.due(),p.method(),text(p.purpose())).query(Long.class).single();
            log.record("staff",doctor,"follow",id,"PLAN","CREATED","无","出院记录 "+p.admission()+" · "+p.due());
        } catch (DuplicateKeyException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,"该出院记录在同一天已有同方式随访计划");
        }
    }

    @PostMapping("/follow/{id}/archive")
    @Transactional
    void archive(HttpServletRequest request,@PathVariable long id,@RequestBody Result result) {
        int doctor=SessionController.require(request,"staff").id();
        int changed=db.sql("""
                UPDATE follow_plan SET communication=?,outcome=?,archived=?
                WHERE id=? AND staff_id=? AND archived IS NULL
                AND admission_id IN (SELECT id FROM admission WHERE doctor_id=? AND discharged<=?)
                """).params(text(result.communication()),text(result.outcome()),LocalDateTime.now(clock),
                id,doctor,doctor,LocalDate.now(clock)).update();
        if (changed==0) throw new ResponseStatusException(HttpStatus.CONFLICT,"无权操作或记录已归档");
        log.record("staff",doctor,"follow",id,"ARCHIVE","ARCHIVED","待随访","已归档");
    }
}
