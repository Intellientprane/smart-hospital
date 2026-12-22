package cn.hospital;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.LocalDate;
import java.util.*;

@Component
public class AccessPolicy implements HandlerInterceptor, WebMvcConfigurer {
    private static final Map<String, List<String>> MENUS = Map.of(
            "staff", List.of("staff-schedule","staff-queue","staff-report","chart","follow"),
            "patient", List.of("triage","booking","history","payment","queue","report","ward","messages","family"),
            "admin", List.of("admin-departments","admin-doctors","admin-config","demo-date","policy","metrics","audit"));
    private static final Map<String, List<String>> SCOPES = Map.of(
            "staff", List.of("clinical", "own", "off"),
            "patient", List.of("family", "self", "off"),
            "admin", List.of("hospital", "personal"));
    private static final Map<String,String> ROUTES = Map.ofEntries(
            Map.entry("appointments","booking"), Map.entry("payments","payment"),
            Map.entry("reports","report"), Map.entry("staff/schedules","staff-schedule"),
            Map.entry("staff/queue","staff-queue"), Map.entry("staff/reports","staff-report"),
            Map.entry("admin/departments","admin-departments"), Map.entry("admin/doctors","admin-doctors"),
            Map.entry("admin/templates","admin-config"), Map.entry("admin/rules","admin-config"),
            Map.entry("admin/schedules","admin-config"));
    public record Policy(String key, String role, String scope, List<String> menus,
                         List<String> allowed, List<String> scopes) {}
    private final JdbcClient db;
    private final Clock clock;
    private final OperationLog log;

    public AccessPolicy(JdbcClient db, Clock clock, OperationLog log) {
        this.db = db;
        this.clock = clock;
        this.log = log;
    }

    public Policy get(SessionController.Account account) {
        var defaults = MENUS.get(account.role());
        var scopes = SCOPES.get(account.role());
        return db.sql("SELECT scope, menus FROM account_policy WHERE account_key=?").param(account.key())
                .query((rs,i) -> new Policy(account.key(), account.role(), rs.getString(1),
                        split(rs.getString(2)), defaults, scopes)).optional()
                .orElse(new Policy(account.key(), account.role(), scopes.getFirst(), defaults, defaults, scopes));
    }

    static List<String> split(String csv) {
        return csv.isEmpty() ? List.of() : List.of(csv.split(","));
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).addPathPatterns("/api/**").excludePathPatterns("/api/session", "/api/departments/**");
    }

    @Override
    public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler) {
        String pattern = (String) req.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        if (pattern == null || !pattern.startsWith("/api/")) return true;
        String[] parts = pattern.substring(5).split("/");
        String role = "staff".equals(parts[0]) || "admin".equals(parts[0]) ? parts[0] : "patient";
        var actor = SessionController.current(req);
        if (actor == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录");
        if (!actor.role().equals(role)) throw denied(actor, "ROLE", 0);
        SessionController.require(req, role);
        var policy = get(actor);
        String route = role.equals("patient") ? parts[0] : parts[0]+"/"+parts[1];
        String menu = ROUTES.getOrDefault(route, role.equals("patient") ? parts[0] : parts[1]);
        String grant = null;
        if (route.equals("appointments")) {
            boolean book = parts.length == 1 && req.getMethod().equals("POST");
            menu = book ? "booking" : "history";
            grant = book ? "book" : "cancel";
        } else if (route.equals("payments")) grant = "pay";
        boolean own = policy.scope().equals("own");
        boolean personal = policy.scope().equals("personal");
        if (policy.scope().equals("off") || !policy.menus().contains(menu)
                || (route.equals("appointments") && parts.length>2 && !policy.menus().contains("booking"))
                || (own && menu.equals("staff-report"))
                || (personal && !Set.of("policy","audit").contains(menu))) {
            throw denied(actor, "MENU", 0);
        }
        req.setAttribute("dataScope", policy.scope());
        String proxy = req.getHeader("X-Act-For");
        if (proxy != null) {
            int owner = 3 - actor.id();
            if (!role.equals("patient") || !String.valueOf(owner).equals(proxy)
                    || !policy.scope().equals("family") || !policy.menus().contains("family") || grant == null
                    || (route.equals("appointments") && parts.length > 2)
                    || (route.equals("payments") && parts.length > 1 && !Set.of("bills","bill","orders").contains(parts[1]))
                    || !ownerAllows(owner,menu)
                    || !authorized(owner, actor.id(), grant)) {
                throw denied(actor, "DELEGATE", owner);
            }
            req.setAttribute("delegate", actor.id());
            req.setAttribute("subject", owner);
        }
        return true;
    }

    private boolean ownerAllows(int owner, String menu) {
        return db.sql("SELECT scope,menus FROM account_policy WHERE account_key=?").param("patient"+owner)
                .query((rs,i)->"family".equals(rs.getString(1)) && split(rs.getString(2)).containsAll(List.of("family",menu)))
                .optional().orElse(true);
    }

    private boolean authorized(int owner, int helper, String permission) {
        return db.sql("""
                SELECT permissions FROM family_grant WHERE owner_id=? AND helper_id=? AND expires>=?
                """).params(owner, helper, LocalDate.now(clock)).query(String.class).optional()
                .map(csv -> split(csv).contains(permission)).orElse(false);
    }

    ResponseStatusException denied(SessionController.Account actor, String action, long target) {
        log.record(actor.role(), actor.id(), "access", target, action, "DENIED", "请求访问", "已拒绝");
        return new ResponseStatusException(HttpStatus.FORBIDDEN, "DELEGATE".equals(action)
                ? "代办未授权、已过期或超出授权范围" : "当前身份或数据范围无权执行此操作");
    }
}
