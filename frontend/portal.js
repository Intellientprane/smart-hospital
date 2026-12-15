const roles = { patient: '患者', staff: '医护', admin: '管理员' }
const services = {
  patient: [
    ['智能导诊', '根据不适选择科室', 'search', 'triage'],
    ['预约挂号', '查看未来 7 天号源', 'calendar', 'booking'],
    ['我的预约', '查看记录或取消预约', 'list', 'history'],
    ['门诊缴费', '费用明细与支付', 'book'],
    ['排队叫号', '签到与候诊进度', 'morning'],
    ['报告查询', '检查结果与历史对比', 'grid']
  ],
  staff: [
    ['我的排班', '发布、加号与停诊', 'calendar'],
    ['门诊叫号', '候诊队列与过号处理', 'list'],
    ['报告审核', '审核与发布检查报告', 'book']
  ],
  admin: [
    ['科室管理', '科室资料与门诊位置', 'grid'],
    ['医生管理', '医生资料与所属科室', 'list'],
    ['号源配置', '时段模板与放号规则', 'calendar']
  ]
}

const triageRules = [
  [2, ['咽痛', '低热', '发热', '发烧', '咳嗽', '喉咙痛', '嗓子疼', '流鼻涕', '咳痰'], '可先咨询呼吸道相关不适'],
  [1, ['心悸', '心慌', '心跳', '血压'], '可咨询心率及血压相关问题'],
  [3, ['腹痛', '肚子疼', '腹泻', '胃痛', '胃疼', '胃胀', '反酸', '恶心'], '可咨询胃肠道相关不适'],
  [4, ['膝盖痛', '关节痛', '腰痛', '扭伤', '膝痛', '膝盖疼', '肩痛', '腰疼'], '可咨询骨关节或运动损伤问题'],
  [5, ['眼干', '眼睛干', '眼痛', '眼睛疼', '眼痒', '视力', '眼红'], '可咨询眼部不适或视力变化']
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
    pending: null, busy: false, saving: false, notice: '', error: ''
  }
}
