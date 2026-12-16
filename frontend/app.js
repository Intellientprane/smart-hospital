const { createApp } = Vue
const themes = [
  { id: 'jade', name: '标准版' },
  { id: 'sketch', name: '手绘版' },
  { id: 'simple', name: '简约版' }
]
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
  if (response.status === 200) return response.json()
}

const app = createApp({
  data() {
    return {
      themes, theme: initialTheme(), themeOpen: false,
      roles, services, accounts: [], user: null, connecting: true, sessionError: '',
      version: 0, ...visitState()
    }
  },
  computed: {
    patientName() {
      return this.user?.name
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
    }
  },
  watch: {
    theme: {
      immediate: true,
      handler(theme) {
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
    async session(key) {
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
        this.accounts = data?.accounts || this.accounts
        this.user = data?.current || null
        if (key !== undefined) this.channel?.postMessage('changed')
        window.scrollTo(0, 0)
      } catch {
        this.sessionError = '无法确认身份，请检查本机服务后重试。'
      } finally {
        this.connecting = false
      }
    },
    authHeaders(extra = {}) {
      return { 'X-Demo-Account': this.user?.key || '', ...extra }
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
    navigate(page, department = null) {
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
      if (this.bookingPage) {
        this.department = department
        this.slots = []
        this.reload()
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
      }
      window.scrollTo(0, 0)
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
        if (!this.suggestions.length) this.feedback = '暂未匹配到科室，请补充不适部位和具体症状，或咨询人工导诊。'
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
    }
  }
})

app.component('ui-icon', {
  props: ['name'],
  template: `<svg class="icon" viewBox="0 0 24 24" aria-hidden="true"><use :href="$root.assetPrefix + 'icons.svg#' + name"/></svg>`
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

app.mount('#app')
