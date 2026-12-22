package cn.hospital;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.*;
import java.time.temporal.TemporalAdjusters;
import java.util.*;
import java.util.stream.Collectors;

import static cn.hospital.PhaseSupport.*;

@RestController
@RequestMapping("/api/admin")
public class GovernanceController {
    private final JdbcClient db;
    private final Clock clock;
    private final SessionController sessions;
    private final AccessPolicy access;
    private final OperationLog log;

    GovernanceController(JdbcClient db, Clock clock, SessionController sessions, AccessPolicy access, OperationLog log) {
        this.db=db;
        this.clock=clock;
        this.sessions=sessions;
        this.access=access;
        this.log=log;
    }

    @GetMapping("/policy")
    List<AccessPolicy.Policy> matrix() {
        return sessions.accounts().stream().map(access::get).toList();
    }

    record Change(String key,String role,String scope,List<String> menus) {}

    @PutMapping("/policy")
    @Transactional
    AccessPolicy.Policy save(HttpServletRequest request,@RequestBody Change change) {
        var admin=SessionController.require(request,"admin");
        var account=sessions.accounts().stream().filter(a->a.key().equals(change.key())).findFirst()
                .orElseThrow(()->bad("请选择已有账号"));
        var before=access.get(account);
        // 固定三类业务角色，只允许在岗位上限内分配菜单，不创建授权链。
        if (!account.role().equals(change.role()) || change.scope()==null || !before.scopes().contains(change.scope())
                || change.menus()==null || change.menus().stream().anyMatch(m->m==null || !before.allowed().contains(m))
                || change.menus().size()!=new HashSet<>(change.menus()).size()
                || (account.role().equals("admin") && !change.menus().contains("policy")))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,"禁止跨岗位授权、重复授权或取消唯一管理员的授权入口");
        db.sql("MERGE INTO account_policy KEY(account_key) VALUES(?,?,?)")
                .params(account.key(),change.scope(),String.join(",",change.menus())).update();
        var after=access.get(account);
        log.record("admin",admin.id(),"account",account.id(),"POLICY","SAVED",
                before.key()+" "+before.scope()+" "+before.menus(),after.key()+" "+after.scope()+" "+after.menus());
        return after;
    }

    record Point(LocalDate period, Long bookings, Long cancelled, Long published, Long viewed) {}
    record Metrics(LocalDateTime generated, List<Point> points) {}
    record Counts(LocalDate day, long total, long subset) {}

    @GetMapping("/metrics")
    Metrics metrics(HttpServletRequest req, @RequestParam LocalDate start, @RequestParam LocalDate end,
                    @RequestParam String unit,@RequestParam(defaultValue="0") int department) {
        range(start,end);
        if (!Set.of("day","week","month").contains(unit) || end.isAfter(start.plusYears(5))) throw bad("请选择五年内的日、周、月统计");
        if (department!=0 && db.sql("SELECT COUNT(*) FROM department WHERE id=?").param(department)
                .query(Integer.class).single()==0) throw bad("科室不存在");
        var appointments=db.sql("""
                SELECT visit_date AS day_date, COUNT(*) AS total, COUNT(cancelled_at) AS subset_count
                FROM appointment WHERE visit_date BETWEEN ? AND ? AND (?=0 OR department_id=?)
                GROUP BY visit_date
                """).params(start,end,department,department)
                .query((rs,i)->new Counts(rs.getObject(1,LocalDate.class),rs.getLong(2),rs.getLong(3))).list();
        var reports=db.sql("""
                SELECT r.report_date,COUNT(*),COUNT(reads.object_id)
                FROM exam_report r JOIN visit_order v ON v.id=r.visit_order_id
                JOIN appointment a ON a.id=v.appointment_id
                LEFT JOIN (SELECT DISTINCT object_id FROM operation_log
                    WHERE object_type='exam_report' AND action='VIEW' AND actor_role='patient') reads ON reads.object_id=r.id
                WHERE r.status='PUBLISHED' AND r.report_date BETWEEN ? AND ? AND (?=0 OR a.department_id=?)
                GROUP BY r.report_date
                """).params(start,end,department,department)
                .query((rs,i)->new Counts(rs.getObject(1,LocalDate.class),rs.getLong(2),rs.getLong(3))).list();
        var periods=new TreeMap<LocalDate,Long[]>();
        start.datesUntil(end.plusDays(1)).forEach(date->periods.put(period(date,unit),new Long[4]));
        for (var c:appointments) add(periods.get(period(c.day(),unit)),0,c);
        for (var c:reports) add(periods.get(period(c.day(),unit)),2,c);
        var points=new ArrayList<Point>();
        periods.forEach((key,n)->points.add(new Point(key,n[0],n[1],n[2],n[3])));
        log.record("admin",SessionController.require(req,"admin").id(),"metrics",department,"METRICS","READ",
                unit,start+" ~ "+end);
        return new Metrics(LocalDateTime.now(clock),points);
    }

    private LocalDate period(LocalDate day,String unit) {
        return switch(unit) {
            case "week" -> day.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
            case "month" -> day.withDayOfMonth(1);
            default -> day;
        };
    }

    private void add(Long[] values,int offset,Counts counts) {
        values[offset]=Objects.requireNonNullElse(values[offset],0L)+counts.total();
        values[offset+1]=Objects.requireNonNullElse(values[offset+1],0L)+counts.subset();
    }

    record Audit(long id, String actorRole, int actorId, Integer subjectId, String objectType, long objectId,
                 String action, String result, LocalDateTime operatedAt, String beforeValue, String afterValue) {}
    record Filter(LocalDate start,LocalDate end,String actor,String action,String target,Long until) {}
    record Search(long until,List<Audit> rows) {}

    @GetMapping("/audit")
    Search audit(HttpServletRequest req,@ModelAttribute Filter filter) {
        range(filter.start(),filter.end());
        var admin=SessionController.require(req,"admin");
        boolean personal="personal".equals(req.getAttribute("dataScope"));
        long until=filter.until()==null?db.sql("SELECT COALESCE(MAX(id),0) FROM operation_log").query(Long.class).single():filter.until();
        var rows=db.sql("""
                SELECT id,actor_role,actor_id,subject_id,object_type,object_id,action,result,
                       operated_at,before_value,after_value FROM operation_log
                WHERE operated_at>=? AND operated_at<? AND id<=?
                AND (?=FALSE OR (actor_role='admin' AND actor_id=?))
                AND LOWER(CONCAT(actor_role,actor_id)) LIKE ?
                AND LOWER(action) LIKE ?
                AND LOWER(CONCAT(object_type,'#',object_id)) LIKE ?
                ORDER BY id DESC
                """).params(filter.start().atStartOfDay(),filter.end().plusDays(1).atStartOfDay(),until,
                personal,admin.id(),like(filter.actor()),like(filter.action()),like(filter.target()))
                .query(Audit.class).list();
        return new Search(until,rows);
    }

    private String like(String part) {
        return "%"+Objects.toString(part,"").trim().toLowerCase(Locale.ROOT)+"%";
    }

    @GetMapping("/audit/export")
    ResponseEntity<String> export(HttpServletRequest req,@ModelAttribute Filter filter) {
        var admin=SessionController.require(req,"admin");
        var snapshot=audit(req,filter);
        String time=LocalDateTime.now(clock).withNano(0).toString();
        var out=new StringBuilder("\uFEFF序号,操作人,被代办人,时间,对象,动作,结果,变更前,变更后,导出人,导出时间\r\n");
        for (var row:snapshot.rows()) {
            out.append(java.util.stream.Stream.of(row.id(),row.actorRole()+row.actorId(),row.subjectId(),row.operatedAt(),
                    row.objectType()+"#"+row.objectId(),row.action(),row.result(),row.beforeValue(),row.afterValue(),
                    admin.key(),time).map(this::csv).collect(Collectors.joining(","))).append("\r\n");
        }
        log.record("admin",admin.id(),"audit",snapshot.until(),"EXPORT","GENERATED",
                filter.start()+" ~ "+filter.end(),snapshot.rows().size()+" 条");
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("text/csv;charset=UTF-8"))
                .header(HttpHeaders.CONTENT_DISPOSITION,"attachment; filename=audit-"+admin.key()+"-"+time.replace(":","")+".csv")
                .body(out.toString());
    }

    private String csv(Object value) {
        var s=Objects.toString(value,"");
        if (s.stripLeading().matches("(?s)^[=+@-].*")) s="'"+s;
        return "\""+s.replace("\"","\"\"")+"\"";
    }
}
