package cn.hospital;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.*;
import java.util.*;

import static cn.hospital.PhaseSupport.*;

@RestController
@RequestMapping("/api")
@Order(100)
public class PatientExtras implements ApplicationRunner {
    private final JdbcClient db;
    private final Clock clock;
    private final OperationLog log;
    private final Inbox inbox;

    PatientExtras(JdbcClient db, Clock clock, OperationLog log, Inbox inbox) {
        this.db = db;
        this.clock = clock;
        this.log = log;
        this.inbox = inbox;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        if (db.sql("SELECT COUNT(*) FROM admission").query(Integer.class).single() > 0) return;
        var today = LocalDate.now(clock);
        db.sql("""
                INSERT INTO admission VALUES
                (6001,1,21,'呼吸内科 · 住院楼 3 层','08 床',?,NULL,150000),
                (6000,1,21,'呼吸内科 · 住院楼 3 层','12 床',?,?,0)
                """).params(today.minusDays(2),today.minusDays(20),today.minusDays(15)).update();
        for (int i=0; i<3; i++) {
            var day = today.minusDays(i);
            db.sql("INSERT INTO daily_charge VALUES (6001,?,'床位费',8000),(6001,?,'护理费',3500)")
                    .params(day,day).update();
        }
    }

    private int patient(HttpServletRequest request) {
        return SessionController.require(request, "patient").id();
    }

    record Admission(int id, String ward, String bed, LocalDate admitted, long balance) {}
    record Charge(LocalDate chargeDay, String item, int cents) {}
    record Deposit(long id, int cents, String method, String status, LocalDateTime placed) {}
    record Ward(Admission stay, List<Charge> charges, List<Deposit> orders) {}

    @GetMapping("/ward")
    Ward ward(HttpServletRequest request, @RequestParam(required=false) Integer number,
              @RequestParam LocalDate start, @RequestParam LocalDate end) {
        range(start,end);
        var stay = db.sql("""
                SELECT id,ward,bed,admitted,opening_cents
                    + COALESCE((SELECT SUM(cents) FROM deposit WHERE admission_id=a.id AND status='PAID'),0)
                    - COALESCE((SELECT SUM(cents) FROM daily_charge WHERE admission_id=a.id),0) AS balance
                FROM admission a WHERE patient_id=? AND discharged IS NULL AND (?=0 OR id=?)
                """).params(patient(request),number==null?0:number,number==null?0:number)
                .query(Admission.class).optional().orElse(null);
        if (stay == null) return new Ward(null,List.of(),List.of());
        return new Ward(stay, db.sql("""
                SELECT charge_day,item,cents FROM daily_charge WHERE admission_id=? AND charge_day BETWEEN ? AND ?
                ORDER BY charge_day DESC,item
                """).params(stay.id(),start,end).query(Charge.class).list(),
                db.sql("SELECT id,cents,method,status,placed FROM deposit WHERE admission_id=? ORDER BY id DESC")
                        .param(stay.id()).query(Deposit.class).list());
    }

    record Pay(int number, String key, int cents, String method, String outcome) {}

    @PostMapping("/ward/deposit")
    @Transactional
    Deposit deposit(HttpServletRequest request, @RequestBody Pay pay) {
        int id = patient(request);
        if (pay.cents()<1 || pay.cents()>10000000 || pay.key()==null || !pay.key().matches("[A-Za-z0-9-]{8,64}")
                || pay.method()==null || !List.of("微信","银行卡").contains(pay.method())
                || pay.outcome()==null || !List.of("SUCCESS","FAIL","TIMEOUT").contains(pay.outcome())) throw bad("请检查金额、方式和单号");
        db.sql("SELECT id FROM admission WHERE id=? AND patient_id=? AND discharged IS NULL FOR UPDATE")
                .params(pay.number(),id).query(Integer.class).optional().orElseThrow(() -> bad("无本人在院记录"));
        var old = find(pay);
        if (old.isPresent()) {
            if (old.get().cents()!=pay.cents() || !old.get().method().equals(pay.method())) throw bad("该单号已使用");
            return old.get();
        }
        db.sql("INSERT INTO deposit(admission_id,request_key,cents,method,status,placed) VALUES(?,?,?,?,'PAYING',?)")
                .params(pay.number(),pay.key(),pay.cents(),pay.method(),LocalDateTime.now(clock)).update();
        long order = find(pay).orElseThrow().id();
        log.record("patient", id, "deposit", order, "DEPOSIT", "PAYING", "待支付", pay.cents()+" 分");
        // 模拟支付平台回调。超时不记账，等待后台核对。
        if (!pay.outcome().equals("TIMEOUT")) {
            String status = pay.outcome().equals("SUCCESS") ? "PAID" : "FAILED";
            db.sql("UPDATE deposit SET status=? WHERE id=? AND status='PAYING'").params(status,order).update();
            log.record("patient",id,"deposit",order,"SETTLE",status,"PAYING",status);
            if (status.equals("PAID")) inbox.send(id,"DEPOSIT",order);
        }
        return find(pay).orElseThrow();
    }

    private Optional<Deposit> find(Pay pay) {
        return db.sql("SELECT id,cents,method,status,placed FROM deposit WHERE admission_id=? AND request_key=?")
                .params(pay.number(),pay.key()).query(Deposit.class).optional();
    }

    @Scheduled(fixedDelay=10000,initialDelay=10000)
    @Transactional
    public void closeUnpaid() {
        for (long order : db.sql("SELECT id FROM deposit WHERE status='PAYING' AND placed<=?")
                .param(LocalDateTime.now(clock).minusSeconds(30)).query(Long.class).list()) {
            if (db.sql("UPDATE deposit SET status='TIMEOUT' WHERE id=? AND status='PAYING'").param(order).update()==1)
                log.record("system",0,"deposit",order,"TIMEOUT","TIMEOUT","PAYING","未入账");
        }
    }

    record Message(long id, String topic, long sourceId, String delivery, LocalDateTime sent, boolean isRead) {}
    record Messages(Inbox.Preferences prefs, List<Message> items, long unread) {}

    @GetMapping("/messages")
    Messages messages(HttpServletRequest request) {
        int id=patient(request);
        var items=db.sql("SELECT id,topic,source_id,delivery,sent,is_read FROM inbox WHERE patient_id=? ORDER BY id DESC")
                .param(id).query(Message.class).list();
        return new Messages(inbox.preferences(id),items,items.stream().filter(m->!m.isRead()).count());
    }

    @PutMapping("/messages")
    void subscribe(HttpServletRequest request, @RequestBody Inbox.Preferences p) {
        if (p.topics()==null || p.channel()==null || !List.of("OK","OFF","FAIL","PENDING").contains(p.channel())
                || p.topics().size()>4 || p.topics().stream().anyMatch(t->t==null || !Set.of("SKIP","PAY","REPORT","DEPOSIT").contains(t)))
            throw bad("请检查订阅模板");
        db.sql("MERGE INTO subscription KEY(patient_id) VALUES(?,?,?)")
                .params(patient(request),String.join(",",p.topics()),p.channel()).update();
    }

    @PostMapping("/messages/{id}/read")
    void read(HttpServletRequest request,@PathVariable long id) {
        if (db.sql("UPDATE inbox SET is_read=TRUE WHERE id=? AND patient_id=?").params(id,patient(request)).update()==0)
            throw bad("消息不存在");
    }

    record Grant(int owner, int helper, List<String> permissions, LocalDate expires) {}

    @GetMapping("/family")
    List<Grant> family(HttpServletRequest request) {
        int id=patient(request);
        return db.sql("SELECT * FROM family_grant WHERE owner_id=? OR helper_id=?").params(id,id)
                .query((rs,i)->new Grant(rs.getInt(1),rs.getInt(2),AccessPolicy.split(rs.getString(3)),
                        rs.getObject(4,LocalDate.class))).list();
    }

    @PutMapping("/family")
    @Transactional
    void grant(HttpServletRequest request, @RequestBody Grant grant) {
        int owner=patient(request);
        if (owner!=grant.owner() || grant.helper()!=3-owner || grant.permissions()==null
                || grant.permissions().size()>3 || grant.permissions().stream().anyMatch(p->p==null || !Set.of("book","pay","cancel").contains(p))
                || (!grant.permissions().isEmpty() && !"family".equals(request.getAttribute("dataScope"))))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,"只能确认自己的家属授权");
        var previous=family(request).stream().filter(g->g.owner()==owner).findFirst();
        if (grant.permissions().isEmpty()) {
            db.sql("DELETE FROM family_grant WHERE owner_id=?").param(owner).update();
        } else {
            range(LocalDate.now(clock),grant.expires());
            db.sql("MERGE INTO family_grant KEY(owner_id) VALUES(?,?,?,?)")
                    .params(owner,grant.helper(),String.join(",",grant.permissions()),grant.expires()).update();
        }
        log.record("patient",owner,"family",grant.helper(),"GRANT","SAVED",previous.map(Object::toString).orElse("无"),
                grant.permissions().isEmpty()?"已撤销":grant.toString());
    }
}
