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

const triageRules = [
  [2, ['咽痛', '低热', '发热', '发烧', '咳嗽', '喉咙痛', '嗓子疼', '流鼻涕', '咳痰', '鼻塞', '胸闷', '气短', '喘', '感冒'], '可先咨询呼吸道相关不适'],
  [1, ['心悸', '心慌', '心跳', '血压', '胸闷痛', '心前区'], '可咨询心率及血压相关问题'],
  [3, ['腹痛', '肚子疼', '肚子痛', '肚子抽痛', '肚子绞痛', '腹部', '肚子', '腹泻', '拉肚子', '胃痛', '胃疼', '胃胀', '反酸', '恶心', '呕吐', '便秘', '消化不良'], '可咨询胃肠道相关不适'],
  [4, ['膝盖痛', '关节痛', '腰痛', '扭伤', '膝痛', '膝盖疼', '肩痛', '腰疼', '背痛', '脚踝', '骨折', '崴脚'], '可咨询骨关节或运动损伤问题'],
  [5, ['眼干', '眼睛干', '眼痛', '眼睛疼', '眼痒', '视力', '眼红', '眼睛模糊', '迎风流泪'], '可咨询眼部不适或视力变化']
]

function recommend(input, departments) {
  const text = input.replace(/\s/g, '')
  const matches = triageRules.map(([id, words, reason]) => ({
    id, reason, hits: words.filter(word => text.includes(word))
  })).filter(rule => rule.hits.length).sort((a, b) => b.hits.length - a.hits.length)
  if (matches.length && /儿童|孩子|宝宝|小孩|幼儿/.test(text)) {
    matches.unshift({ id: 6, hits: ['儿童不适'], reason: '儿科可结合孩子的年龄评估常见不适' })
  }
  return matches.map(rule => ({
    department: departments.find(d => d.id === rule.id),
    reason: rule.hits.join('、') + '，' + rule.reason + '。'
  })).filter(item => item.department).slice(0, 3)
}

function visitState() {
  return {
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
    bill: null, payBusy: false, payNotice: '', payError: '', paymentMode: 'idle',
    queue: null, queueBusy: false, queueNotice: '', queueError: '', queueMode: 'idle',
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
