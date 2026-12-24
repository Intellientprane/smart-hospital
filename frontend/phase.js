// 与一期共用登录、主题、业务日期和导航。
services.patient.push(
  ['住院服务', '床位、费用与预缴', 'book', 'ward'],
  ['消息中心', '订阅通知与送达记录', 'list', 'messages'],
  ['适老化与家属代办', '大字、语音与授权设置', 'grid', 'family'])
services.staff.push(
  ['患者信息调阅', '就诊、检查与随访时间线', 'search', 'chart'],
  ['随访管理', '出院计划与结果归档', 'calendar', 'follow'])
services.admin.push(
  ['角色权限管理', '岗位菜单与数据范围', 'grid', 'policy'],
  ['运营数据看板', '预约、取消与报告查阅', 'calendar', 'metrics'],
  ['审计日志', '查询与导出操作记录', 'list', 'audit'])

const scopeNames = { family:'本人及授权代办', self:'仅本人', off:'已停用', clinical:'本人接诊及同科审核',
  own:'本人接诊，不含审核', hospital:'全院管理', personal:'仅授权与本人日志' }
const menuName = id => Object.values(services).flat().find(s=>s[3]===id)?.[0]
const proxyPages = { book:'booking', cancel:'history', pay:'payment' }
function preference(key) {
  try { return localStorage.getItem('hospital.'+key)==='true' } catch { return false }
}

const phaseMixin = {
  data() {
    return {
      scopeNames, policy:null, proxyId:null, delegated:[], unread:0, dueCount:0, settingsOpen:false,
      large:preference('large'), voice:preference('voice'), boardTimer:null,
      extraPages:['ward','messages','chart','follow','metrics','policy','audit']
    }
  },
  computed:{
    visibleMenus() {
      const p=this.policy
      if (!p || p.scope==='off') return []
      return services[this.user.role].filter(([, , , id])=>{
        if (p.scope==='personal' && !['audit','policy'].includes(id)) return false
        if (p.scope==='own' && id==='staff-report') return false
        return p.menus.includes(id)
      })
    }
  },
  watch:{
    large:{ immediate:true, handler(on){ document.documentElement.classList.toggle('large-print',on) } },
    page(){ this.$nextTick(()=>this.speak(document.querySelector('main h1')?.innerText)) },
    notice(value){ this.speak(value) },
    payNotice(value){ this.speak(value) },
    queueNotice(value){ this.speak(value) }
  },
  mounted(){
    document.addEventListener('focusin',e=>{
      if (!this.voice || !e.target.matches('button,input,textarea,select')) return
      this.speak(e.target.getAttribute('aria-label') || e.target.labels?.[0]?.innerText || e.target.innerText)
    })
  },
  methods:{
    speak(text){
      if (!this.voice || !text || !window.speechSynthesis) return
      speechSynthesis.cancel()
      const utterance=new SpeechSynthesisUtterance(text.slice(0,100))
      utterance.lang='zh-CN'
      speechSynthesis.speak(utterance)
    },
    toggleAid(name){
      if (name==='voice' && !window.speechSynthesis) return alert('当前浏览器不支持语音播报')
      this[name]=!this[name]
      try { localStorage.setItem('hospital.'+name,String(this[name])) } catch {}
      if (name==='voice') {
        if (this.voice) this.speak('语音播报已开启')
        else speechSynthesis.cancel()
      }
    },
    async refreshHome(){
      const user=this.user
      this.unread=0
      this.dueCount=0
      if (!user) return
      try {
        const state=await request('/session')
        if (this.user!==user) return
        if (state.current?.key!==user.key) return location.reload()
        this.policy=state.policy
        if (user.role==='staff' && this.visibleMenus.some(m=>m[3]==='follow')) {
          const count=await request('/staff/follow/due',{headers:this.authHeaders()})
          if (this.user===user) this.dueCount=count
        }
        if (user.role==='patient' && this.visibleMenus.some(m=>m[3]==='messages')) {
          const data=await request('/messages',{headers:this.authHeaders()})
          if (this.user===user) this.unread=data.unread
        }
      } catch { /* 各业务页面独立处理加载错误。 */ }
    },
    canVisit(page){
      return this.visibleMenus.some(m=>m[3]===page) && (!this.proxyId || this.delegated.some(key=>proxyPages[key]===page))
    },
    openScreen(){
      this.$refs.board.showModal()
      this.loadStaffQueue()
      this.boardTimer=setInterval(()=>this.loadStaffQueue(),5000)
    },
    stopScreen(){ clearInterval(this.boardTimer) }
  }
}

const PhasePanel = {
  props:['page'],
  data(){
    const today=this.$root.businessDate
    const prior=new Date(today+'T00:00:00Z')
    prior.setUTCDate(prior.getUTCDate()-29)
    const start=prior.toISOString().slice(0,10)
    const id=this.$root.user.id
    return {
      today, busy:false, error:'', done:'', data:null, filters:{ start,end:today }, applied:null,
      departments:[], scopeNames, menuName, activeAccount:'staff21',
      topics:{ SKIP:'候诊过号', REPORT:'报告发布', PAY:'门诊缴费成功', DEPOSIT:'住院预缴到账' },
      tasks:{book:'挂号',pay:'缴费',cancel:'退号'},
      grant:{owner:id,helper:3-id,permissions:[],expires:today},
      payment:{method:'微信',amount:'100.00',outcome:'SUCCESS'},
      plan:{due:today,method:'电话',purpose:'',admission:null}, results:{},
      series:'bookings', exporting:false,
      statuses:{PAID:'已到账',PAYING:'待核对',FAILED:'未支付',TIMEOUT:'超时关闭'},
      pulse:0
    }
  },
  computed:{
    title(){return menuName(this.page)},
    helper(){return this.$root.accounts.find(a=>a.role==='patient' && a.id===this.grant.helper)},
    received(){return this.data?.find(g=>g.helper===this.$root.user.id)},
    daily(){
      const days={}
      for(const item of this.data?.charges||[]){
        const day=days[item.chargeDay] ||= { total:0, items:[] }
        day.items.push(item)
        day.total+=item.cents
      }
      return days
    },
    editing(){return this.data?.find(p=>p.key===this.activeAccount)},
    activePlans(){return this.data.plans.filter(p=>!p.archived)},
    points(){
      return (this.data?.points||[]).map(p=>{
        const value=this.series==='bookings'?p.bookings:this.series==='cancelled'?
          (p.bookings?100*p.cancelled/p.bookings:null):(p.published?100*p.viewed/p.published:null)
        return {...p,value}
      })
    },
    maximum(){return this.series==='bookings'?Math.max(1,...this.points.map(p=>p.value||0)):100},
    totals(){
      const sum=k=>this.points.reduce((total,p)=>total+(p[k]||0),0)
      return { bookings:sum('bookings'),cancelled:sum('cancelled'),published:sum('published'),viewed:sum('viewed') }
    },
    endpoint(){
      const role=this.$root.user.role
      return (role==='patient'?'':'/'+role)+'/'+this.page
    }
  },
  mounted(){
    if(this.page==='chart') Object.assign(this.filters,{kind:'patient',number:1,scope:'all'})
    if(this.page==='metrics') Object.assign(this.filters,{unit:'week',department:0})
    if(this.page==='ward') this.filters.number=''
    if(this.page==='audit') Object.assign(this.filters,{actor:'',action:'',target:''})
    if(this.page!=='chart') this.initialLoad=this.load()
  },
  beforeUnmount(){this.pulse++},
  methods:{
    account(key){return this.$root.accounts.find(a=>a.key===key)?.name || key},
    date(v){return v?.replace('T',' ').slice(0,19)},
    money(value){return this.$root.money(value)},
    rate(n,d){return d?(100*n/d).toFixed(1)+'%':'暂无数据'},
    async run(fn){
      if(this.busy)return
      this.error=this.done=''
      this.busy=true
      const pulse=++this.pulse
      try { await fn(pulse) }
      catch(e){ this.error=e.name==='TimeoutError'?'接口响应超时，请保留条件重试。':this.$root.errorText(e,'服务暂不可用') }
      finally { this.busy=false }
    },
    api(path,method='GET',body){
      return request(path,{ method,headers:this.$root.jsonHeaders(),body:JSON.stringify(body),signal:AbortSignal.timeout(15000) })
    },
    async refresh(){
      const query={...this.filters}
      if(this.page==='metrics' && !this.departments.length) this.departments=await this.api('/departments')
      const data=await this.api(this.endpoint+'?'+new URLSearchParams(query))
      this.data=data
      this.applied=query
      if(this.page==='messages') this.$root.unread=data.unread
      if(this.page==='family'){
        const current=data.find(g=>g.owner===this.$root.user.id)
        if(current) this.grant={...current,permissions:[...current.permissions]}
      }
      if(this.page==='follow'){
        this.plan.admission??=data.discharges[0]?.id
        for(const p of data.plans) this.results[p.id]??={communication:'',outcome:''}
      }
    },
    load(){
      if(this.busy)return
      this.data=null
      return this.run(()=>this.refresh())
    },
    save(body,message,method='PUT',suffix=''){
      this.run(async()=>{
        await this.api(this.endpoint+suffix,method,body)
        if(this.page==='follow')this.plan.purpose=''
        await this.refresh()
        this.done=message
        this.$root.speak(message)
        if(this.page==='policy')this.$root.refreshHome()
      })
    },
    deposit(){
      const {amount,method,outcome}=this.payment
      if(!/^\d+(\.\d{1,2})?$/.test(amount) || +amount<=0 || +amount>100000) {
        this.error='请输入 0.01 至 100000 元，最多两位小数'
        return
      }
      if(!confirm('确认向住院号 '+this.data.stay.id+' 预缴 '+amount+' 元？'))return
      const cents=Math.round(+amount*100)
      const keyName='hospital.deposit.'+this.data.stay.id+'.'+cents+'.'+method
      this.run(async()=>{
        const key=sessionStorage.getItem(keyName)||crypto.randomUUID()
        sessionStorage.setItem(keyName,key)
        const result=await this.api('/ward/deposit','POST',{number:this.data.stay.id,cents,method,outcome,key})
        await this.refresh()
        sessionStorage.removeItem(keyName)
        this.payment.amount=''
        this.done='预缴单 #'+result.id+' · '+this.statuses[result.status]
      })
    },
    openMessage(item){
      this.run(async pulse=>{
        await this.api('/messages/'+item.id+'/read','POST')
        if(pulse===this.pulse)this.$root.navigate(({SKIP:'queue',REPORT:'report',PAY:'payment',DEPOSIT:'ward'})[item.topic])
      })
    },
    authorize(revoke){
      if(!revoke && !this.grant.permissions.length){this.error='请先选择可办业务';return}
      if(!confirm((revoke?'撤销':'确认')+this.helper.name+' 的代办授权？'))return
      if(revoke)this.grant.permissions=[]
      this.save(this.grant,revoke?'授权已撤销':'授权已保存')
    },
    act(key){
      const app=this.$root
      if(!app.canVisit(proxyPages[key]))return alert('当前账号未开通该项服务')
      app.proxyId=this.received.owner
      app.delegated=this.received.permissions
      app.records=[]
      app.bills=[]
      app.selectedVisitId=null
      app.$refs.settings.close()
      app.navigate(proxyPages[key])
    },
    archive(id){
      if(confirm('确认归档？归档后不能修改。'))this.save(this.results[id],'已归档至患者时间线','POST','/'+id+'/archive')
    },
    policy(){
      if(confirm('立即应用该账号的岗位权限？'))this.save(this.editing,'权限变更已生效')
    },
    preset(type){
      const p=this.editing
      p.scope=type==='full'?p.scopes[0]:'own'
      p.menus=type==='full'?[...p.allowed]:type==='follow'?['chart','follow']:['staff-schedule','staff-queue','chart']
    },
    async download(){
      this.exporting=true
      this.error=this.done=''
      try{
        const query=new URLSearchParams({...this.applied,until:this.data.until})
        const response=await fetch('/api/admin/audit/export?'+query,{headers:this.$root.authHeaders(),signal:AbortSignal.timeout(30000)})
        if(!response.ok || !response.headers.get('content-type')?.includes('text/csv'))throw Error()
        const link=document.createElement('a')
        link.href=URL.createObjectURL(await response.blob())
        link.download=response.headers.get('content-disposition')?.split('filename=')[1]||'audit.csv'
        link.click()
        setTimeout(()=>URL.revokeObjectURL(link.href),10000)
        this.done='已生成 '+this.data.rows.length+' 条记录的 CSV'
      }catch{this.error='导出失败，请检查权限与连接后重新导出。'}
      finally{this.exporting=false}
    }
  },
  template:`<section class="phase">
  <div v-if="page!=='family'" class="hero welcome">
    <h1>{{ title }}</h1><p>{{ $root.user.name }} · {{ scopeNames[$root.policy?.scope] }}</p>
  </div>
  <template v-else>
    <h2>适老化与家属代办</h2>
    <div class="ph-tools">
      <button class="secondary" :aria-pressed="$root.large" @click="$root.toggleAid('large')">大字模式 · {{ $root.large?'开':'关' }}</button>
      <button class="secondary" :aria-pressed="$root.voice" @click="$root.toggleAid('voice')">语音播报 · {{ $root.voice?'开':'关' }}</button>
    </div>
    <p>全局生效。播报页面标题和焦点控件，语音依赖设备的中文语音包。</p>
  </template>
  <div class="panel ph-tools" v-if="['ward','chart','metrics','audit'].includes(page)">
    <label v-if="page==='ward'">住院号<input v-model="filters.number" inputmode="numeric" placeholder="本人在院记录"></label>
    <template v-if="page==='chart'">
      <label>检索方式<select v-model="filters.kind"><option value="patient">院内卡号</option><option value="visit">就诊号</option></select></label>
      <label>编号<input type="number" min="1" v-model="filters.number"></label>
      <label>范围<select v-model="filters.scope"><option value="all">全部接诊记录</option><option value="visit">就诊与报告</option><option value="follow">随访记录</option></select></label>
    </template>
    <template v-if="page==='metrics'">
      <label>统计周期<select v-model="filters.unit"><option value="day">日</option><option value="week">周</option><option value="month">月</option></select></label>
      <label>科室<select v-model="filters.department"><option :value="0">全部科室</option><option v-for="d in departments" :value="d.id">{{ d.name }}</option></select></label>
    </template>
    <template v-if="page==='audit'">
      <label>操作人<input v-model="filters.actor" placeholder="如 patient1"></label>
      <label>动作<input v-model="filters.action" placeholder="如 BOOK"></label>
      <label>操作对象<input v-model="filters.target" placeholder="如 appointment#1"></label>
    </template>
    <label>起始日期<input type="date" v-model="filters.start"></label>
    <label>结束日期<input type="date" v-model="filters.end"></label>
    <button class="primary" :disabled="busy || exporting" @click="load">查询</button>
  </div>
  <div class="error" role="alert" v-if="error">{{ error }} <button v-if="!data" @click="load">重试</button></div>
  <div class="notice" role="status" v-if="done">{{ done }}</div>
  <p v-if="busy" role="status">处理中…</p>
  <p v-if="!busy && !data && !error && page==='chart'" class="panel">输入本人接诊患者的院内卡号或就诊号，查询只读病历。每次调阅均留痕。</p>
  <template v-if="data">
    <template v-if="page==='ward'">
      <p v-if="!data.stay" class="panel">未找到本人的在院记录。</p>
      <div class="ph-cols" v-else>
        <div>
          <section class="panel">
            <h2>{{ data.stay.ward }} · {{ data.stay.bed }}</h2>
            <p>住院号 {{ data.stay.id }} · {{ data.stay.admitted }} 入院</p>
            <strong class="ph-big">{{ money(data.stay.balance) }}</strong><p>可用余额 · 已扣全部在院费用</p>
            <div class="ph-tools">
              <label>预缴金额（元）<input v-model="payment.amount" inputmode="decimal"></label>
              <label>支付方式<select v-model="payment.method"><option>微信</option><option>银行卡</option></select></label>
              <label>模拟回调<select v-model="payment.outcome"><option value="SUCCESS">成功</option><option value="FAIL">失败</option><option value="TIMEOUT">超时未付</option></select></label>
              <button class="primary" :disabled="busy" @click="deposit">确认预缴</button>
            </div>
          </section>
          <section class="panel">
            <h2>预缴记录</h2>
            <p v-if="!data.orders.length">暂无预缴记录</p>
            <article v-for="o in data.orders">
              <strong>#{{ o.id }} · {{ money(o.cents) }} · {{ statuses[o.status] }}</strong>
              <p>{{ date(o.placed) }} · {{ o.method }}</p>
              <p v-if="o.status==='PAYING'">等待平台核对，约 40 秒后点击查询刷新。</p>
            </article>
          </section>
        </div>
        <section class="panel">
          <h2>每日费用</h2><p>{{ applied.start }} 至 {{ applied.end }} · 院内模拟清单</p>
          <p v-if="!data.charges.length">所选日期暂无费用。</p>
          <article v-for="(row,day) in daily">
            <div class="ph-line"><strong>{{ day }}</strong><b>{{ money(row.total) }}</b></div>
            <p class="ph-line" v-for="item in row.items"><span>{{ item.item }}</span>{{ money(item.cents) }}</p>
          </article>
        </section>
      </div>
    </template>
    <div class="ph-cols" v-if="page==='messages'">
      <section class="panel">
        <div class="ph-line"><h2>站内消息 · {{ data.unread }} 条未读</h2><button @click="load" class="secondary">刷新</button></div>
        <p v-if="!data.items.length">暂无消息</p>
        <article v-for="m in data.items">
          <div class="ph-line"><strong>{{ topics[m.topic] }} <b v-if="!m.isRead" class="unread">新</b></strong>
            <button class="secondary" @click="openMessage(m)" :disabled="busy">查看详情</button></div>
          <p>{{ date(m.sent) }} · {{ m.delivery }}</p>
          <p v-if="m.topic==='SKIP'">请查看候诊大屏并联系分诊台。</p>
        </article>
      </section>
      <section class="panel">
        <h2>订阅设置</h2><p>关闭微信订阅后仍可收到站内消息。</p>
        <div class="ph-checks"><label v-for="(name,key) in topics"><input type="checkbox" v-model="data.prefs.topics" :value="key">{{ name }}</label></div>
        <div class="ph-tools">
          <label>微信通道（模拟）<select v-model="data.prefs.channel"><option value="OFF">未授权</option><option value="OK">授权并送达</option><option value="FAIL">推送失败</option><option value="PENDING">模板未审核</option></select></label>
          <button class="primary" @click="save(data.prefs,'订阅已保存')" :disabled="busy">保存订阅</button>
        </div>
      </section>
    </div>
    <template v-if="page==='family'">
      <article v-if="$root.policy.scope==='family'">
        <h2>授权给 {{ helper.name }}</h2>
        <p>本人确认后生效。退号授权包含查看本人预约，缴费授权包含查看当日账单。</p>
        <div class="ph-checks"><label v-for="(name,key) in tasks"><input type="checkbox" v-model="grant.permissions" :value="key">{{ name }}</label></div>
        <div class="ph-tools">
          <label>有效期至<input type="date" :min="today" v-model="grant.expires"></label>
          <button class="primary" :disabled="busy" @click="authorize(false)">确认授权</button>
          <button class="secondary" :disabled="busy" @click="authorize(true)">撤销授权</button>
        </div>
      </article>
      <article>
        <h2>为 {{ helper.name }} 代办</h2>
        <p v-if="$root.policy.scope==='self'">当前仅可办理本人业务。</p>
        <p v-else-if="!received">尚未收到对方授权</p>
        <p v-else-if="received.expires<today">授权已过期</p>
        <template v-else>
          <p>授权至 {{ received.expires }}，操作将同时记录双方身份。</p>
          <div class="ph-tools"><button v-for="key in received.permissions" class="primary" @click="act(key)">代办{{ tasks[key] }}</button></div>
        </template>
      </article>
    </template>
    <template v-if="page==='chart'">
      <p class="panel">院内卡号 {{ data.patient }} · {{ applied.start }} 至 {{ applied.end }} · 仅显示本人接诊范围内的记录</p>
      <div class="ph-cols" v-if="applied.scope!=='follow'">
        <section class="panel">
          <h2>就诊与用药摘要</h2>
          <article v-for="v in data.visits"><strong>{{ v.visitDate }} · {{ v.department }}</strong><p>就诊号 {{ v.visit }} · {{ v.medicine }}</p></article>
          <p v-if="!data.visits.length">暂无就诊记录</p>
        </section>
        <section class="panel">
          <h2>检查检验结果</h2>
          <article v-for="r in data.exams"><strong>{{ r.reportDate }} · {{ r.examName }}</strong><p>就诊号 {{ r.visit }} · {{ r.conclusion }}</p></article>
          <p v-if="!data.exams.length">暂无已发布报告</p>
        </section>
      </div>
      <section class="panel" v-if="applied.scope!=='visit'">
        <h2>随访时间线</h2>
        <article v-for="p in data.timeline"><strong>{{ date(p.archived) }} · {{ p.method }} · {{ p.purpose }}</strong>
          <p>沟通内容 · {{ p.communication }}</p><p>结果 · {{ p.outcome }}</p></article>
        <p v-if="!data.timeline.length">暂无归档记录</p>
      </section>
    </template>
    <div v-if="page==='follow'" class="ph-cols">
      <section class="panel">
        <h2>出院随访计划</h2>
        <p v-if="!data.discharges.length">暂无本人接诊的出院患者</p>
        <div v-else class="ph-fields">
          <label>出院记录<select v-model="plan.admission"><option v-for="d in data.discharges" :value="d.id">卡号 {{ d.patientId }} · {{ d.discharged }} 出院 #{{ d.id }}</option></select></label>
          <label>随访日期<input type="date" v-model="plan.due"></label>
          <label>沟通方式<select v-model="plan.method"><option>电话</option><option>复诊</option><option>线上</option></select></label>
          <label>随访内容<textarea maxlength="300" v-model="plan.purpose" placeholder="请输入随访事项"></textarea></label>
          <button class="primary" :disabled="busy" @click="save(plan,'计划已创建','POST')">创建计划</button>
        </div>
      </section>
      <section class="panel">
        <h2>待随访 {{ activePlans.length }} · 到期 {{ activePlans.filter(p=>p.dueDate<=data.today).length }}</h2>
        <p v-if="!data.plans.length">暂无随访计划</p>
        <article v-for="p in data.plans" :key="p.id">
          <strong>{{ p.dueDate }} · 卡号 {{ p.patientId }} · {{ p.method }}</strong>
          <p>{{ p.purpose }}</p>
          <template v-if="p.archived"><b>已归档 · {{ date(p.archived) }}</b><p>{{ p.communication }} · {{ p.outcome }}</p></template>
          <div v-else class="ph-fields">
            <b v-if="p.dueDate<=data.today" class="warn-text">已到随访日期</b>
            <label>沟通内容<textarea v-model="results[p.id].communication" maxlength="300"></textarea></label>
            <label>随访结果<textarea v-model="results[p.id].outcome" maxlength="300"></textarea></label>
            <button class="secondary" :disabled="busy" @click="archive(p.id)">归档结果</button>
          </div>
        </article>
      </section>
    </div>
    <section v-if="page==='policy'" class="panel">
      <h2>角色与菜单权限</h2>
      <p>选择账号管理岗位权限。医护离岗选择“已停用”，历史操作记录保留。管理员不能获得医疗审核权。</p>
      <div class="ph-tools"><button class="secondary" v-for="p in data" :aria-pressed="p.key===activeAccount" @click="activeAccount=p.key">{{ account(p.key) }} · {{ $root.roles[p.role] }}</button></div>
      <article v-if="editing">
        <h2>{{ account(editing.key) }} · {{ $root.roles[editing.role] }}</h2>
        <div v-if="editing.role==='staff'" class="ph-tools">
          <button class="secondary" @click="preset('clinic')">接诊岗</button>
          <button class="secondary" @click="preset('follow')">随访岗</button>
          <button class="secondary" @click="preset('full')">综合医护岗</button>
        </div>
        <p v-if="editing.role==='staff'">按岗位预选后可调整菜单，点击“应用权限”生效。</p>
        <div class="ph-checks">
          <label v-for="key in editing.allowed"><input type="checkbox" v-model="editing.menus" :value="key" :disabled="key==='policy'">{{ menuName(key) }}</label>
        </div>
        <div class="ph-tools">
          <label>数据范围<select v-model="editing.scope"><option v-for="s in editing.scopes" :value="s">{{ scopeNames[s] }}</option></select></label>
          <button class="primary" :disabled="busy" @click="policy">应用权限</button>
        </div>
      </article>
    </section>
    <section class="panel" v-if="page==='metrics'">
      <div class="ph-line"><h2>运营趋势</h2><small>生成于 {{ date(data.generated) }}</small></div>
      <p>{{ applied.start }} 至 {{ applied.end }} · {{ departments.find(d=>d.id===applied.department)?.name || '全部科室' }} · 按{{ {day:'日',week:'周',month:'月'}[applied.unit] }}统计</p>
      <div class="ph-metrics">
        <button v-for="(label,key) in {bookings:'预约量',cancelled:'取消率',viewed:'报告查阅率'}" :aria-pressed="series===key" @click="series=key">
          {{ label }}<strong>{{ key==='bookings' ? totals.bookings||'暂无数据' : key==='cancelled'?rate(totals.cancelled,totals.bookings):rate(totals.viewed,totals.published) }}</strong>
        </button>
      </div>
      <p>按就诊日统计全部预约，取消率为取消笔数占比。按报告日期统计已发布报告，患者多次查阅计一份。周一为周起点，首尾周期仅含所选日期。</p>
      <p v-if="points.every(p=>p.value===null)" class="empty">暂无数据</p>
      <div v-else class="ph-chart" aria-label="分期趋势">
        <div v-for="p in points" :key="p.period">
          <b>{{ p.value==null?'—':series==='bookings'?p.value:p.value.toFixed(1)+'%' }}</b>
          <i v-if="p.value!=null" :style="{height:(p.value/maximum*132+2)+'px'}"></i>
          <small>{{ p.period }}</small>
        </div>
      </div>
      <div class="ph-table"><table><thead><tr><th>周期起点</th><th>预约</th><th>取消</th><th>取消率</th><th>发布</th><th>查阅</th><th>查阅率</th></tr></thead>
        <tbody><tr v-for="p in data.points"><td>{{ p.period }}</td><td>{{ p.bookings??'—' }}</td><td>{{ p.cancelled??'—' }}</td><td>{{ rate(p.cancelled,p.bookings) }}</td><td>{{ p.published??'—' }}</td><td>{{ p.viewed??'—' }}</td><td>{{ rate(p.viewed,p.published) }}</td></tr></tbody>
      </table></div>
    </section>
    <section class="panel" v-if="page==='audit'">
      <div class="ph-line">
        <h2>只读记录 · {{ data.rows.length }} 条</h2>
        <button class="secondary" :disabled="exporting || !data.rows.length" @click="download">{{ exporting?'正在导出…':'导出 CSV' }}</button>
      </div>
      <p>导出当前查询结果。代办记录另列就诊人编号。</p>
      <p v-if="!data.rows.length">暂无匹配的操作记录</p>
      <div class="ph-table" v-else><table><thead><tr><th>时间</th><th>操作人</th><th>对象</th><th>动作与结果</th><th>变更前</th><th>变更后</th></tr></thead>
        <tbody><tr v-for="r in data.rows" :key="r.id">
          <td>{{ date(r.operatedAt) }}</td><td>{{ r.actorRole }}{{ r.actorId }}<br>{{ account(r.actorRole+r.actorId) }}<b v-if="r.subjectId"> 代办患者 {{ r.subjectId }}</b></td>
          <td>{{ r.objectType }}#{{ r.objectId }}</td><td>{{ r.action }} · {{ r.result }}</td><td>{{ r.beforeValue||'—' }}</td><td>{{ r.afterValue||'—' }}</td>
        </tr></tbody></table></div>
    </section>
  </template>
</section>`
}
