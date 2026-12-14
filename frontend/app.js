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

async function request(path, options) {
  const response = await fetch('/api' + path, options)
  if (!response.ok) {
    const detail = await response.json().catch(() => ({}))
    throw new Error(detail.message || '门诊服务暂时不可用')
  }
  if (!options) return response.json()
}

const app = createApp({
  data() {
    return {
      themes, theme: initialTheme(), themeOpen: false,
      patientName: '李明',
      query: '', searching: false, directory: [], searchError: false, highlighted: -1,
      doctorName: '', availableOnly: false, directoryBusy: false,
      departments: [], department: null, slots: [], date: '', records: [],
      history: false, pending: null, busy: true, saving: false,
      notice: '', error: '', version: 0
    }
  },
  computed: {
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
    this.reload()
  },
  methods: {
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
          const names = new Set(slots.map(slot => slot.name))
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
    changeView(history) {
      this.history = history
      this.query = ''
      this.searching = false
      this.doctorName = ''
      this.notice = ''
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
          const records = await request('/appointments')
          if (version === this.version) this.records = records
          return
        }
        if (!department) {
          const departments = await request('/departments')
          if (version !== this.version) return
          this.departments = departments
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
      try {
        if (this.history) {
          await request('/appointments/' + this.pending.id, { method: 'DELETE' })
          this.notice = '已取消预约，号源已释放。'
        } else {
          const { doctorId, date, period } = this.pending
          await request('/appointments', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ doctorId, date, period })
          })
          this.history = true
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
        徐安然: 'bun', 方晓: 'bob', 李明: 'patient'
      }
      return looks[this.name] || 'short'
    }
  },
  template: `<svg class="avatar" viewBox="0 0 100 100" aria-hidden="true"><use :href="$root.assetPrefix + 'portraits.svg#' + style"/></svg>`
})

app.mount('#app')
