package cn.hospital;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

import static org.springframework.http.HttpStatus.*;

/** 管理员入口：科室、医生、上下午模板、放号规则与班次号量。 */
@RestController
@RequestMapping("/api/admin")
public class AdminController {
    public record CapacityInput(Integer capacity) {}
    public record AdvanceInput(Integer days) {}

    private final DirectoryService directory;
    private final ScheduleService schedules;
    private final DemoDateService demoDates;

    public AdminController(DirectoryService directory, ScheduleService schedules, DemoDateService demoDates) {
        this.directory = directory;
        this.schedules = schedules;
        this.demoDates = demoDates;
    }

    private int admin(HttpServletRequest request) {
        return SessionController.require(request, "admin").id();
    }

    // ----- 科室 -----

    @GetMapping("/departments")
    List<DirectoryService.DepartmentView> departments(HttpServletRequest request) {
        admin(request);
        return directory.departments();
    }

    @PostMapping("/departments")
    @ResponseStatus(CREATED)
    DirectoryService.DepartmentView createDepartment(@RequestBody DirectoryService.DepartmentInput input,
                                                     HttpServletRequest request) {
        return directory.createDepartment(admin(request), input);
    }

    @PutMapping("/departments/{id}")
    DirectoryService.DepartmentView updateDepartment(@PathVariable int id,
                                                     @RequestBody DirectoryService.DepartmentInput input,
                                                     HttpServletRequest request) {
        return directory.updateDepartment(admin(request), id, input);
    }

    @DeleteMapping("/departments/{id}")
    @ResponseStatus(NO_CONTENT)
    void deleteDepartment(@PathVariable int id, HttpServletRequest request) {
        directory.deleteDepartment(admin(request), id);
    }

    // ----- 医生 -----

    @GetMapping("/doctors")
    List<DirectoryService.DoctorView> doctors(HttpServletRequest request) {
        admin(request);
        return directory.doctors();
    }

    @PostMapping("/doctors")
    @ResponseStatus(CREATED)
    DirectoryService.DoctorView createDoctor(@RequestBody DirectoryService.DoctorInput input,
                                             HttpServletRequest request) {
        return directory.createDoctor(admin(request), input);
    }

    @PutMapping("/doctors/{id}")
    DirectoryService.DoctorView updateDoctor(@PathVariable int id, @RequestBody DirectoryService.DoctorInput input,
                                             HttpServletRequest request) {
        return directory.updateDoctor(admin(request), id, input);
    }

    @DeleteMapping("/doctors/{id}")
    @ResponseStatus(NO_CONTENT)
    void deleteDoctor(@PathVariable int id, HttpServletRequest request) {
        directory.deleteDoctor(admin(request), id);
    }

    @PostMapping("/doctors/{id}/clear-schedules")
    Map<String, Integer> clearDoctorSchedules(@PathVariable int id, HttpServletRequest request) {
        return Map.of("deleted", directory.clearDoctorSchedules(admin(request), id));
    }

    // ----- 上下午模板 -----

    @GetMapping("/templates")
    List<ScheduleService.Template> templates(HttpServletRequest request) {
        admin(request);
        return schedules.templates();
    }

    @PostMapping("/templates")
    @ResponseStatus(CREATED)
    ScheduleService.Template createTemplate(@RequestBody ScheduleService.TemplateInput input,
                                            HttpServletRequest request) {
        return schedules.createTemplate(admin(request), input);
    }

    @PutMapping("/templates/{id}")
    ScheduleService.Template updateTemplate(@PathVariable int id, @RequestBody ScheduleService.TemplateInput input,
                                            HttpServletRequest request) {
        return schedules.updateTemplate(admin(request), id, input);
    }

    @DeleteMapping("/templates/{id}")
    @ResponseStatus(NO_CONTENT)
    void deleteTemplate(@PathVariable int id, HttpServletRequest request) {
        schedules.deleteTemplate(admin(request), id);
    }

    // ----- 放号规则 -----

    @GetMapping("/rules")
    ScheduleService.Rule rule(HttpServletRequest request) {
        admin(request);
        return schedules.rule();
    }

    @PutMapping("/rules")
    ScheduleService.Rule updateRule(@RequestBody ScheduleService.RuleInput input, HttpServletRequest request) {
        return schedules.updateRule(admin(request), input);
    }

    // ----- 班次 -----

    @PostMapping("/schedules/generate")
    ScheduleService.GenerateResult generate(HttpServletRequest request) {
        return schedules.generateDrafts(admin(request));
    }

    @GetMapping("/schedules")
    List<ScheduleService.Shift> schedules(HttpServletRequest request) {
        admin(request);
        return schedules.adminShifts();
    }

    @PutMapping("/schedules/{id}/capacity")
    ScheduleService.Shift setCapacity(@PathVariable long id, @RequestBody CapacityInput input,
                                      HttpServletRequest request) {
        return schedules.setCapacity(admin(request), id, input == null ? null : input.capacity());
    }

    @PostMapping("/schedules/{id}/publish")
    ScheduleService.Shift publish(@PathVariable long id, HttpServletRequest request) {
        return schedules.publishByAdmin(admin(request), id);
    }

    // ----- 第 6 天：仅限演示的业务日期推进 -----

    @GetMapping("/demo-date")
    DemoDateService.DemoDate demoDate(HttpServletRequest request) {
        admin(request);
        return demoDates.status();
    }

    @PostMapping("/demo-date/advance")
    DemoDateService.DemoDate advanceDemoDate(@RequestBody(required = false) AdvanceInput input,
                                             HttpServletRequest request) {
        return demoDates.advance(admin(request), input == null ? null : input.days());
    }

    @PostMapping("/demo-date/reset")
    DemoDateService.DemoDate resetDemoDate(HttpServletRequest request) {
        return demoDates.reset(admin(request));
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Map<String, String>> businessError(ResponseStatusException exception) {
        return ResponseEntity.status(exception.getStatusCode()).body(Map.of("message", exception.getReason()));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<Map<String, String>> badBody(HttpMessageNotReadableException exception) {
        return ResponseEntity.badRequest().body(Map.of("message", "请求内容格式不正确，请检查时段、号量等字段"));
    }
}
