package cn.hospital;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDate;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties="spring.datasource.url=jdbc:h2:mem:phase2;DB_CLOSE_DELAY=-1")
@AutoConfigureMockMvc
@Transactional
class PhaseTwoTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcClient db;
    @Autowired Clock clock;
    @Autowired PaymentService payments;
    @Autowired PatientExtras extras;
    @Autowired BookingService booking;

    MockHttpSession login(String key) throws Exception {
        var session=new MockHttpSession();
        call(post("/api/session"),session,Map.of("key",key),200);
        return session;
    }

    JsonNode call(MockHttpServletRequestBuilder request, MockHttpSession session,Object body,int expected) throws Exception {
        if (body!=null) request.contentType("application/json").content(mapper.writeValueAsBytes(body));
        var response=mvc.perform(request.session(session)).andExpect(status().is(expected)).andReturn().getResponse();
        return mapper.readTree(response.getContentAsByteArray());
    }

    String range() {
        var today=LocalDate.now(clock);
        return "?start="+today.minusDays(30)+"&end="+today;
    }

    int count(String sql) {
        return db.sql(sql).query(Integer.class).single();
    }

    @Test
    void depositIsIdempotentAndPrivate() throws Exception {
        var patient=login("patient1");
        var ward="/api/ward"+range()+"&number=6001";
        var data=call(get(ward),patient,null,200);
        assertEquals(6,data.get("charges").size());
        long before=data.at("/stay/balance").asLong();
        var input=new PatientExtras.Pay(6001,"request-001",12345,"微信","SUCCESS");
        for(int i=0;i<2;i++)
            assertEquals("PAID",call(post("/api/ward/deposit"),patient,input,200).get("status").asText());
        assertEquals(before+12345,call(get(ward),patient,null,200).at("/stay/balance").asLong());
        assertEquals(1,count("SELECT COUNT(*) FROM deposit"));
        var other=login("patient2");
        assertTrue(call(get(ward),other,null,200).get("stay").isNull());
        call(post("/api/ward/deposit"),other,input,400);
    }

    @Test
    void timeoutAndFailureDoNotCredit() throws Exception {
        var p=login("patient1");
        for(String outcome:new String[]{"TIMEOUT","FAIL"})
            call(post("/api/ward/deposit"),p,new PatientExtras.Pay(6001,"request-"+outcome,500,"银行卡",outcome),200);
        db.sql("UPDATE deposit SET placed=DATEADD('MINUTE',-5,placed)").update();
        extras.closeUnpaid();
        assertEquals(2,count("SELECT COUNT(*) FROM deposit WHERE status IN ('TIMEOUT','FAILED')"));
    }

    @Test
    void deliveryFallsBackForRealBusinessEvents() throws Exception {
        var p=login("patient1");
        var staff=login("staff21");
        call(put("/api/messages"),p,Map.of("topics",new String[]{"PAY","REPORT","SKIP"},"channel","FAIL"),200);
        long visit=payments.bill(1).visitOrderId();
        long order=payments.createOrder(1,visit).orderId();
        payments.applyCallback(1,order,"event1","SUCCESS");
        payments.applyCallback(1,order,"event1","SUCCESS");
        long report=db.sql("SELECT MIN(id) FROM exam_report WHERE status='PENDING_REVIEW' AND submitted_by=21")
                .query(Long.class).single();
        call(post("/api/staff/reports/"+report+"/approve"),login("staff22"),Map.of("comment","通过"),200);
        var ticket=call(post("/api/queue/checkin"),p,Map.of("visitOrderId",visit),200).get("id").asLong();
        for(int i=0;i<3;i++){
            call(post("/api/staff/queue/call"),staff,null,200);
            call(post("/api/staff/queue/"+ticket+"/no-show"),staff,null,200);
        }
        var list=call(get("/api/messages"),p,null,200);
        assertEquals(3,list.get("unread").asInt());
        assertEquals(3,count("SELECT COUNT(DISTINCT topic) FROM inbox WHERE delivery LIKE '推送失败%'"));
        call(post("/api/messages/"+list.at("/items/0/id")+"/read"),p,null,200);
        assertEquals(2,call(get("/api/messages"),p,null,200).get("unread").asInt());
        assertEquals(0,call(get("/api/messages"),login("patient2"),null,200).get("items").size());
    }

    @Test
    void familyIsScopedExpiringAndAudited() throws Exception {
        var p=login("patient1");
        var helper=login("patient2");
        var slot=booking.schedule(2).stream().filter(s->s.remaining()>0).findFirst().orElseThrow();
        var body=new BookingService.Booking(slot.doctorId(),slot.date(),slot.period());
        call(post("/api/appointments").header("X-Act-For","1"),helper,body,403);
        call(put("/api/family"),p,Map.of("owner",1,"helper",2,"expires",LocalDate.now(clock),"permissions",
                new String[]{"book","cancel"}),200);
        call(post("/api/appointments").header("X-Act-For","1"),helper,body,201);
        long id=booking.appointments(1).getFirst().id();
        call(delete("/api/appointments/"+id).header("X-Act-For","1"),helper,null,204);
        call(get("/api/payments/bills").header("X-Act-For","1"),helper,null,403);
        assertEquals(2,count("SELECT COUNT(*) FROM operation_log WHERE subject_id=1 AND actor_id=2 AND object_type='appointment'"));
        db.sql("UPDATE family_grant SET expires=DATEADD('DAY',-1,expires)").update();
        call(post("/api/appointments").header("X-Act-For","1"),helper,body,403);
    }

    @Test
    void revokeImmediatelyBlocksDelegatedPayment() throws Exception {
        var p=login("patient1");
        var family=login("patient2");
        var grant=new PatientExtras.Grant(1,2,java.util.List.of("pay"),LocalDate.now(clock));
        call(put("/api/family"),p,grant,200);
        var order=Map.of("visitOrderId",payments.bill(1).visitOrderId());
        var bill=call(post("/api/payments/orders").header("X-Act-For","1"),family,order,200);
        String url="/api/payments/orders/"+bill.get("orderId")+"/pay";
        call(put("/api/family"),p,new PatientExtras.Grant(1,2,java.util.List.of(),null),200);
        call(post(url).header("X-Act-For","1"),family,Map.of("outcome","SUCCESS"),403);
        assertEquals("PENDING",payments.bill(1).orderStatus());
        call(put("/api/family"),p,grant,200);
        call(post(url).header("X-Act-For","1"),family,Map.of("outcome","SUCCESS"),200);
        assertEquals(1,count("SELECT COUNT(*) FROM operation_log WHERE subject_id=1 AND actor_id=2 AND action='PAY_SUCCESS'"));
        assertEquals(1,count("SELECT COUNT(*) FROM inbox WHERE patient_id=1 AND topic='PAY'"));
    }

    @Test
    void disabledAdminMenuAlsoPreventsWritesAndOutsideAudit() throws Exception {
        var admin=login("admin1");
        var change=Map.of("key","admin1","role","admin","scope","personal","menus",new String[]{"policy","audit","admin-config"});
        call(put("/api/admin/policy"),admin,change,200);
        call(put("/api/admin/rules"),admin,Map.of(),403);
        call(get("/api/admin/metrics"+range()+"&unit=day"),admin,null,403);
        var rows=call(get("/api/admin/audit"+range()),admin,null,200).get("rows");
        assertFalse(rows.isEmpty());
        for (var row:rows) assertEquals("admin",row.get("actorRole").asText());
    }

    @Test
    void chartRequiresContactAndLogsDenials() throws Exception {
        var staff=login("staff21");
        String uri="/api/staff/chart"+range()+"&kind=patient&number=";
        assertTrue(call(get(uri+1),staff,null,200).get("exams").size()>=2);
        var denied=call(get(uri+2),staff,null,403);
        assertFalse(denied.has("patient"));
        assertFalse(denied.has("visits"));
        call(get(uri+1),login("staff22"),null,403);
        assertEquals(3,count("SELECT COUNT(*) FROM operation_log WHERE action='CHART'"));
    }

    @Test
    void followIsUniqueImmutableAndVisibleOnTimeline() throws Exception {
        var staff=login("staff21");
        var plan=new ClinicalController.NewPlan(6000,LocalDate.now(clock),"电话","复诊确认");
        call(post("/api/staff/follow"),staff,plan,200);
        assertEquals(1,call(get("/api/staff/follow/due"),staff,null,200).asInt());
        call(post("/api/staff/follow"),staff,plan,409);
        var plans=call(get("/api/staff/follow"),staff,null,200).get("plans");
        assertEquals(1,plans.size());
        var archive="/api/staff/follow/"+plans.get(0).get("id")+"/archive";
        call(post(archive),staff,new ClinicalController.Result("已联系","已确认"),200);
        assertEquals(0,call(get("/api/staff/follow/due"),staff,null,200).asInt());
        call(post(archive),staff,new ClinicalController.Result("覆盖","覆盖"),409);
        assertEquals("已确认",call(get("/api/staff/chart"+range()+"&kind=patient&number=1"),staff,null,200)
                .at("/timeline/0/outcome").asText());
    }

    @Test
    void policyImmediatelyAffectsExistingSessions() throws Exception {
        var admin=login("admin1");
        var staff=login("staff21");
        var change=Map.of("role","staff","key","staff21","scope","off","menus",new String[]{"staff-schedule"});
        call(get("/api/staff/schedules"),staff,null,200);
        call(put("/api/admin/policy"),admin,change,200);
        call(get("/api/staff/schedules"),staff,null,403);
        call(get("/api/staff/reports"),admin,null,403);
        call(put("/api/admin/policy"),staff,change,403);
        call(put("/api/admin/policy"),admin,Map.of("role","admin","key","admin1","scope","hospital",
                "menus",new String[]{"policy","staff-report"}),403);
        assertEquals(1,count("SELECT COUNT(*) FROM operation_log WHERE action='POLICY'"));
    }

    @Test
    void reportViewsCountOnceAndMissingPeriodsStayMissing() throws Exception {
        long id=db.sql("SELECT MIN(id) FROM exam_report WHERE status='PUBLISHED'").query(Long.class).single();
        var p=login("patient1");
        for(int i=0;i<2;i++)call(get("/api/reports/"+id),p,null,200);
        var admin=login("admin1");
        for(String unit:new String[]{"day","week","month"}){
            var rows=call(get("/api/admin/metrics"+range()+"&unit="+unit),admin,null,200).get("points");
            int sum=0;
            for(var row:rows) sum+=row.get("viewed").asInt();
            assertEquals(1,sum);
        }
        var empty=call(get("/api/admin/metrics?start=1999-01-01&end=1999-01-01&unit=day"),admin,null,200);
        assertTrue(empty.at("/points/0/bookings").isNull());
        assertTrue(empty.at("/points/0/published").isNull());
    }

    @Test
    void auditSnapshotAndReadOnlyAccess() throws Exception {
        var admin=login("admin1");
        String url="/api/admin/audit";
        var list=call(get(url+range()),admin,null,200);
        var csv=mvc.perform(get(url+"/export"+range()+"&until="+list.get("until")).session(admin))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertEquals(list.get("rows").size()+1,csv.lines().count());
        assertTrue(csv.contains("admin1"));
        assertEquals(1,count("SELECT COUNT(*) FROM operation_log WHERE action='EXPORT'"));
        call(get(url+range()),login("patient1"),null,403);
        mvc.perform(delete(url).session(admin)).andExpect(status().isMethodNotAllowed());
    }
}
