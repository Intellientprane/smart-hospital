package cn.hospital;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 第 3 天核心流程：班次号量、加号、取消、停诊、改约、模板与规则校验、生成不叠加。 */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:day3;DB_CLOSE_DELAY=-1")
class Day3ScheduleFlowTest {
    @Autowired BookingService bookings;
    @Autowired ScheduleService schedules;
    @Autowired DirectoryService directory;
    @Autowired JdbcClient db;

    private LocalDate firstDay() {
        return LocalDate.now(ZoneId.of("Asia/Shanghai")).plusDays(1);
    }

    private ScheduleService.Shift shift(int doctorId, LocalDate date, Period period) {
        return schedules.adminShifts().stream()
                .filter(s -> s.doctorId() == doctorId && s.date().equals(date) && s.period() == period)
                .findFirst().orElseThrow();
    }

    private int status(ResponseStatusException exception) {
        return exception.getStatusCode().value();
    }

    @Test
    void capacityTwoBookAddCancelKeepsExactNumbers() {
        LocalDate day = firstDay();
        var shift = shift(21, day, Period.PM);
        schedules.setCapacity(1, shift.id(), 2);
        assertEquals(2, schedules.shiftById(shift.id()).remaining());

        var target = new BookingService.Booking(21, day, Period.PM);
        bookings.book(1, target);
        assertEquals(1, schedules.shiftById(shift.id()).remaining());
        var appointment = bookings.appointments(1).stream()
                .filter(a -> a.doctorId() == 21 && a.date().equals(day) && !a.cancelled())
                .findFirst().orElseThrow();

        schedules.addByStaff(21, shift.id(), 1);
        var added = schedules.shiftById(shift.id());
        assertEquals(3, added.capacity());
        assertEquals(1, added.added());
        assertEquals(2, added.remaining());

        bookings.cancel(1, appointment.id());
        assertEquals(3, schedules.shiftById(shift.id()).remaining());
        var repeat = assertThrows(ResponseStatusException.class, () -> bookings.cancel(1, appointment.id()));
        assertEquals(409, status(repeat));
        assertEquals(3, schedules.shiftById(shift.id()).remaining());

        List<String> actions = db.sql("""
                SELECT action FROM operation_log WHERE object_type = 'schedule' AND object_id = ? ORDER BY id
                """).param(shift.id()).query(String.class).list();
        assertEquals(List.of("SET_CAPACITY", "ADD"), actions);
        var capacityLog = db.sql("""
                SELECT before_value, after_value, actor_role, actor_id, operated_at FROM operation_log
                WHERE object_type = 'schedule' AND object_id = ? AND action = 'ADD'
                """).param(shift.id()).query((rs, n) -> new String[]{
                rs.getString(1), rs.getString(2), rs.getString(3), String.valueOf(rs.getInt(4)),
                String.valueOf(rs.getTimestamp(5))}).single();
        assertArrayEquals(new String[]{"2", "3", "staff", "21"}, java.util.Arrays.copyOf(capacityLog, 4));
        assertNotNull(capacityLog[4]);
        var bookingLog = db.sql("""
                SELECT before_value, after_value, result FROM operation_log
                WHERE object_type = 'appointment' AND object_id = ? ORDER BY id
                """).param(appointment.id()).query((rs, n) -> rs.getString(1) + ">" + rs.getString(2) + ":" + rs.getString(3))
                .list();
        assertEquals(List.of("未预约>科室2 医生21 " + day + " 下午 已预约:BOOKED", "BOOKED>CANCELLED:CANCELLED"), bookingLog);
    }

    @Test
    void suspendKeepsRecordsBlocksBookingAndAllowsReschedule() {
        LocalDate day = firstDay().plusDays(1);
        var shift22 = shift(22, day, Period.AM);
        bookings.book(1, new BookingService.Booking(22, day, Period.AM));
        long originalId = bookings.appointments(1).stream()
                .filter(a -> a.doctorId() == 22 && a.date().equals(day) && !a.cancelled())
                .findFirst().orElseThrow().id();

        schedules.suspend(22, shift22.id());
        var suspended = schedules.shiftById(shift22.id());
        assertEquals("SUSPENDED", suspended.status());
        assertEquals(0, suspended.remaining());

        var record = bookings.appointments(1).stream().filter(a -> a.id() == originalId).findFirst().orElseThrow();
        assertTrue(record.suspended());
        assertFalse(record.cancelled());
        assertTrue(record.canCancel());
        assertTrue(bookings.schedule(2).stream().anyMatch(s -> s.suspended() && s.date().equals(day)));

        var blocked = assertThrows(ResponseStatusException.class,
                () -> bookings.book(2, new BookingService.Booking(22, day, Period.AM)));
        assertEquals(409, status(blocked));
        assertEquals(1, schedules.shiftById(shift22.id()).booked());

        // 停诊后改约到同科室另一班次：保留原预约编号，原班次占用释放。
        var target = shift(21, day, Period.PM);
        bookings.reschedule(1, originalId, new BookingService.Booking(21, day, Period.PM));
        var moved = bookings.appointments(1).stream().filter(a -> a.id() == originalId).findFirst().orElseThrow();
        assertEquals(21, moved.doctorId());
        assertEquals(Period.PM, moved.period());
        assertFalse(moved.suspended());
        assertEquals(0, schedules.shiftById(shift22.id()).booked());
        assertEquals(1, schedules.shiftById(target.id()).booked());

        // 改约记录带前后值。
        var moveLog = db.sql("""
                SELECT before_value, after_value, result FROM operation_log
                WHERE object_type = 'appointment' AND object_id = ? AND action = 'RESCHEDULE'
                """).param(originalId).query((rs, n) -> rs.getString(1) + "→" + rs.getString(2) + ":" + rs.getString(3)).single();
        assertEquals("科室2 医生22 " + day + " 上午→科室2 医生21 " + day + " 下午:BOOKED", moveLog);

        // 停诊班次仍保留停诊日志；停诊后仍可退号。
        var suspendLog = db.sql("""
                SELECT before_value, after_value, result FROM operation_log
                WHERE object_type = 'schedule' AND object_id = ? AND action = 'SUSPEND'
                """).param(shift22.id()).query((rs, n) -> rs.getString(1) + "→" + rs.getString(2) + ":" + rs.getString(3)).single();
        assertTrue(suspendLog.startsWith("OPEN→SUSPENDED；受影响有效预约 1 笔:SUSPENDED"));
        var repeat = assertThrows(ResponseStatusException.class, () -> schedules.suspend(22, shift22.id()));
        assertEquals(409, status(repeat));
    }

    @Test
    void cancelledSuspendedRecordCanStillBeRefunded() {
        LocalDate day = firstDay().plusDays(2);
        var shift = shift(22, day, Period.PM);
        bookings.book(2, new BookingService.Booking(22, day, Period.PM));
        long id = bookings.appointments(2).stream()
                .filter(a -> a.doctorId() == 22 && a.date().equals(day)).findFirst().orElseThrow().id();
        schedules.suspend(22, shift.id());
        bookings.cancel(2, id);
        var refunded = bookings.appointments(2).stream().filter(a -> a.id() == id).findFirst().orElseThrow();
        assertTrue(refunded.cancelled());
        assertFalse(refunded.suspended());
        assertEquals(0, schedules.shiftById(shift.id()).booked());
        var blocked = assertThrows(ResponseStatusException.class,
                () -> bookings.book(3, new BookingService.Booking(22, day, Period.PM)));
        assertEquals(409, status(blocked));
    }

    @Test
    void templateAndRuleValidationReportsSpecificField() {
        var overlap = assertThrows(ResponseStatusException.class, () -> schedules.createTemplate(1,
                new ScheduleService.TemplateInput("重叠上午", Period.AM, "11:00", "13:00", 8, true)));
        assertEquals(400, status(overlap));
        assertTrue(overlap.getReason().contains("时段重叠"), overlap.getReason());

        var duplicatePeriod = assertThrows(ResponseStatusException.class, () -> schedules.createTemplate(1,
                new ScheduleService.TemplateInput("第二个上午", Period.AM, "06:00", "07:30", 8, true)));
        assertEquals(400, status(duplicatePeriod));
        assertTrue(duplicatePeriod.getReason().contains("同一时段仅可启用一个模板"), duplicatePeriod.getReason());

        var negative = assertThrows(ResponseStatusException.class, () -> schedules.createTemplate(1,
                new ScheduleService.TemplateInput("负号量", Period.PM, "18:00", "20:00", -3, false)));
        assertEquals(400, status(negative));
        assertTrue(negative.getReason().contains("模板号量") && negative.getReason().contains("不能为负数"));

        var blankName = assertThrows(ResponseStatusException.class, () -> schedules.createTemplate(1,
                new ScheduleService.TemplateInput(" ", Period.PM, "18:00", "20:00", 5, false)));
        assertTrue(blankName.getReason().contains("模板名称"));

        var reversed = assertThrows(ResponseStatusException.class, () -> schedules.createTemplate(1,
                new ScheduleService.TemplateInput("倒序时间", Period.PM, "18:00", "17:00", 5, false)));
        assertTrue(reversed.getReason().contains("结束时间"));

        var created = schedules.createTemplate(1,
                new ScheduleService.TemplateInput("夜间门诊", Period.PM, "18:00", "20:00", 6, false));
        assertTrue(created.id() > 2);
        assertEquals("夜间门诊", schedules.templates().stream().filter(t -> t.id() == created.id())
                .findFirst().orElseThrow().name());

        var ruleError = assertThrows(ResponseStatusException.class, () -> schedules.updateRule(1,
                new ScheduleService.RuleInput(30, 12, 10)));
        assertTrue(ruleError.getReason().contains("放号天数"));
        var negativeDefault = assertThrows(ResponseStatusException.class, () -> schedules.updateRule(1,
                new ScheduleService.RuleInput(7, -1, 10)));
        assertTrue(negativeDefault.getReason().contains("默认号量") && negativeDefault.getReason().contains("负数"));

        var rule = schedules.updateRule(1, new ScheduleService.RuleInput(8, 11, 6));
        assertEquals(new ScheduleService.Rule(8, 11, 6), rule);
        assertEquals(8, schedules.firstDay().until(schedules.lastDay()).getDays() + 1);
        var ruleLog = db.sql("""
                SELECT actor_role, actor_id, before_value, after_value FROM operation_log
                WHERE object_type = 'rule' AND object_id = 1 ORDER BY id DESC
                """).query((rs, n) -> rs.getString(1) + "/" + rs.getInt(2) + ":" + rs.getString(3) + "→" + rs.getString(4)).single();
        assertEquals("admin/1:放号7天；默认号量12；加号上限10→放号8天；默认号量11；加号上限6", ruleLog);
    }

    @Test
    void generatingTwiceNeverStacksAndNewShiftsStartAsDraft() {
        schedules.updateRule(1, new ScheduleService.RuleInput(7, 12, 10));
        LocalDate lastDay = schedules.lastDay();
        var existing = shift(62, lastDay, Period.AM);
        int capacityBefore = existing.capacity();
        assertEquals(12, capacityBefore);
        var first = schedules.generateDrafts(1);
        assertEquals(0, first.created());
        assertEquals(capacityBefore, schedules.shiftById(existing.id()).capacity());

        // 模拟新的一天尚未生成：移除医生 21、62 最后一天的班次后由管理员重新生成。
        db.sql("DELETE FROM schedule WHERE doctor_id IN (21, 62) AND visit_date = ?").param(lastDay).update();
        var second = schedules.generateDrafts(1);
        assertEquals(4, second.created());
        var draftAm = shift(21, lastDay, Period.AM);
        var draftPm = shift(21, lastDay, Period.PM);
        var draft62 = shift(62, lastDay, Period.AM);
        assertEquals("DRAFT", draftAm.status());
        assertEquals("DRAFT", draftPm.status());
        assertEquals(12, draftAm.capacity());
        assertEquals(10, draftPm.capacity());
        // 待发布班次对患者不可见（同科室其他已发布班次不受影响）。
        assertTrue(bookings.schedule(2).stream()
                .noneMatch(s -> s.doctorId() == 21 && s.date().equals(lastDay)));
        // 待发布不能加号；本人发布后患者可见，且重复发布被拒绝。
        var addDraft = assertThrows(ResponseStatusException.class, () -> schedules.addByStaff(21, draftAm.id(), 1));
        assertEquals(409, status(addDraft));
        schedules.publishByStaff(21, draftAm.id());
        assertTrue(bookings.schedule(2).stream()
                .anyMatch(s -> s.doctorId() == 21 && s.date().equals(lastDay) && s.period() == Period.AM));
        var republish = assertThrows(ResponseStatusException.class, () -> schedules.publishByStaff(21, draftAm.id()));
        assertEquals(409, status(republish));
        // 管理员也可代为发布待发布班次（用于新增医生等无登录账号的班次）。
        assertEquals("OPEN", schedules.publishByAdmin(1, draft62.id()).status());
        assertTrue(bookings.schedule(6).stream()
                .anyMatch(s -> s.doctorId() == 62 && s.date().equals(lastDay) && s.period() == Period.AM));
        // 再次生成不会叠加。
        var third = schedules.generateDrafts(1);
        assertEquals(0, third.created());
        assertEquals(12, schedules.shiftById(draftAm.id()).capacity());
    }

    @Test
    void staffOnlyTouchesOwnShiftAndDirectoryValidates() {
        LocalDate day = firstDay().plusDays(3);
        var other = shift(22, day, Period.AM);
        var notMine = assertThrows(ResponseStatusException.class, () -> schedules.addByStaff(21, other.id(), 1));
        assertEquals(404, status(notMine));
        var notMineSuspend = assertThrows(ResponseStatusException.class, () -> schedules.suspend(21, other.id()));
        assertEquals(404, status(notMineSuspend));
        var notMinePublish = assertThrows(ResponseStatusException.class, () -> schedules.publishByStaff(21, other.id()));
        assertEquals(404, status(notMinePublish));

        var addLimit = assertThrows(ResponseStatusException.class, () -> schedules.addByStaff(21, other.id(), 21));
        assertEquals(400, status(addLimit));
        assertTrue(addLimit.getReason().contains("加号数量"));

        // 号量不能低于已预约数；负数与空值指出字段。
        bookings.book(1, new BookingService.Booking(22, day, Period.AM));
        bookings.book(2, new BookingService.Booking(22, day, Period.AM));
        var tooSmall = assertThrows(ResponseStatusException.class, () -> schedules.setCapacity(1, other.id(), 0));
        assertEquals(400, status(tooSmall));
        var belowBooked = assertThrows(ResponseStatusException.class, () -> schedules.setCapacity(1, other.id(), 1));
        assertEquals(400, status(belowBooked));
        assertTrue(belowBooked.getReason().contains("已预约"));

        // 科室与医生维护。
        var dept = directory.createDepartment(1, new DirectoryService.DepartmentInput("康复医学科", "门诊楼 4 层 A 区"));
        assertTrue(dept.id() > 6);
        assertThrows(ResponseStatusException.class, () -> directory.deleteDepartment(1, 1));
        var renamed = directory.updateDepartment(1, dept.id(),
                new DirectoryService.DepartmentInput("康复医学科", "门诊楼 4 层 B 区"));
        assertEquals("门诊楼 4 层 B 区", renamed.location());
        var doctor = directory.createDoctor(1, new DirectoryService.DoctorInput(dept.id(), "测试医生", "主治医师", "运动康复"));
        assertEquals(dept.id(), doctor.departmentId());
        assertThrows(ResponseStatusException.class, () -> directory.deleteDepartment(1, dept.id()));
        directory.deleteDoctor(1, doctor.id());
        directory.deleteDepartment(1, dept.id());
        assertTrue(directory.departments().stream().noneMatch(d -> d.id() == dept.id()));

        var deptLog = db.sql("""
                SELECT action, before_value, after_value FROM operation_log
                WHERE object_type = 'department' AND object_id = ? ORDER BY id
                """).param(dept.id()).query((rs, n) -> rs.getString(1) + ":" + rs.getString(2) + "→" + rs.getString(3)).list();
        assertEquals(3, deptLog.size());
        assertTrue(deptLog.get(0).startsWith("CREATE:无→"));
        assertTrue(deptLog.get(1).startsWith("UPDATE:") && deptLog.get(1).contains("→"));
        assertTrue(deptLog.get(2).startsWith("DELETE:"));
    }

    @Test
    void deletingDepartmentWithAppointmentHistoryIsRejectedNotServerError() {
        var dept = directory.createDepartment(1, new DirectoryService.DepartmentInput("复核测试科", "门诊楼 5 层 A 区"));
        var doctor = directory.createDoctor(1,
                new DirectoryService.DoctorInput(dept.id(), "复核医生", "主治医师", "康复评估"));
        schedules.generateDrafts(1);
        var draft = schedules.adminShifts().stream()
                .filter(s -> s.doctorId() == doctor.id() && s.period() == Period.AM)
                .findFirst().orElseThrow();
        schedules.publishByAdmin(1, draft.id());
        bookings.book(1, new BookingService.Booking(doctor.id(), draft.date(), Period.AM));

        // 把医生调到其他科室后，原科室名下已无医生，但历史预约仍引用该科室：删除应被明确拒绝（409），不能抛数据库异常 500。
        directory.updateDoctor(1, doctor.id(),
                new DirectoryService.DoctorInput(1, "复核医生", "主治医师", "康复评估"));
        var blocked = assertThrows(ResponseStatusException.class, () -> directory.deleteDepartment(1, dept.id()));
        assertEquals(409, status(blocked));
        assertTrue(blocked.getReason().contains("预约记录"), blocked.getReason());
        assertTrue(directory.departments().stream().anyMatch(d -> d.id() == dept.id()));
    }
}
