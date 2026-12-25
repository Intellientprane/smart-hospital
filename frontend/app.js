const { createApp } = Vue
const themes = [
  { id: 'jade', name: '标准版' },
  { id: 'sketch', name: '手绘版' },
  { id: 'simple', name: '简约版' }
]
const entryKey = 'hospital.entry'

// 新标签页可能复制打开方的 sessionStorage，仅刷新时才恢复选择阶段。
function initialEntry() {
  try {
    const navigation = performance.getEntriesByType('navigation')[0]
    if (navigation?.type === 'reload' && sessionStorage.getItem(entryKey) === 'accounts') return 'accounts'
  } catch {
    // 存储不可用时仍可在当前页面完成演示。
  }
  return 'welcome'
}

const themeKey = 'hospital.theme'

function initialTheme() {
  const theme = new URLSearchParams(location.search).get('theme')
  if (themes.some(item => item.id === theme)) return theme
  try {
    const saved = localStorage.getItem(themeKey)
    return themes.some(item => item.id === saved) ? saved : 'jade'
  } catch {
    return 'jade'
  }
}

async function request(path, options = {}) {
  const response = await fetch('/api' + path, { cache: 'no-store', ...options })
  if (response.status === 401) location.reload()
  if (!response.ok) {
    const detail = await response.json().catch(() => ({}))
    throw new Error(detail.message || '门诊服务暂时不可用')
  }
  if (response.status === 200) {
    // 后端可能返回 200 但无正文（如患者当天没有就诊单），空响应按 null 处理，避免 JSON 解析报错。
    const text = await response.text()
    return text ? JSON.parse(text) : null
  }
}

const app = createApp({
  mixins: [phaseMixin],
  data() {
    return {
      themes, theme: initialTheme(), themeOpen: false, entryView: 'pending',
      roles, services, accounts: [], user: null, connecting: false, loginKey: undefined, sessionError: '',
      logoutView: 'welcome',
      version: 0, ...visitState()
    }
  },
  computed: {
    welcoming() {
      return !this.user && this.entryView === 'welcome'
    },
    patientName() {
      return this.proxyId ? this.accounts.find(a=>a.role==='patient' && a.id===this.proxyId)?.name : this.user?.name
    },
    bookingPage() {
      return this.page === 'booking' || this.history
    },
    assetPrefix() {
      return this.theme === 'sketch' ? 'sketch-' : ''
    },
    simple() {
      return this.theme === 'simple'
    },
    themeLabel() {
      return '切换主题，当前为' + this.themes.find(item => item.id === this.theme).name
    },
    matches() {
      const query = this.query.trim()
      const departments = this.departments.map(d => ({ name: d.name, department: d }))
      if (!query) return departments
      return [...departments, ...this.directory].filter(item => item.name.includes(query))
    },
    dates() {
      return [...new Set(this.slots.map(slot => slot.date))]
    },
    dailyRemaining() {
      const totals = Object.fromEntries(this.dates.map(day => [day, 0]))
      for (const slot of this.slots) {
        if (!this.doctorName || slot.name === this.doctorName) totals[slot.date] += slot.remaining
      }
      return totals
    },
    doctors() {
      const doctors = new Map()
      for (const slot of this.slots) {
        if (slot.date !== this.date || (this.availableOnly && slot.remaining <= 0)) continue
        if (!doctors.has(slot.doctorId)) {
          doctors.set(slot.doctorId, {
            id: slot.doctorId, name: slot.name, title: slot.title,
            specialty: slot.specialty, slots: []
          })
        }
        doctors.get(slot.doctorId).slots.push(slot)
      }
      return [...doctors.values()].filter(doctor =>
        !this.doctorName || this.doctorName === doctor.name)
    },
    bill() {
      return this.bills.find(b => b.visitOrderId === this.selectedVisitId) || this.bills[0]
    },
    queue() {
      return this.queues.find(q => q.visitOrderId === this.selectedVisitId) || this.queues[0]
    },
    reportDepartments() {
      return [...new Set(this.reports.map(r => r.department))]
    },
    filteredReports() {
      const { keyword, department, date, status } = this.reportFilters
      return this.reports.filter(r =>
        (!keyword || r.examName.includes(keyword.trim())) &&
        (!department || r.department === department) &&
        (!date || r.reportDate === date) &&
        (!status || (status === 'published') === (r.status === 'PUBLISHED')))
    },
    publishedReports() {
      return this.reports.filter(report => report.status === 'PUBLISHED')
    }
  },
  watch: {
    theme: {
      immediate: true,
      handler(theme) {
        // 第 6 天修复：挂载根节点上的 :data-skin 不会由 Vue 求值，三主题的样式覆盖一直未命中；
        // 统一写到 <html> 上，使 portal.css 的 [data-skin="sketch"/"simple"] 选择器生效。
        document.documentElement.dataset.skin = theme
        for (const style of document.querySelectorAll('link[data-theme]')) {
          style.media = style.dataset.theme === theme ? 'all' : 'not all'
        }
      }
    }
  },
  mounted() {
    this.session()
    if ('BroadcastChannel' in window) {
      this.channel = new BroadcastChannel('hospital.session')
      this.channel.onmessage = () => location.reload()
    }
  },
  methods: {
    setEntry(view) {
      this.entryView = view
      try {
        if (view === 'accounts') sessionStorage.setItem(entryKey, view)
        else sessionStorage.removeItem(entryKey)
      } catch {
        // 不依赖浏览器存储完成视图切换。
      }
    },
    moveWelcomeModel(event) {
      const model = this.$refs.welcomeModel
      if (!model || event.pointerType !== 'mouse' || matchMedia('(prefers-reduced-motion: reduce)').matches) return
      const area = event.currentTarget.getBoundingClientRect()
      model.style.setProperty('--model-x', ((event.clientX - area.left) / area.width - .5) * 16 + 'px')
      model.style.setProperty('--model-y', ((event.clientY - area.top) / area.height - .5) * 16 + 'px')
    },
    resetWelcomeModel() {
      this.$refs.welcomeModel?.style.removeProperty('--model-x')
      this.$refs.welcomeModel?.style.removeProperty('--model-y')
    },
    async changeEntry(view) {
      if (this.connecting || this.user) return
      this.sessionError = ''
      this.setEntry(view)
      await this.$nextTick()
      window.scrollTo(0, 0)
      const target = view === 'accounts' ? this.$refs.accountsTitle : this.$refs.startDemo
      target?.focus({ preventScroll: true })
    },
    async session(key, logoutView = 'welcome') {
      if (this.connecting) return
      this.logoutView = logoutView
      this.loginKey = key
      this.connecting = true
      this.sessionError = ''
      try {
        const logout = key === null
        const data = await request('/session', logout ? { method: 'DELETE' } : key ? {
          method: 'POST', headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ key })
        } : {})
        this.version++
        document.querySelectorAll('dialog[open]').forEach(dialog => dialog.close())
        Object.assign(this, visitState())
        this.loginKey = undefined
        this.accounts = data?.accounts || this.accounts
        this.user = data?.current || null
        if (logout) this.setEntry(logoutView)
        else this.setEntry(this.user ? 'welcome' : initialEntry())
        this.policy = data?.policy || null
        this.proxyId = null
        this.delegated = []
        this.settingsOpen = false
        this.refreshHome()
        this.businessDate = data?.businessDate || ''
        this.realDate = data?.realDate || ''
        this.demoDateAdvanced = !!data?.demoDateAdvanced
        if (key !== undefined) this.channel?.postMessage('changed')
        await this.$nextTick()
        window.scrollTo(0, 0)
        if (logout) (this.$refs.accountsTitle || this.$refs.startDemo)?.focus({ preventScroll: true })
      } catch {
        this.sessionError = '无法确认身份，请检查本机服务后重试。'
      } finally {
        this.connecting = false
      }
    },
    authHeaders(extra = {}) {
      const acting = this.proxyId ? { 'X-Act-For': String(this.proxyId) } : {}
      return { 'X-Demo-Account': this.user?.key || '', ...acting, ...extra }
    },
    jsonHeaders() {
      return this.authHeaders({ 'Content-Type': 'application/json' })
    },
    num(value) {
      return value === '' || value === null || value === undefined ? null : Number(value)
    },
    errorText(error, fallback) {
      return error instanceof TypeError ? '连接中断，请检查本机服务后重试。' : (error?.message || fallback)
    },
    // 只记录跨页面入口。页内标签和原生对话框不经过这里。
    rememberPage(trigger) {
      const { page, department, date, query, doctorName, availableOnly, selectedVisitId } = this
      this.trail.push({ page, scroll: window.scrollY, trigger, selectedVisitId,
        booking: this.bookingPage ? { department, date, query, doctorName, availableOnly } : null })
    },
    async goBack() {
      if (!this.user) return this.changeEntry('welcome')
      // 返回身份选择时同步结束服务端会话，避免刷新后又回到角色首页。
      if (this.page === 'home') return this.session(null, 'accounts')
      const source = this.trail.pop()
      if (!source || !this.canVisit(source.page)) return this.navigate('home')
      if (this.page === 'report' && this.reportDetail) {
        // 保留已挂载的列表和对比结果，避免二次请求重置选择。
        this.reportDetail = null
      } else {
        await this.navigate(source.page, null, source)
      }
      await this.$nextTick()
      if (this.page !== source.page) return
      source.trigger?.focus({ preventScroll: true })
      window.scrollTo(0, source.scroll)
    },
    async navigate(page, department = null, source = null) {
      if (page !== 'home' && !this.canVisit(page)) return alert('当前岗位或授权范围未开放该功能。')
      if (page === 'family') {
        this.settingsOpen = true
        this.$refs.settings.showModal()
        return
      }
      if (page === 'home') this.trail = []
      else if (source) this.selectedVisitId = source.selectedVisitId
      else if (this.page !== 'home' && this.page !== page) this.rememberPage()
      if (this.proxyId && page==='home') {
        this.proxyId = null
        this.delegated = []
        this.records = []
        this.bills = []
        this.selectedVisitId = null
      }
      if (page === 'home') this.refreshHome()
      this.version++
      this.page = page
      this.history = page === 'history'
      this.notice = this.error = ''
      this.busy = this.searching = this.availableOnly = false
      this.query = this.doctorName = ''
      this.pending = null
      this.suspendTarget = null
      this.rescheduleRecord = null
      this.rescheduleSlots = []
      this.rescheduleError = ''
      window.scrollTo(0, 0)
      if (this.bookingPage) {
        this.department = department
        this.slots = []
        if (source?.booking) Object.assign(this, source.booking)
        await this.reload()
      } else if (page === 'triage') {
        if (!this.departments.length) this.reload()
      } else if (page === 'staff-schedule') {
        this.staffShifts = []
        this.loadStaff()
      } else if (page === 'admin-departments') {
        this.deptForm = { id: null, name: '', location: '' }
        this.adminDepts = []
        this.loadAdminDepartments()
      } else if (page === 'admin-doctors') {
        this.doctorForm = { id: null, departmentId: null, name: '', title: '', specialty: '' }
        this.adminDoctors = []
        this.loadAdminDoctors()
      } else if (page === 'admin-config') {
        this.configTab = 'rule'
        this.rule = null
        this.adminShifts = []
        this.templates = []
        this.resetTemplateForm()
        this.loadAdminConfig()
      } else if (page === 'payment') {
        this.bills = []
        this.paymentMode = 'idle'
        this.payNotice = this.payError = ''
        await this.loadBill()
      } else if (page === 'queue') {
        this.queues = []
        this.queueMode = 'idle'
        this.queueNotice = this.queueError = ''
        await this.loadQueue()
      } else if (page === 'staff-queue') {
        this.staffQueue = null
        this.loadStaffQueue()
      } else if (page === 'report') {
        this.reports = []
        this.resetReportFilters()
        this.compareBusy = false
        this.reportDetailBusy = false
        this.reportDetail = null
        this.comparison = null
        this.compareLeft = this.compareRight = ''
        this.reportsError = this.reportDetailError = this.compareError = ''
        this.loadReports()
      } else if (page === 'staff-report') {
        this.staffReports = null
        this.reviewReasons = {}
        this.reviewNotice = this.reviewError = ''
        this.loadStaffReports()
      } else if (page === 'demo-date') {
        this.demoDate = null
        this.loadDemoDate()
      } else if (source && page === 'messages') {
        await this.$nextTick()
        await this.$refs.phasePanel?.initialLoad
      }
    },
    triage() {
      this.suggestions = []
      this.feedback = ''
      if (!this.symptom.trim()) {
        this.feedback = '请先描述主要不适和持续时间。'
      } else if (/呼吸困难|胸痛|意识不清|昏迷|大出血/.test(this.symptom)) {
        this.feedback = '如有紧急情况，请立即拨打 120 或前往急诊。'
      } else {
        this.suggestions = recommend(this.symptom, this.departments)
        if (!this.suggestions.length) this.feedback = '暂未匹配到一期已开放的科室（心血管内科、呼吸内科、消化内科、骨科、眼科、儿科），请补充不适部位和具体症状，或咨询人工导诊。'
      }
    },
    closeThemes() {
      this.themeOpen = false
      this.$refs.themeButton.focus({ preventScroll: true })
    },
    selectTheme(theme) {
      this.closeThemes()
      if (theme === this.theme) return
      const apply = () => {
        this.theme = theme
        return this.$nextTick()
      }
      if (document.startViewTransition && !matchMedia('(prefers-reduced-motion: reduce)').matches) {
        document.startViewTransition(apply)
      } else {
        apply()
      }
      try {
        localStorage.setItem(themeKey, theme)
      } catch {
        // 浏览器禁止存储时，仍允许在本页切换。
      }
      // 兼容带主题参数的旧预览链接，刷新时沿用当前选择。
      const url = new URL(location.href)
      if (url.searchParams.has('theme')) {
        url.searchParams.set('theme', theme)
        window.history.replaceState(window.history.state, '', url)
      }
    },
    async openSearch() {
      this.highlighted = -1
      this.searching = true
      if (this.directory.length || this.directoryBusy || !this.departments.length) return
      this.directoryBusy = true
      this.searchError = false
      try {
        const groups = await Promise.all(this.departments.map(async department => {
          const slots = await request('/departments/' + department.id + '/slots')
          const names = new Set(slots.filter(slot => !slot.suspended).map(slot => slot.name))
          return [...names].map(name => ({ name, department }))
        }))
        this.directory = groups.flat()
      } catch {
        this.searchError = true
      } finally {
        this.directoryBusy = false
      }
    },
    moveResult(step) {
      if (!this.searching) this.openSearch()
      const count = this.matches.length
      if (!count) return
      this.highlighted = this.highlighted < 0 ? (step === 1 ? 0 : count - 1)
        : (this.highlighted + step + count) % count
      this.$nextTick(() => this.$refs.results?.children[this.highlighted]?.scrollIntoView({ block: 'nearest' }))
    },
    search() {
      if ((this.query.trim() || this.highlighted >= 0) && this.matches.length) {
        this.chooseResult(this.matches[this.highlighted] || this.matches[0])
      } else {
        this.$refs.search.focus()
        this.openSearch()
      }
    },
    chooseResult(item) {
      this.searching = false
      this.query = ''
      this.$refs.search.blur()
      this.selectDepartment(item.department, item.name === item.department.name ? '' : item.name)
    },
    closeSearch(event) {
      if (!event.currentTarget.contains(event.relatedTarget)) {
        this.searching = false
        this.highlighted = -1
      }
    },
    weekday(day) {
      return new Date(day + 'T12:00:00').toLocaleDateString('zh-CN', { weekday: 'short' })
    },
    visitDay(day) {
      const [, month, date] = day.split('-')
      return Number(month) + '月' + Number(date) + '日 ' + this.weekday(day)
    },
    periodName(period) {
      return period === 'AM' ? '上午' : '下午'
    },
    shiftStatusName(status) {
      return { DRAFT: '待发布', OPEN: '已发布', SUSPENDED: '已停诊' }[status] || status
    },
    shiftStatusClass(status) {
      return { DRAFT: 'draft', OPEN: 'open', SUSPENDED: 'suspended' }[status] || ''
    },
    recordStatus(item) {
      if (item.cancelled) return '已取消'
      if (item.suspended) return '门诊停诊'
      return item.canReschedule ? '已预约' : '已到就诊日'
    },
    changeView(history) {
      if (!this.canVisit(history ? 'history' : 'booking')) return alert('当前权限不包含此功能')
      this.page = history ? 'history' : 'booking'
      this.history = history
      this.query = ''
      this.searching = false
      this.doctorName = ''
      this.notice = ''
      this.error = ''
      this.reload()
    },
    selectDepartment(department, doctorName = '') {
      this.availableOnly = false
      this.reload(department, doctorName)
    },
    async reload(department = this.department, doctorName = this.doctorName) {
      const version = ++this.version
      this.busy = true
      this.error = ''
      try {
        if (this.history) {
          const records = await request('/appointments', { headers: this.authHeaders() })
          if (version === this.version) this.records = records
          return
        }
        if (!department) {
          const departments = await request('/departments')
          if (version !== this.version) return
          this.departments = departments
          this.directory = []
          if (this.page === 'triage') return
          department = departments[0]
        }
        const slots = await request('/departments/' + department.id + '/slots')
        if (version !== this.version) return
        this.department = department
        this.doctorName = doctorName
        this.slots = slots
        if (!this.dates.includes(this.date)) this.date = this.dates[0]
      } catch (error) {
        if (version !== this.version) return
        if (this.history) this.records = []
        this.error = '读取失败，请检查本机服务。'
      } finally {
        if (version === this.version) this.busy = false
      }
    },
    async confirmAction(item) {
      this.pending = item
      await this.$nextTick()
      this.$refs.dialog.showModal()
    },
    async submit() {
      if (this.saving) return
      this.saving = true
      this.notice = ''
      let failure = ''
      const headers = this.authHeaders()
      try {
        if (this.history) {
          const refund = this.pending.suspended
          await request('/appointments/' + this.pending.id, { method: 'DELETE', headers })
          this.notice = refund ? '已退号，原停诊预约不再占用号源。' : '已取消预约，号源已释放。'
        } else {
          const { doctorId, date, period } = this.pending
          await request('/appointments', {
            method: 'POST',
            headers: { ...headers, 'Content-Type': 'application/json' },
            body: JSON.stringify({ doctorId, date, period })
          })
          this.history = true
          this.page = 'history'
          this.notice = '预约成功，请按预约时段到院就诊。'
          if (!this.canVisit('history')) {
            this.page = 'booking'
            this.history = false
          }
        }
      } catch (error) {
        failure = error instanceof TypeError ? '连接中断，请查看我的预约确认结果。' : error.message
      } finally {
        this.$refs.dialog.close()
        this.saving = false
      }
      await this.reload()
      if (failure) this.error = failure
    },
    async openReschedule(item) {
      if (this.rescheduleBusy || this.saving) return
      this.rescheduleRecord = item
      this.rescheduleSlots = []
      this.rescheduleError = ''
      await this.$nextTick()
      this.$refs.rescheduleDialog.showModal()
      this.rescheduleBusy = true
      try {
        const slots = await request('/departments/' + item.departmentId + '/slots')
        if (this.rescheduleRecord !== item) return
        this.rescheduleSlots = slots.filter(slot => !slot.suspended && slot.remaining > 0 &&
          !(slot.doctorId === item.doctorId && slot.date === item.date && slot.period === item.period))
      } catch (error) {
        if (this.rescheduleRecord === item) this.rescheduleError = this.errorText(error, '读取可改约号源失败，请重试。')
      } finally {
        this.rescheduleBusy = false
      }
    },
    closeReschedule() {
      if (this.saving) return
      this.$refs.rescheduleDialog.close()
      this.rescheduleRecord = null
    },
    async chooseReschedule(slot) {
      const record = this.rescheduleRecord
      if (this.saving || !record) return
      this.saving = true
      this.notice = ''
      this.rescheduleError = ''
      let moved = false
      try {
        await request('/appointments/' + record.id + '/reschedule', {
          method: 'POST',
          headers: this.jsonHeaders(),
          body: JSON.stringify({ doctorId: slot.doctorId, date: slot.date, period: slot.period })
        })
        this.notice = '改约成功：' + slot.name + ' ' + this.visitDay(slot.date) + ' ' + this.periodName(slot.period) + '，原预约编号 ' + record.id + ' 保留。'
        moved = true
      } catch (error) {
        this.rescheduleError = this.errorText(error, '连接中断，请刷新“我的预约”确认结果。')
      } finally {
        this.saving = false
      }
      if (moved) {
        this.$refs.rescheduleDialog.close()
        this.rescheduleRecord = null
        await this.reload()
      }
    },
    // ----- 医护：我的排班 -----
    async loadStaff() {
      const version = ++this.version
      this.staffBusy = true
      this.error = ''
      try {
        const data = await request('/staff/schedules', { headers: this.authHeaders() })
        if (version === this.version) this.staffShifts = data
      } catch (error) {
        if (version === this.version) this.error = this.errorText(error, '读取排班失败，请检查本机服务。')
      } finally {
        if (version === this.version) this.staffBusy = false
      }
    },
    async staffAction(shift, action, body, success) {
      if (this.saving) return
      this.saving = true
      this.notice = ''
      this.error = ''
      let ok = false
      try {
        await request('/staff/schedules/' + shift.id + '/' + action, {
          method: 'POST',
          headers: body ? this.jsonHeaders() : this.authHeaders(),
          body: body ? JSON.stringify(body) : undefined
        })
        this.notice = success
        ok = true
      } catch (error) {
        this.error = this.errorText(error, '操作失败，请刷新排班后重试。')
      } finally {
        this.saving = false
      }
      if (ok) await this.loadStaff()
    },
    publishShift(shift) {
      this.staffAction(shift, 'publish', null, '已发布 ' + this.visitDay(shift.date) + ' ' + this.periodName(shift.period) + ' 班次，患者端可预约。')
    },
    addSlot(shift) {
      this.staffAction(shift, 'add', { count: 1 }, this.visitDay(shift.date) + ' ' + this.periodName(shift.period) + ' 已加 1 号，患者端余量同步为 ' + (shift.remaining + 1) + '。')
    },
    async askSuspend(shift) {
      this.suspendTarget = shift
      await this.$nextTick()
      this.$refs.suspendDialog.showModal()
    },
    async confirmSuspend() {
      const shift = this.suspendTarget
      if (!shift || this.saving) return
      this.saving = true
      this.notice = ''
      this.error = ''
      let ok = false
      try {
        await request('/staff/schedules/' + shift.id + '/suspend', { method: 'POST', headers: this.authHeaders() })
        this.notice = shift.booked
          ? '已停诊：' + shift.booked + ' 笔已预约保留并标记“门诊停诊”，患者可改约或退号。'
          : '已停诊：患者端不再开放该班次。'
        ok = true
      } catch (error) {
        this.error = this.errorText(error, '操作失败，请刷新排班后重试。')
      } finally {
        this.$refs.suspendDialog.close()
        this.suspendTarget = null
        this.saving = false
      }
      if (ok) await this.loadStaff()
    },
    // ----- 管理员：科室管理 -----
    async loadAdminDepartments() {
      const version = ++this.version
      this.adminBusy = true
      this.error = ''
      try {
        const data = await request('/admin/departments', { headers: this.authHeaders() })
        if (version === this.version) this.adminDepts = data
      } catch (error) {
        if (version === this.version) this.error = this.errorText(error, '读取科室失败，请检查本机服务。')
      } finally {
        if (version === this.version) this.adminBusy = false
      }
    },
    editDepartment(d) {
      this.deptForm = { id: d.id, name: d.name, location: d.location }
      window.scrollTo({ top: 0, behavior: 'smooth' })
    },
    resetDeptForm() {
      this.deptForm = { id: null, name: '', location: '' }
    },
    async saveDepartment() {
      if (this.saving) return
      this.saving = true
      this.notice = ''
      this.error = ''
      let ok = false
      const editing = this.deptForm.id
      try {
        await request(editing ? '/admin/departments/' + editing : '/admin/departments', {
          method: editing ? 'PUT' : 'POST',
          headers: this.jsonHeaders(),
          body: JSON.stringify({ name: this.deptForm.name, location: this.deptForm.location })
        })
        this.notice = editing ? '科室 #' + editing + ' 已更新，挂号页与导诊同步生效。' : '已新增科室「' + this.deptForm.name + '」。'
        this.resetDeptForm()
        ok = true
      } catch (error) {
        this.error = this.errorText(error, '保存失败，请重试。')
      } finally {
        this.saving = false
      }
      if (ok) await this.loadAdminDepartments()
    },
    async removeDepartment(d) {
      if (this.saving) return
      this.saving = true
      this.notice = ''
      this.error = ''
      let ok = false
      try {
        await request('/admin/departments/' + d.id, { method: 'DELETE', headers: this.authHeaders() })
        this.notice = '已删除科室「' + d.name + '」。'
        if (this.deptForm.id === d.id) this.resetDeptForm()
        ok = true
      } catch (error) {
        this.error = this.errorText(error, '删除失败，请重试。')
      } finally {
        this.saving = false
      }
      if (ok) await this.loadAdminDepartments()
    },
    // ----- 管理员：医生管理 -----
    async loadAdminDoctors() {
      const version = ++this.version
      this.adminBusy = true
      this.error = ''
      try {
        const [doctors, depts] = await Promise.all([
          request('/admin/doctors', { headers: this.authHeaders() }),
          request('/admin/departments', { headers: this.authHeaders() })
        ])
        if (version !== this.version) return
        this.adminDoctors = doctors
        this.adminDepts = depts
      } catch (error) {
        if (version === this.version) this.error = this.errorText(error, '读取医生列表失败，请检查本机服务。')
      } finally {
        if (version === this.version) this.adminBusy = false
      }
    },
    editDoctor(d) {
      this.doctorForm = {
        id: d.id, departmentId: d.departmentId, name: d.name, title: d.title, specialty: d.specialty
      }
      window.scrollTo({ top: 0, behavior: 'smooth' })
    },
    resetDoctorForm() {
      this.doctorForm = { id: null, departmentId: null, name: '', title: '', specialty: '' }
    },
    async saveDoctor() {
      if (this.saving) return
      this.saving = true
      this.notice = ''
      this.error = ''
      let ok = false
      const editing = this.doctorForm.id
      const payload = {
        departmentId: this.doctorForm.departmentId,
        name: this.doctorForm.name,
        title: this.doctorForm.title,
        specialty: this.doctorForm.specialty
      }
      try {
        await request(editing ? '/admin/doctors/' + editing : '/admin/doctors', {
          method: editing ? 'PUT' : 'POST',
          headers: this.jsonHeaders(),
          body: JSON.stringify(payload)
        })
        this.notice = editing ? '医生 #' + editing + ' 资料已更新。' : '已新增医生「' + payload.name + '」，生成并发布其班次后患者可见。'
        this.resetDoctorForm()
        ok = true
      } catch (error) {
        this.error = this.errorText(error, '保存失败，请重试。')
      } finally {
        this.saving = false
      }
      if (ok) await this.loadAdminDoctors()
    },
    async clearDoctorSchedules(d) {
      if (this.saving) return
      this.saving = true
      this.notice = ''
      this.error = ''
      let ok = false
      try {
        const result = await request('/admin/doctors/' + d.id + '/clear-schedules', {
          method: 'POST', headers: this.authHeaders()
        })
        this.notice = '已取消医生「' + d.name + '」的 ' + result.deleted + ' 条排班，现在可以删除该医生。'
        ok = true
      } catch (error) {
        this.error = this.errorText(error, '取消排班失败，请重试。')
      } finally {
        this.saving = false
      }
      if (ok) await this.loadAdminDoctors()
    },
    async removeDoctor(d) {
      if (this.saving) return
      this.saving = true
      this.notice = ''
      this.error = ''
      let ok = false
      try {
        await request('/admin/doctors/' + d.id, { method: 'DELETE', headers: this.authHeaders() })
        this.notice = '已删除医生「' + d.name + '」。'
        if (this.doctorForm.id === d.id) this.resetDoctorForm()
        ok = true
      } catch (error) {
        this.error = this.errorText(error, '删除失败，请重试。')
      } finally {
        this.saving = false
      }
      if (ok) await this.loadAdminDoctors()
    },
    // ----- 管理员：号源配置 -----
    async loadAdminConfig() {
      const version = ++this.version
      this.adminBusy = true
      this.error = ''
      try {
        const [templates, rule, shifts] = await Promise.all([
          request('/admin/templates', { headers: this.authHeaders() }),
          request('/admin/rules', { headers: this.authHeaders() }),
          request('/admin/schedules', { headers: this.authHeaders() })
        ])
        if (version !== this.version) return
        this.templates = templates
        this.rule = rule
        this.ruleForm = {
          horizonDays: rule.horizonDays, defaultCapacity: rule.defaultCapacity, maxAddPerShift: rule.maxAddPerShift
        }
        this.adminShifts = shifts.map(shift => ({ ...shift, editCapacity: shift.capacity }))
      } catch (error) {
        if (version === this.version) this.error = this.errorText(error, '读取号源配置失败，请检查本机服务。')
      } finally {
        if (version === this.version) this.adminBusy = false
      }
    },
    async saveRule() {
      if (this.saving) return
      this.saving = true
      this.notice = ''
      this.error = ''
      let ok = false
      try {
        await request('/admin/rules', {
          method: 'PUT',
          headers: this.jsonHeaders(),
          body: JSON.stringify({
            horizonDays: this.num(this.ruleForm.horizonDays),
            defaultCapacity: this.num(this.ruleForm.defaultCapacity),
            maxAddPerShift: this.num(this.ruleForm.maxAddPerShift)
          })
        })
        this.notice = '放号规则已保存，新的查询与生成按此规则执行。'
        ok = true
      } catch (error) {
        this.error = this.errorText(error, '保存失败，请重试。')
      } finally {
        this.saving = false
      }
      if (ok) await this.loadAdminConfig()
    },
    editTemplate(t) {
      this.templateForm = {
        id: t.id, name: t.name, period: t.period, startTime: t.startTime,
        endTime: t.endTime, capacity: t.capacity, enabled: t.enabled
      }
      window.scrollTo({ top: 0, behavior: 'smooth' })
    },
    resetTemplateForm() {
      this.templateForm = {
        id: null, name: '', period: 'AM', startTime: '08:00', endTime: '12:00', capacity: '', enabled: true
      }
    },
    async saveTemplate() {
      if (this.saving) return
      this.saving = true
      this.notice = ''
      this.error = ''
      let ok = false
      const editing = this.templateForm.id
      const f = this.templateForm
      try {
        await request(editing ? '/admin/templates/' + editing : '/admin/templates', {
          method: editing ? 'PUT' : 'POST',
          headers: this.jsonHeaders(),
          body: JSON.stringify({
            name: f.name, period: f.period, startTime: f.startTime, endTime: f.endTime,
            capacity: this.num(f.capacity), enabled: !!f.enabled
          })
        })
        this.notice = editing
          ? '模板 #' + editing + ' 已更新；只影响之后新生成的班次，已生成班次号量不变。'
          : '已新增模板「' + f.name + '」。'
        this.resetTemplateForm()
        ok = true
      } catch (error) {
        this.error = this.errorText(error, '保存失败，请重试。')
      } finally {
        this.saving = false
      }
      if (ok) await this.loadAdminConfig()
    },
    async removeTemplate(t) {
      if (this.saving) return
      this.saving = true
      this.notice = ''
      this.error = ''
      let ok = false
      try {
        await request('/admin/templates/' + t.id, { method: 'DELETE', headers: this.authHeaders() })
        this.notice = '已删除模板「' + t.name + '」。'
        if (this.templateForm.id === t.id) this.resetTemplateForm()
        ok = true
      } catch (error) {
        this.error = this.errorText(error, '删除失败，请重试。')
      } finally {
        this.saving = false
      }
      if (ok) await this.loadAdminConfig()
    },
    async generateShifts() {
      if (this.saving) return
      this.saving = true
      this.notice = ''
      this.error = ''
      let ok = false
      try {
        const result = await request('/admin/schedules/generate', { method: 'POST', headers: this.authHeaders() })
        this.notice = result.created
          ? '已生成 ' + result.created + ' 个待发布班次（未来 ' + result.horizonDays + ' 天），已有 ' + result.skipped + ' 个班次保持不变。发布后患者可见。'
          : '没有新增班次：未来 ' + result.horizonDays + ' 天的 ' + result.skipped + ' 个班次均已存在，保持不变，未叠加号量。'
        ok = true
      } catch (error) {
        this.error = this.errorText(error, '生成失败，请重试。')
      } finally {
        this.saving = false
      }
      if (ok) await this.loadAdminConfig()
    },
    async saveShiftCapacity(s) {
      if (this.saving) return
      this.saving = true
      this.notice = ''
      this.error = ''
      let ok = false
      try {
        await request('/admin/schedules/' + s.id + '/capacity', {
          method: 'PUT',
          headers: this.jsonHeaders(),
          body: JSON.stringify({ capacity: this.num(s.editCapacity) })
        })
        this.notice = this.visitDay(s.date) + ' ' + this.periodName(s.period) + ' ' + s.doctorName + ' 号量已更新，患者端余量同步。'
        ok = true
      } catch (error) {
        this.error = this.errorText(error, '保存失败，请重试。')
      } finally {
        this.saving = false
      }
      if (ok) await this.loadAdminConfig()
    },
    async adminPublish(s) {
      if (this.saving) return
      this.saving = true
      this.notice = ''
      this.error = ''
      let ok = false
      try {
        await request('/admin/schedules/' + s.id + '/publish', { method: 'POST', headers: this.authHeaders() })
        this.notice = '已发布 ' + this.visitDay(s.date) + ' ' + this.periodName(s.period) + ' ' + s.doctorName + ' 班次，患者端可见。'
        ok = true
      } catch (error) {
        this.error = this.errorText(error, '发布失败，请重试。')
      } finally {
        this.saving = false
      }
      if (ok) await this.loadAdminConfig()
    },
    // ----- 患者：门诊缴费 -----
    money(cents) {
      if (cents === null || cents === undefined) return '—'
      return '¥' + (cents / 100).toFixed(2)
    },
    payStatus(status) {
      return { PENDING: '待支付', PAYING: '支付中', PAID: '已支付', FAILED: '支付失败', TIMEOUT: '超时未付' }[status] || status || '待缴费'
    },
    selectVisit(id) {
      this.selectedVisitId = id
      this.payNotice = this.payError = this.queueNotice = this.queueError = ''
      this.paymentMode = this.queueMode = 'idle'
    },
    async loadBill() {
      const version = ++this.version
      this.payBusy = true
      this.payError = ''
      try {
        const bills = await request('/payments/bills', { headers: this.authHeaders() })
        if (version === this.version) {
          this.bills = bills
          this.selectedVisitId = this.bill?.visitOrderId ?? null
        }
      } catch (error) {
        if (version === this.version) {
          this.bills = []
          this.payError = this.errorText(error, '读取费用明细失败，请检查本机服务。')
        }
      } finally {
        if (version === this.version) this.payBusy = false
      }
    },
    async createBill() {
      if (this.payBusy || !this.bill) return
      this.payBusy = true
      this.payNotice = this.payError = ''
      const version = this.version
      try {
        const bill = await request('/payments/orders', {
          method: 'POST', headers: this.jsonHeaders(),
          body: JSON.stringify({ visitOrderId: this.bill.visitOrderId })
        })
        if (version !== this.version) return
        this.bills = this.bills.map(b => b.visitOrderId === bill.visitOrderId ? bill : b)
        this.paymentMode = 'pay'
        this.payNotice = '已创建模拟缴费单，支付结果以平台回调为准。'
      } catch (error) {
        if (version !== this.version) return
        this.payError = this.errorText(error, '创建缴费单失败，请重试。')
      } finally {
        if (version === this.version) this.payBusy = false
      }
    },
    async simulatePay(outcome) {
      if (this.payBusy || !this.bill?.orderId) return
      if ((this.proxyId || this.large) && !confirm('确认为' + this.patientName + '办理缴费 ' + this.money(this.bill.self) + '？')) return
      this.payBusy = true
      this.payNotice = this.payError = ''
      const version = this.version
      try {
        const result = await request('/payments/orders/' + this.bill.orderId + '/pay', {
          method: 'POST', headers: this.jsonHeaders(),
          body: JSON.stringify({ outcome })
        })
        if (version !== this.version) return
        this.paymentMode = outcome === 'TIMEOUT' ? 'timeout' : 'done'
        this.payNotice = result.message + (result.enqueued ? ' 检查项目已入队 ' + result.enqueued + ' 项。' : '')
        if (result.duplicate) this.payNotice = result.message
      } catch (error) {
        if (version !== this.version) return
        this.payError = this.errorText(error, '支付处理失败，请刷新后确认订单状态。')
      } finally {
        if (version === this.version) await this.loadBill()
      }
    },
    async sendCallback(result) {
      if (this.payBusy || !this.bill?.orderId || !this.bill?.idemKey) return
      this.payBusy = true
      this.payNotice = this.payError = ''
      const idemKey = this.bill.idemKey + ':' + result
      const version = this.version
      try {
        const feedback = await request('/payments/callbacks', {
          method: 'POST', headers: this.jsonHeaders(),
          body: JSON.stringify({ orderId: this.bill.orderId, idemKey, result })
        })
        if (version !== this.version) return
        this.payNotice = feedback.message + (feedback.enqueued ? ' 检查项目已入队 ' + feedback.enqueued + ' 项。' : '')
        this.paymentMode = result === 'SUCCESS' ? 'done' : result === 'TIMEOUT' ? 'timeout' : 'pay'
      } catch (error) {
        if (version !== this.version) return
        this.payError = this.errorText(error, '回调模拟失败，请重试。')
      } finally {
        if (version === this.version) await this.loadBill()
      }
    },
    async reconcilePay() {
      if (this.payBusy) return
      this.payBusy = true
      this.payNotice = this.payError = ''
      const version = this.version
      try {
        const result = await request('/payments/reconcile', { method: 'POST', headers: this.authHeaders() })
        if (version !== this.version) return
        this.payNotice = result.timedOut
          ? '定时任务已核对：' + result.timedOut + ' 笔超时订单确认为未支付，无成功记录。'
          : '定时任务已核对：当前无超时订单。'
      } catch (error) {
        if (version !== this.version) return
        this.payError = this.errorText(error, '核对失败，请重试。')
      } finally {
        if (version === this.version) await this.loadBill()
      }
    },
    // ----- 患者：签到与候诊 -----
    queueStatus(status) {
      return { WAITING: '候诊中', CALLED: '已叫号', SKIPPED: '已过号', DONE: '已完成', CANCELLED: '已取消' }[status] || status
    },
    async loadQueue() {
      const version = ++this.version
      this.queueBusy = true
      this.queueError = ''
      try {
        const queues = await request('/queue/visits', { headers: this.authHeaders() })
        if (version === this.version) {
          this.queues = queues
          this.selectedVisitId = this.queue?.visitOrderId ?? null
        }
      } catch (error) {
        if (version === this.version) {
          this.queues = []
          this.queueError = this.errorText(error, '读取候诊信息失败，请检查本机服务。')
        }
      } finally {
        if (version === this.version) this.queueBusy = false
      }
    },
    async checkIn() {
      if (this.queueBusy) return
      const visitOrderId = this.queue?.visitOrderId
      if (!visitOrderId) {
        this.queueError = '没有可签到的当日就诊单。'
        return
      }
      this.queueBusy = true
      this.queueNotice = this.queueError = ''
      const version = this.version
      try {
        await request('/queue/checkin', {
          method: 'POST', headers: this.jsonHeaders(), body: JSON.stringify({ visitOrderId })
        })
        if (version !== this.version) return
        this.queueNotice = '签到成功，已进入候诊队列。'
        this.queueMode = 'waiting'
      } catch (error) {
        if (version !== this.version) return
        this.queueError = this.errorText(error, '签到失败，请重试。')
      } finally {
        if (version === this.version) await this.loadQueue()
      }
    },
    todayText() {
      const date = new Date()
      return date.getFullYear() + '-' + String(date.getMonth() + 1).padStart(2, '0') + '-' + String(date.getDate()).padStart(2, '0')
    },
    lastUpdateText(value) {
      if (!value) return '—'
      return String(value).replace('T', ' ').slice(0, 19)
    },
    // ----- 医护：门诊叫号 -----
    async loadStaffQueue() {
      const version = ++this.version
      this.staffQueueBusy = true
      this.error = ''
      try {
        const data = await request('/staff/queue', { headers: this.authHeaders() })
        if (version === this.version) this.staffQueue = data
      } catch (error) {
        if (version === this.version) this.error = this.errorText(error, '读取候诊队列失败，请检查本机服务。')
      } finally {
        if (version === this.version) this.staffQueueBusy = false
      }
    },
    async staffQueueAction(action, ticketId, body) {
      if (this.saving || this.sourceBusy) return
      this.saving = true
      this.notice = this.error = ''
      const path = '/staff/queue' + (ticketId ? '/' + ticketId + '/' + action : '/' + action)
      try {
        const data = await request(path, {
          method: 'POST', headers: body ? this.jsonHeaders() : this.authHeaders(),
          body: body ? JSON.stringify(body) : undefined
        })
        this.staffQueue = data
        this.notice = {
          call: '已叫下一号，患者端候诊进度同步更新。',
          'no-show': '已登记未到；连续三次未到将自动标记过号。',
          requeue: '已重新排队，号序更新到队尾。',
          done: '已标记就诊完成。',
          source: body && body.available === false ? '已模拟叫号数据源中断，患者端将显示“排队信息暂不可用”。' : '叫号数据源已恢复。'
        }[action] || '操作成功。'
      } catch (error) {
        this.error = this.errorText(error, '操作失败，请刷新队列后重试。')
      } finally {
        this.saving = false
      }
    },
    async toggleSource() {
      if (this.sourceBusy || !this.staffQueue) return
      this.sourceBusy = true
      const available = !this.staffQueue.sourceAvailable
      try {
        const data = await request('/staff/queue/source', {
          method: 'POST', headers: this.jsonHeaders(), body: JSON.stringify({ available })
        })
        this.staffQueue = data
        this.notice = available ? '叫号数据源已恢复，患者端可继续查看候诊进度。'
          : '已模拟叫号数据源中断，患者端只保留就诊信息与上次更新时间。'
        this.error = ''
      } catch (error) {
        this.error = this.errorText(error, '切换数据源失败，请重试。')
      } finally {
        this.sourceBusy = false
      }
    },
    // ----- 第 5 天：患者报告查询与历史对比 -----
    flagText(flag) {
      return { HIGH: '偏高', LOW: '偏低', NORMAL: '正常' }[flag] || '—'
    },
    resetReportFilters() {
      this.reportFilters = { keyword: '', date: '', department: '', status: '' }
    },
    async loadReports() {
      const version = ++this.version
      this.reportsBusy = true
      this.reportsError = ''
      try {
        const data = await request('/reports/mine', { headers: this.authHeaders() })
        if (version === this.version) {
          this.reports = data || []
          this.comparison = null
          this.compareLeft = this.compareRight = ''
        }
      } catch (error) {
        if (version === this.version) {
          this.reports = []
          this.reportsError = this.errorText(error, '读取检查报告失败，请检查本机服务。')
        }
      } finally {
        if (version === this.version) this.reportsBusy = false
      }
    },
    async openReport(report, trigger) {
      const version = this.version
      this.reportDetailBusy = true
      this.reportDetailError = ''
      this.reportDetail = null
      try {
        const detail = await request('/reports/' + report.id, { headers: this.authHeaders() })
        if (version !== this.version || !detail) return
        this.rememberPage(trigger)
        this.reportDetail = detail
        await this.$nextTick()
        window.scrollTo(0, 0)
        this.$refs.back?.focus({ preventScroll: true })
      } catch (error) {
        if (version === this.version) this.reportDetailError = this.errorText(error, '读取报告详情失败，请稍后重试。')
      } finally {
        if (version === this.version) this.reportDetailBusy = false
      }
    },
    async compareReports() {
      if (this.compareBusy) return
      this.compareError = ''
      this.comparison = null
      const left = Number(this.compareLeft)
      const right = Number(this.compareRight)
      if (!left || !right) {
        this.compareError = '请先选择两份已发布的检查报告。'
        return
      }
      if (left === right) {
        this.compareError = '请选择两份不同的报告进行对比。'
        return
      }
      this.compareBusy = true
      const version = this.version
      try {
        const result = await request('/reports/compare?left=' + left + '&right=' + right, { headers: this.authHeaders() })
        if (version === this.version) this.comparison = result
      } catch (error) {
        if (version === this.version) this.compareError = this.errorText(error, '报告对比失败，请稍后重试。')
      } finally {
        if (version === this.version) this.compareBusy = false
      }
    },
    // ----- 第 5 天：医护审核与发布报告 -----
    async loadStaffReports() {
      const version = ++this.version
      this.staffReportsBusy = true
      this.reviewError = ''
      try {
        const data = await request('/staff/reports', { headers: this.authHeaders() })
        if (version === this.version) {
          this.staffReports = data
          this.reviewReasons = {}
        }
      } catch (error) {
        if (version === this.version) {
          this.staffReports = null
          this.reviewError = this.errorText(error, '读取待审核报告失败，请检查本机服务。')
        }
      } finally {
        if (version === this.version) this.staffReportsBusy = false
      }
    },
    async reviewReport(action, report) {
      if (this.reviewBusy) return
      this.reviewNotice = this.reviewError = ''
      const reason = String(this.reviewReasons[report.id] || '').trim()
      if (action === 'return' && !reason) {
        this.reviewError = '退回报告必须填写原因。'
        return
      }
      this.reviewBusy = true
      try {
        const data = await request('/staff/reports/' + report.id + '/' + action, {
          method: 'POST', headers: this.jsonHeaders(),
          body: JSON.stringify(action === 'return' ? { reason: reason } : { comment: '' })
        })
        this.staffReports = data
        this.reviewReasons = { ...this.reviewReasons, [report.id]: '' }
        this.reviewNotice = action === 'return'
          ? '已退回，患者端仍显示“报告出具中”。'
          : '审核通过并发布，患者本人现在可以查看报告。'
      } catch (error) {
        this.reviewError = this.errorText(error, '审核操作失败，请刷新后重试。')
      } finally {
        this.reviewBusy = false
      }
    },
    // ----- 第 6 天：管理员仅限演示的业务日期推进 -----
    async loadDemoDate() {
      const version = ++this.version
      this.demoBusy = true
      this.error = ''
      try {
        const data = await request('/admin/demo-date', { headers: this.authHeaders() })
        if (version === this.version) {
          this.demoDate = data
          this.businessDate = data.businessDate
          this.realDate = data.realDate
          this.demoDateAdvanced = data.advanced
        }
      } catch (error) {
        if (version === this.version) this.error = this.errorText(error, '读取演示日期失败，请检查本机服务。')
      } finally {
        if (version === this.version) this.demoBusy = false
      }
    },
    async demoDateAction(action) {
      if (this.saving) return
      this.saving = true
      this.notice = ''
      this.error = ''
      let ok = false
      try {
        const body = action === 'advance' ? JSON.stringify({ days: this.num(this.demoDays) }) : undefined
        const data = await request('/admin/demo-date/' + action, {
          method: 'POST', headers: body ? this.jsonHeaders() : this.authHeaders(), body
        })
        this.demoDate = data
        this.businessDate = data.businessDate
        this.realDate = data.realDate
        this.demoDateAdvanced = data.advanced
        this.notice = action === 'advance'
          ? '业务日期已推进到 ' + data.businessDate + '（相对真实日期 +' + data.offsetDays + ' 天），所有角色与接口按新日期判断。'
          : '已恢复真实日期 ' + data.businessDate + '（偏移 0 天）。'
        ok = true
      } catch (error) {
        this.error = this.errorText(error, '调整演示日期失败，请刷新后重试。')
      } finally {
        this.saving = false
      }
      if (ok) this.channel?.postMessage('changed')
    },
    async resubmitReport(report) {
      if (this.reviewBusy) return
      this.reviewNotice = this.reviewError = ''
      this.reviewBusy = true
      try {
        const data = await request('/staff/reports/' + report.id + '/resubmit', {
          method: 'POST', headers: this.authHeaders()
        })
        this.staffReports = data
        this.reviewNotice = '已重新提交，等待同科另一位医护审核。'
      } catch (error) {
        this.reviewError = this.errorText(error, '重新提交失败，请刷新后重试。')
      } finally {
        this.reviewBusy = false
      }
    }
  }
})

app.component('ui-icon', {
  props: ['name'],
  template: `<svg class="icon" viewBox="0 0 24 24" aria-hidden="true"><use :href="$root.assetPrefix + 'icons.svg#' + name"/></svg>`
})

app.component('role-icon', {
  props: ['kind'],
  template: `
    <svg class="icon" viewBox="0 0 24 24" aria-hidden="true">
      <g v-if="kind === 'patient'"><circle cx="12" cy="7" r="4"/><path d="M4 21v-2a8 6 0 0 1 16 0v2"/></g>
      <g v-else-if="kind === 'staff'"><path d="M6 3H4v5a5 5 0 0 0 10 0V3h-2M9 13v2a5 5 0 0 0 10 0v-2"/><circle cx="19" cy="11" r="2"/></g>
      <path v-else d="M12 2 4 5v6c0 5 4 9 8 11 4-2 8-6 8-11V5zM8.5 11l2.5 2.5 4.5-5"/>
    </svg>`
})

app.component('portrait', {
  props: ['name'],
  computed: {
    style() {
      const looks = {
        林知远: 'senior', 沈清禾: 'bun', 陈卓: 'short',
        宋嘉宁: 'bob', 许言: 'short', 苏文博: 'senior', 周舒: 'bun',
        江维: 'short', 顾明远: 'senior', 叶青: 'bob', 陆之恒: 'short',
        徐安然: 'bun', 方晓: 'bob', 李明: 'patient', 王悦: 'bun', 周敏: 'senior'
      }
      return looks[this.name] || 'short'
    }
  },
  template: `<svg class="avatar" viewBox="0 0 100 100" aria-hidden="true"><use :href="$root.assetPrefix + 'portraits.svg#' + style"/></svg>`
})

app.component('phase-panel', PhasePanel)
const mainStyles = document.querySelectorAll('link[rel="stylesheet"]:not([data-theme])')
if (location.protocol !== 'file:' && [...mainStyles].every(link => link.sheet?.cssRules.length)) {
  app.mount('#app')
  document.getElementById('app').hidden = false
  document.getElementById('boot').remove()
}
