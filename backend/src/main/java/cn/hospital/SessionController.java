package cn.hospital;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.springframework.http.HttpStatus.*;

@RestController
@RequestMapping("/api/session")
public class SessionController {
    public record Account(String key, String role, int id, String name, String department) {}
    record State(List<Account> accounts, Account current, String businessDate, boolean demoDateAdvanced,
                 String realDate, AccessPolicy.Policy policy) {}
    record Login(String key) {}

    private static final String ATTRIBUTE = "demoAccount";
    private final JdbcClient db;
    private final DemoClock clock;

    private final AccessPolicy access;

    SessionController(JdbcClient db, DemoClock clock, AccessPolicy access) {
        this.access = access;
        this.db = db;
        this.clock = clock;
    }

    private State stateOf(Account current) {
        return new State(accounts(), current, LocalDate.now(clock).toString(), clock.offsetDays() != 0,
                clock.realToday().toString(), current == null ? null : access.get(current));
    }

    List<Account> accounts() {
        var accounts = new ArrayList<Account>();
        accounts.add(new Account("patient1", "patient", 1, "李明", null));
        accounts.add(new Account("patient2", "patient", 2, "王悦", null));
        accounts.addAll(db.sql("""
                SELECT d.id, d.name, p.name AS department FROM doctor d
                JOIN department p ON p.id = d.department_id WHERE d.id IN (21, 22) ORDER BY d.id
                """).query((rs, row) -> new Account("staff" + rs.getInt("id"), "staff",
                rs.getInt("id"), rs.getString("name"), rs.getString("department"))).list());
        accounts.add(new Account("admin1", "admin", 1, "周敏", null));
        return accounts;
    }

    @GetMapping
    State state(HttpSession session) {
        return stateOf((Account) session.getAttribute(ATTRIBUTE));
    }

    @PostMapping
    State login(@RequestBody Login login, HttpSession session) {
        var choices = accounts();
        var selected = choices.stream().filter(a -> a.key().equals(login.key())).findFirst()
                .orElseThrow(() -> new ResponseStatusException(BAD_REQUEST, "请选择有效的模拟身份"));
        session.setAttribute(ATTRIBUTE, selected);
        return stateOf(selected);
    }

    @DeleteMapping
    @ResponseStatus(NO_CONTENT)
    void logout(HttpSession session) {
        session.invalidate();
    }

    static Account current(HttpServletRequest request) {
        var session = request.getSession(false);
        return session == null ? null : (Account) session.getAttribute(ATTRIBUTE);
    }

    static int patientId(HttpServletRequest request) {
        int actor = require(request, "patient").id();
        return request.getAttribute("subject") instanceof Integer subject ? subject : actor;
    }

    public static Account require(HttpServletRequest request, String role) {
        var current = current(request);
        // 其他标签页可能已换人，旧页面不能替新身份提交预约。
        String expected = request.getHeader("X-Demo-Account");
        if (current == null || (expected != null && !current.key().equals(expected))) {
            throw new ResponseStatusException(UNAUTHORIZED, "身份已变更，请重新选择");
        }
        if (!role.equals(current.role())) {
            throw new ResponseStatusException(FORBIDDEN, "此身份无权访问该服务");
        }
        return current;
    }
}
