-- 初始化数据只在对应表为空时写入，重启不会覆盖管理员之后的修改。
INSERT INTO department(id, name, location)
SELECT v.id, v.name, v.location
FROM (VALUES
    (1, '心血管内科', '门诊楼 2 层 A 区'),
    (2, '呼吸内科', '门诊楼 2 层 B 区'),
    (3, '消化内科', '门诊楼 2 层 C 区'),
    (4, '骨科', '门诊楼 3 层 A 区'),
    (5, '眼科', '门诊楼 3 层 B 区'),
    (6, '儿科', '门诊楼 1 层 C 区')
) v(id, name, location)
WHERE NOT EXISTS (SELECT 1 FROM department);

INSERT INTO doctor(id, department_id, name, title, specialty)
SELECT v.id, v.department_id, v.name, v.title, v.specialty
FROM (VALUES
    (11, 1, '林知远', '主任医师', '高血压、冠心病与心血管慢病管理'),
    (12, 1, '沈清禾', '副主任医师', '心律失常、心悸与心功能评估'),
    (13, 1, '陈卓', '主治医师', '血脂异常与心血管疾病随访'),
    (21, 2, '宋嘉宁', '主任医师', '慢性咳嗽与支气管哮喘'),
    (22, 2, '许言', '主治医师', '呼吸道感染与肺功能评估'),
    (31, 3, '苏文博', '主任医师', '胃食管反流与消化系统疾病'),
    (32, 3, '周舒', '副主任医师', '慢性胃炎与胃肠功能紊乱'),
    (41, 4, '江维', '主任医师', '关节疾病与运动损伤'),
    (42, 4, '顾明远', '主治医师', '颈肩腰腿痛与骨折随访'),
    (51, 5, '叶青', '副主任医师', '屈光不正与眼表疾病'),
    (52, 5, '陆之恒', '主治医师', '青少年视力管理与干眼症'),
    (61, 6, '徐安然', '主任医师', '儿童生长发育与营养评估'),
    (62, 6, '方晓', '主治医师', '儿童常见病与呼吸道疾病')
) v(id, department_id, name, title, specialty)
WHERE NOT EXISTS (SELECT 1 FROM doctor);

INSERT INTO schedule_template(id, name, period, start_time, end_time, capacity, enabled)
SELECT v.id, v.name, v.period, v.start_time, v.end_time, v.capacity, v.enabled
FROM (VALUES
    (1, '上午门诊', 'AM', '08:00', '12:00', 12, TRUE),
    (2, '下午门诊', 'PM', '13:30', '17:30', 10, TRUE)
) v(id, name, period, start_time, end_time, capacity, enabled)
WHERE NOT EXISTS (SELECT 1 FROM schedule_template);

INSERT INTO schedule_rule(id, horizon_days, default_capacity, max_add_per_shift)
SELECT 1, 7, 12, 10
WHERE NOT EXISTS (SELECT 1 FROM schedule_rule);

-- 第 6 天：演示业务日期偏移，默认 0（与真实日期一致），已有库升级时自动补齐。
INSERT INTO demo_clock(id, offset_days)
SELECT 1, 0
WHERE NOT EXISTS (SELECT 1 FROM demo_clock);
