const roles = { patient: '患者', staff: '医护', admin: '管理员' }
const services = {
  patient: [
    ['智能导诊', '根据不适选择科室', 'search', 'triage'],
    ['预约挂号', '查看未来 7 天号源', 'calendar', 'booking'],
    ['我的预约', '查看记录、改约或取消', 'list', 'history'],
    ['门诊缴费', '费用明细与支付', 'book', 'payment'],
    ['排队叫号', '签到与候诊进度', 'morning', 'queue'],
    ['报告查询', '检查结果与历史对比', 'grid', 'report']
  ],
  staff: [
    ['我的排班', '查看班次、发布、加号与停诊', 'calendar', 'staff-schedule'],
    ['门诊叫号', '候诊队列与过号处理', 'list', 'staff-queue'],
    ['报告审核', '审核与发布检查报告', 'book', 'staff-report']
  ],
  admin: [
    ['科室管理', '科室资料与门诊位置', 'grid', 'admin-departments'],
    ['医生管理', '医生资料与所属科室', 'list', 'admin-doctors'],
    ['号源配置', '时段模板、放号规则与班次', 'calendar', 'admin-config'],
    ['演示日期', '仅演示：推进业务日期', 'morning', 'demo-date']
  ]
}

// 一期仅 6 个科室：1 心血管内科 / 2 呼吸内科 / 3 消化内科 / 4 骨科 / 5 眼科 / 6 儿科。
// 词库覆盖常见症状、口语说法与疾病名；同一症状可命中多个科室，按命中数与先后顺序给出候选。
const triageRules = [
  [1, ['心悸', '心慌', '心跳', '心率', '心律', '血压', '高血压', '低血压', '胸闷', '胸痛', '心前区', '心绞痛', '冠心病', '心脏', '早搏', '房颤', '心衰', '头晕', '头疼', '头痛', '失眠', '睡不着', '多梦'], '可咨询心率、血压及心血管相关问题'],
  [2, ['咳嗽', '咳痰', '干咳', '发热', '发烧', '低热', '感冒', '咽痛', '喉咙痛', '嗓子疼', '咽喉', '流鼻涕', '鼻塞', '打喷嚏', '气喘', '哮喘', '喘息', '呼吸困难', '胸闷', '肺炎', '支气管炎', '扁桃体', '呼吸道', '头疼', '头痛', '鼻窦', '鼻子', '耳朵', '中耳炎', '鼻炎'], '可先咨询呼吸道相关不适'],
  [3, ['腹痛', '肚子疼', '肚子痛', '肚子抽痛', '肚子绞痛', '肚子', '腹部', '腹泻', '拉肚子', '胃痛', '胃疼', '胃胀', '反酸', '烧心', '恶心', '呕吐', '便秘', '消化不良', '肠炎', '胃炎', '胆囊', '胃', '便血', '腹胀', '食欲不振'], '可咨询胃肠道相关不适'],
  [4, ['关节痛', '关节', '腰痛', '腰疼', '膝盖痛', '膝痛', '膝盖', '肩痛', '肩膀痛', '脖子痛', '颈椎', '腰椎', '背痛', '扭伤', '崴脚', '骨折', '骨裂', '肌肉痛', '骨头', '骨质疏松', '落枕', '腿疼', '脚踝'], '可咨询骨关节或运动损伤问题'],
  [5, ['眼干', '眼睛干', '眼痛', '眼睛疼', '眼痒', '视力', '眼红', '眼睛模糊', '视力下降', '迎风流泪', '结膜炎', '近视', '眼睛', '眼睑', '麦粒肿', '畏光'], '可咨询眼部不适或视力变化'],
  [6, ['儿童', '孩子', '宝宝', '小孩', '幼儿', '小儿', '婴儿', '新生儿', '青少年', '生长发育', '疫苗'], '儿科可结合孩子的年龄评估常见不适']
]

function recommend(input, departments) {
  const text = input.replace(/\s/g, '')
  const matches = triageRules.map(([id, words, reason]) => ({
    id, reason, hits: words.filter(word => text.includes(word))
  })).filter(rule => rule.hits.length).sort((a, b) => b.hits.length - a.hits.length)
  // 儿童相关描述时，儿科优先（其理由单独给出），并保留其它命中科室供对比。
  const child = matches.find(rule => rule.id === 6)
  if (child) {
    child.hits = ['儿童不适']
    matches.splice(matches.indexOf(child), 1)
    matches.unshift(child)
  }
  return matches.map(rule => ({
    department: departments.find(d => d.id === rule.id),
    reason: rule.hits.join('、') + '，' + rule.reason + '。'
  })).filter(item => item.department).slice(0, 3)
}

function visitState() {
  return {
    trail: [], reportFilters: {},
    page: 'home', history: false, symptom: '', suggestions: [], feedback: '',
    query: '', searching: false, directory: [], searchError: false, highlighted: -1,
    doctorName: '', availableOnly: false, directoryBusy: false,
    departments: [], department: null, slots: [], date: '', records: [],
    pending: null, busy: false, saving: false, notice: '', error: '',
    // 第 3 天：医护排班与管理员配置状态，切换身份或退出时一并清空。
    staffShifts: [], staffBusy: false, suspendTarget: null,
    adminDepts: [], adminDoctors: [], templates: [], rule: null, adminShifts: [],
    configTab: 'rule', adminBusy: false,
    deptForm: { id: null, name: '', location: '' },
    doctorForm: { id: null, departmentId: null, name: '', title: '', specialty: '' },
    templateForm: { id: null, name: '', period: 'AM', startTime: '08:00', endTime: '12:00', capacity: '', enabled: true },
    ruleForm: { horizonDays: '', defaultCapacity: '', maxAddPerShift: '' },
    rescheduleRecord: null, rescheduleSlots: [], rescheduleBusy: false, rescheduleError: '',
    // 第 4 天：门诊缴费、签到候诊与医护叫号状态，切换身份或退出时一并清空。
    selectedVisitId: null, bills: [], queues: [],
    payBusy: false, payNotice: '', payError: '', paymentMode: 'idle',
    queueBusy: false, queueNotice: '', queueError: '', queueMode: 'idle',
    staffQueue: null, staffQueueBusy: false, sourceBusy: false,
    // 第 5 天：检查报告查询、历史对比与医护审核状态，切换身份或退出时一并清空。
    reports: [], reportsBusy: false, reportsError: '', reportDetail: null, reportDetailBusy: false,
    reportDetailError: '', compareLeft: '', compareRight: '', comparison: null, compareBusy: false, compareError: '',
    staffReports: null, staffReportsBusy: false, reviewReasons: {}, reviewBusy: false,
    reviewNotice: '', reviewError: '',
    // 第 6 天：仅限演示的业务日期状态（由 /api/session 与 /api/admin/demo-date 返回）。
    businessDate: '', realDate: '', demoDateAdvanced: false,
    demoDate: null, demoBusy: false, demoDays: 1
  }
}
