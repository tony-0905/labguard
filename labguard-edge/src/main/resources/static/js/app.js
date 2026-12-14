(function () {
  'use strict';

  const { createApp, ref, reactive, computed, onMounted, onUnmounted, nextTick } = Vue;

  const TAB_META = {
    overview: { title: '实时态势与边缘决策' },
    history: { title: '历史遥测与趋势回放' },
    audit: { title: '控制指令与安全审计中心' },
    pareto: { title: '云边协同架构与帕累托门控演练台' }
  };

  function cleanNum(v) {
    if (v === null || v === undefined || v === '' || v === 'NaN' || v === 'Infinity' || v === '-Infinity') {
      return null;
    }
    const n = Number(v);
    return Number.isFinite(n) ? n : null;
  }

  function pad2(n) {
    return n < 10 ? '0' + n : String(n);
  }

  function formatTime(ms) {
    if (!ms) return '--:--:--';
    const d = new Date(ms);
    if (Number.isNaN(d.getTime())) return '--:--:--';
    return `${pad2(d.getHours())}:${pad2(d.getMinutes())}:${pad2(d.getSeconds())}`;
  }

  function formatDateTime(ms) {
    if (!ms) return '--';
    const d = new Date(ms);
    if (Number.isNaN(d.getTime())) return '--';
    return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())} ${formatTime(ms)}`;
  }

  async function apiJson(url, options) {
    const resp = await fetch(url, options);
    let data = null;
    try {
      data = await resp.json();
    } catch (_) {
      data = null;
    }
    if (!resp.ok) {
      const err = new Error((data && data.message) || `HTTP ${resp.status}`);
      err.status = resp.status;
      err.code = data && data.error;
      throw err;
    }
    return data;
  }

  createApp({
    setup() {
      const activeTab = ref('overview');
      const sidebarCollapsed = ref(false);
      const overviewFeedTab = ref('commands');

      // 实时聚合状态
      const status = reactive({
        serverTime: Date.now(),
        lastTelemetryAt: 0,
        links: {
          mqttConnected: false,
          esp32Online: null,
          stm32Online: null,
          redisHealthy: true,
          layaEnabled: false,
          layaActive: false,
          rdsEnabled: false,
          rdsHealthy: false,
          obsEnabled: false,
          iotdaEnabled: false,
          autoCommandEnabled: false,
          llmEnabled: false,
          llmConfigured: false,
          llmProvider: 'deepseek',
          llmModel: 'deepseek-chat',
          llmInFlight: false
        },
        latestTelemetry: null,
        latestAssessment: null,
        gateMetrics: null,
        latestInterlock: null,
        lastDeviceEvent: null,
        latestLlmReview: null,
        targets: {
          tempMin: 19.5,
          tempMax: 23.0,
          humidityMin: 36.0,
          humidityMax: 47.0,
          luxMin: 24.0,
          luxMax: 55.0,
          smokeThresholdPpm: 50.0,
          gasThresholdPpm: 100.0
        },
        operatingPoint: {
          escalateCost: 1.0,
          costWrongAct: 5.0,
          confidenceThreshold: 0.6
        },
        persistenceStats: {
          rdsEnabled: false,
          rdsHealthy: false,
          writtenTelemetry: 0,
          droppedTelemetry: 0,
          queuedTelemetry: 0,
          writtenCommand: 0,
          droppedCommand: 0,
          writtenAudit: 0,
          droppedAudit: 0
        }
      });

      const realtimeWindow = ref([]);
      const recentCommands = ref([]);
      const overviewEvents = ref([]);

      // 执行器滑块状态
      const cmdTarget = reactive({ windowPct: 0, fanPct: 0, lightPct: 0 });
      const slidersDirty = ref(false);
      const slidersInitialized = ref(false);
      const sendingSet = ref(false);
      const sendingGet = ref(false);
      const sendingStop = ref(false);
      const togglingAuto = ref(false);
      const llmRequesting = ref(false);
      const llmActing = ref(false);

      // DeepSeek 对话控制与自定义盯盘状态
      const chatMessages = ref([]);
      const watchRules = ref([]);
      const watchAlerts = ref([]);
      const unreadAlertCount = ref(0);
      const llmChatInput = ref('');
      const llmChatSending = ref(false);
      const llmChatActing = ref(false);
      const chatStreamEl = ref(null);
      const chatInputEl = ref(null);
      const promptDialogEl = ref(null);
      const systemPromptInfo = reactive({
        promptPath: '',
        basePrompt: '',
        extraPrompt: '',
        liveContextBlock: '',
        fullPromptPreview: ''
      });
      const extraPromptDraft = ref('');
      const loadingPrompt = ref(false);
      const savingPrompt = ref(false);
      let lastAssistantVersion = 0;
      let assistantInitialized = false;
      const seenAlertIds = new Set();

      // 命令追踪与物理 seq 复核
      const activeCommand = ref(null);
      const activeCommandMessage = ref('');
      const activeCommandBeforeSeq = ref(null);
      const activeCommandVerifiedSeq = ref(null);

      // 历史页状态
      const historyPresets = [
        { label: '近 15 分钟', minutes: 15 },
        { label: '近 1 小时', minutes: 60 },
        { label: '近 6 小时', minutes: 360 },
        { label: '近 24 小时', minutes: 1440 }
      ];
      const historyRangeMinutes = ref(60);
      const historyLoading = ref(false);
      const historyError = ref('');
      const historyItems = ref([]);
      const historyMeta = reactive({ total: null, sampled: false });

      // 审计中心状态
      const auditCommands = ref([]);
      const auditCmdFallback = ref(false);
      const auditEvents = ref([]);
      const auditEventsError = ref('');
      const auditTypeFilter = ref('all');
      const auditExcludeNoop = ref(true);
      const eventTypeFilters = [
        { label: '全部', value: 'all' },
        { label: '硬件事件', value: 'device_event' },
        { label: '设备在线', value: 'device_status' },
        { label: 'AI 评估', value: 'assessment' },
        { label: '云端复核', value: 'llm_review' },
        { label: 'AI 盯盘预警', value: 'watch_alert' },
        { label: 'AI 对话', value: 'llm_chat' },
        { label: '下发命令', value: 'command' },
        { label: '执行回执', value: 'ack' }
      ];

      // 帕累托门控沙盒状态
      const sim = reactive({
        tempC: 27.5,
        humidityPct: 45,
        lux: 36,
        smokePpm: 27,
        tempMissing: false,
        escalateCost: 1.0,
        costWrongAct: 5.0,
        confidenceThreshold: 0.6
      });
      const simLoading = ref(false);
      const simResult = ref(null);
      const simInterlock = ref(null);

      // 对话框与 Toast
      const stopDialogEl = ref(null);
      const payloadDialogEl = ref(null);
      const selectedAuditEvent = ref(null);
      const toasts = ref([]);

      // ECharts 容器与实例
      const realtimeChartEl = ref(null);
      const historyChartEl = ref(null);
      const paretoChartEl = ref(null);
      let realtimeChart = null;
      let historyChart = null;
      let paretoChart = null;
      let pollTimer = null;
      let toastSeq = 0;

      function pushToast(text, level = 'info') {
        const id = ++toastSeq;
        toasts.value.push({ id, text, level });
        setTimeout(() => {
          toasts.value = toasts.value.filter(t => t.id !== id);
        }, 3600);
      }

      // 计算属性
      const currentTabMeta = computed(() => TAB_META[activeTab.value] || TAB_META.overview);
      const links = computed(() => status.links);
      const targets = computed(() => status.targets);
      const operatingPoint = computed(() => status.operatingPoint);
      const persistenceStats = computed(() => status.persistenceStats);
      const latestTelemetry = computed(() => status.latestTelemetry || realtimeWindow.value[0] || null);
      const prevTelemetry = computed(() => realtimeWindow.value.length >= 2 ? realtimeWindow.value[1] : null);
      const latestAssessment = computed(() => status.latestAssessment);
      const gateMetrics = computed(() => status.gateMetrics);
      const lastDeviceEvent = computed(() => status.lastDeviceEvent);
      const latestLlmReview = computed(() => status.latestLlmReview);
      const activeWatchRuleCount = computed(() => watchRules.value.filter(r => r.enabled).length);
      const latestUnreadAlert = computed(() => watchAlerts.value.find(a => !a.acknowledged) || null);

      const tempVal = computed(() => cleanNum(latestTelemetry.value && latestTelemetry.value.tempC));
      const humVal = computed(() => cleanNum(latestTelemetry.value && latestTelemetry.value.humidityPct));
      const luxVal = computed(() => cleanNum(latestTelemetry.value && latestTelemetry.value.lux));
      const smokeVal = computed(() => cleanNum(latestTelemetry.value && latestTelemetry.value.smokePpm));
      const actualWindow = computed(() => cleanNum(latestTelemetry.value && latestTelemetry.value.windowPct));
      const actualFan = computed(() => cleanNum(latestTelemetry.value && latestTelemetry.value.fanPct));
      const actualLight = computed(() => cleanNum(latestTelemetry.value && latestTelemetry.value.lightPct));

      const tempDelta = computed(() => diffVal(tempVal.value, cleanNum(prevTelemetry.value && prevTelemetry.value.tempC)));
      const humDelta = computed(() => diffVal(humVal.value, cleanNum(prevTelemetry.value && prevTelemetry.value.humidityPct)));
      const luxDelta = computed(() => diffVal(luxVal.value, cleanNum(prevTelemetry.value && prevTelemetry.value.lux)));
      const smokeDelta = computed(() => diffVal(smokeVal.value, cleanNum(prevTelemetry.value && prevTelemetry.value.smokePpm)));

      const windowStats = computed(() => {
        const list = realtimeWindow.value;
        if (!list || !list.length) return null;
        const temps = list.map(i => cleanNum(i.tempC)).filter(v => v !== null);
        const hums = list.map(i => cleanNum(i.humidityPct)).filter(v => v !== null);
        const luxes = list.map(i => cleanNum(i.lux)).filter(v => v !== null);
        const smokes = list.map(i => cleanNum(i.smokePpm)).filter(v => v !== null);
        const avg = (arr, d) => arr.length ? (arr.reduce((a, b) => a + b, 0) / arr.length).toFixed(d) : '--';
        return {
          tempMin: temps.length ? Math.min(...temps).toFixed(1) : '--',
          tempMax: temps.length ? Math.max(...temps).toFixed(1) : '--',
          tempAvg: avg(temps, 1),
          humAvg: avg(hums, 1),
          luxAvg: avg(luxes, 0),
          smokeMax: smokes.length ? Math.round(Math.max(...smokes)) : 0
        };
      });

      function diffVal(curr, prev) {
        if (curr === null || prev === null) return null;
        return curr - prev;
      }

      const isEstop = computed(() => {
        const s = latestTelemetry.value && latestTelemetry.value.safety;
        return typeof s === 'string' && s.toLowerCase() === 'estop';
      });

      const isInterlockTriggered = computed(() => {
        return !!(status.latestInterlock && status.latestInterlock.triggered);
      });

      const interlockReasonsText = computed(() => {
        const reasons = status.latestInterlock && status.latestInterlock.reasons;
        return reasons && reasons.length ? reasons.join('；') : '烟雾或安全状态超限';
      });

      const setInflight = computed(() => {
        return recentCommands.value.some(c => c.op === 'set' && c.state === 'PUBLISHED');
      });

      const isTelemetryStale = computed(() => {
        const ts = status.lastTelemetryAt || (latestTelemetry.value && latestTelemetry.value.timestampMillis) || 0;
        if (!ts) return true;
        return (status.serverTime - ts) > 15000;
      });

      const lastTelemetryAgo = computed(() => {
        const ts = status.lastTelemetryAt || (latestTelemetry.value && latestTelemetry.value.timestampMillis) || 0;
        if (!ts) return '等待遥测接入';
        const sec = Math.max(0, Math.round((status.serverTime - ts) / 1000));
        return sec <= 1 ? '刚刚更新' : `${sec} 秒前更新`;
      });

      const layaPillClass = computed(() => {
        if (status.links.layaActive) return 'is-ok';
        if (status.links.layaEnabled) return 'is-warn';
        return '';
      });

      const layaPillText = computed(() => {
        if (status.links.layaActive) return 'Laya 推理中';
        if (status.links.layaEnabled) return 'Laya 降级规则';
        return '规则模式';
      });

      const llmPillClass = computed(() => {
        if (!status.links.llmEnabled) return '';
        if (!status.links.llmConfigured) return 'is-warn';
        if (status.links.llmInFlight) return 'is-warn';
        return 'is-ok';
      });

      const llmPillText = computed(() => {
        if (!status.links.llmEnabled) return 'DeepSeek 未启用';
        if (!status.links.llmConfigured) return 'DeepSeek 缺 Key';
        if (status.links.llmInFlight) return 'DeepSeek 复核中';
        return 'DeepSeek 就绪';
      });

      const rdsPillClass = computed(() => {
        if (!status.links.rdsEnabled) return '';
        return status.links.rdsHealthy ? 'is-ok' : 'is-warn';
      });

      const rdsPillText = computed(() => {
        if (!status.links.rdsEnabled) return 'RDS 未启用';
        return status.links.rdsHealthy ? 'RDS 正常' : 'RDS 降级';
      });

      const smokeCardClass = computed(() => {
        if (smokeVal.value === null) return '';
        if (smokeVal.value >= status.targets.smokeThresholdPpm) return 'is-danger';
        if (smokeVal.value >= status.targets.smokeThresholdPpm * 0.85) return 'is-warn';
        return 'is-ok';
      });

      const smokeTagClass = computed(() => {
        if (smokeVal.value === null) return 'is-neutral';
        if (smokeVal.value >= status.targets.smokeThresholdPpm) return 'is-danger';
        if (smokeVal.value >= status.targets.smokeThresholdPpm * 0.85) return 'is-warn';
        return 'is-ok';
      });

      const smokeStatusLabel = computed(() => {
        if (smokeVal.value === null) return '未就绪';
        if (smokeVal.value >= status.targets.smokeThresholdPpm) return '超限报警';
        if (smokeVal.value >= status.targets.smokeThresholdPpm * 0.85) return '接近阈值';
        return '安全正常';
      });

      const formattedSelectedPayload = computed(() => {
        if (!selectedAuditEvent.value) return '';
        const raw = selectedAuditEvent.value.payload;
        if (!raw) return '(empty)';
        try {
          return JSON.stringify(JSON.parse(raw), null, 2);
        } catch (_) {
          return raw;
        }
      });

      // 样式与格式化辅助函数
      function fmtNum(v, digits) {
        const n = cleanNum(v);
        return n === null ? '--' : n.toFixed(digits);
      }

      function fmtSigned(v, digits) {
        if (v === null) return '';
        const abs = Math.abs(v);
        if (abs < 0.05) return '±0';
        return (v > 0 ? '▲ +' : '▼ ') + v.toFixed(digits);
      }

      function deltaClass(v) {
        if (v === null || Math.abs(v) < 0.05) return 'is-flat';
        return v > 0 ? 'is-up' : 'is-down';
      }

      function boolClass(val) {
        if (val === true) return 'is-ok';
        if (val === false) return 'is-err';
        return '';
      }

      function boolLabel(val) {
        if (val === true) return '在线';
        if (val === false) return '离线';
        return '未知';
      }

      function metricStatusClass(val, min, max) {
        if (val === null) return '';
        if (val < min || val > max) return 'is-warn';
        return 'is-ok';
      }

      function metricTagClass(val, min, max) {
        if (val === null) return 'is-neutral';
        if (val < min || val > max) return 'is-warn';
        return 'is-ok';
      }

      function metricStatusLabel(val, min, max) {
        if (val === null) return '未就绪';
        if (val < min) return '偏低';
        if (val > max) return '偏高';
        return '达标';
      }

      function safeBandStyle(domainMin, domainMax, min, max) {
        const span = domainMax - domainMin;
        const left = Math.max(0, Math.min(100, ((min - domainMin) / span) * 100));
        const right = Math.max(0, Math.min(100, ((max - domainMin) / span) * 100));
        return { left: left + '%', width: Math.max(2, right - left) + '%' };
      }

      function pinStyle(domainMin, domainMax, val) {
        const pct = Math.max(0, Math.min(100, ((val - domainMin) / (domainMax - domainMin)) * 100));
        return { left: pct + '%' };
      }

      function pctWidth(val) {
        const n = cleanNum(val);
        return (n === null ? 0 : Math.max(0, Math.min(100, n * 100))) + '%';
      }

      function actionBoxClass(action) {
        if (action === 'ACT') return 'is-act';
        if (action === 'ESCALATE') return 'is-escalate';
        return 'is-noop';
      }

      function actionTagClass(action) {
        if (action === 'ACT') return 'is-primary';
        if (action === 'ESCALATE') return 'is-warn';
        return 'is-ok';
      }

      function actionDesc(action) {
        if (action === 'ACT') return '边缘置信度达标，执行本地自治策略';
        if (action === 'ESCALATE') return '不确定性偏高或代价受限，升级华为云大模型复核';
        return '环境在目标区间内，保持稳态观察';
      }

      function cmdStateClass(state) {
        if (state === 'APPLIED' || state === 'ACCEPTED') return 'is-ok';
        if (state === 'PUBLISHED' || state === 'PENDING') return 'is-primary';
        return 'is-danger';
      }

      function eventTypeClass(type) {
        if (type === 'device_event' || type === 'watch_alert') return 'is-danger';
        if (type === 'assessment' || type === 'llm_review' || type === 'llm_chat' || type === 'watch_alert_llm') return 'is-primary';
        if (type === 'command' || type === 'ack' || type === 'llm_adopt' || type === 'llm_chat_adopt') return 'is-ok';
        if (type === 'device_status' || type === 'watch_rule_update') return 'is-warn';
        return 'is-neutral';
      }

      function llmRiskClass(level) {
        if (level === 'CRITICAL' || level === 'HIGH') return 'is-danger';
        if (level === 'MEDIUM') return 'is-warn';
        return 'is-ok';
      }

      function llmStatusClass(st) {
        if (st === 'ADOPTED') return 'is-ok';
        if (st === 'FAILED') return 'is-danger';
        if (st === 'DISMISSED') return 'is-neutral';
        return 'is-warn';
      }

      function llmStatusLabel(st) {
        if (st === 'ADOPTED') return '已采纳';
        if (st === 'FAILED') return '调用失败';
        if (st === 'DISMISSED') return '已忽略';
        return '待人工确认';
      }

      function summarizeEvent(ev) {
        if (!ev || !ev.payload) return '--';
        try {
          const obj = JSON.parse(ev.payload);
          if (ev.eventType === 'device_event') {
            return `${obj.code || ''} ${obj.message || ''}`.trim();
          }
          if (ev.eventType === 'assessment' && obj.assessment) {
            return `${obj.assessment.action}（置信度 ${fmtNum(obj.assessment.confidence, 2)}，风险 ${fmtNum(obj.assessment.degradeRisk, 2)}）`;
          }
          if (ev.eventType === 'llm_review' || ev.eventType === 'llm_adopt') {
            return `[${obj.model || 'LLM'}] ${obj.recommendedAction || ''} · ${obj.diagnosis || obj.error || ''}`.trim();
          }
          if (ev.eventType === 'watch_alert') {
            return obj.message || `盯盘预警 ${obj.ruleName || ''}`;
          }
          if (ev.eventType === 'llm_chat' || ev.eventType === 'llm_chat_error') {
            return `${obj.userMessage || ''} → ${obj.reply || obj.error || ''}`.slice(0, 90);
          }
          if (ev.eventType === 'watch_rule_update') {
            return `盯盘规则变更：新增 ${(obj.added || []).length} 条，移除 ${(obj.removedIds || []).length} 条`;
          }
          if (ev.eventType === 'command' || ev.eventType === 'ack') {
            return `${(obj.op || '').toUpperCase()} ${obj.id || ''} -> ${obj.state || obj.ackStatus || ''}`;
          }
          return ev.payload.slice(0, 80);
        } catch (_) {
          return String(ev.payload).slice(0, 80);
        }
      }

      function cmdLatency(cmd) {
        if (!cmd || !cmd.createdAt || !cmd.updatedAt) return '--';
        const diff = cmd.updatedAt - cmd.createdAt;
        if (diff <= 0) return '<1ms';
        return diff < 1000 ? `${diff}ms` : `${(diff / 1000).toFixed(2)}s`;
      }

      // 图表渲染：实时四通道双 Y 轴折线图
      function renderRealtimeChart() {
        if (!realtimeChartEl.value || activeTab.value !== 'overview') return;
        if (!realtimeChart) {
          realtimeChart = echarts.init(realtimeChartEl.value);
        }
        const list = [...realtimeWindow.value].reverse();
        const times = list.map(item => formatTime(item.timestampMillis));
        const temps = list.map(item => cleanNum(item.tempC));
        const hums = list.map(item => cleanNum(item.humidityPct));
        const luxes = list.map(item => cleanNum(item.lux));
        const smokes = list.map(item => cleanNum(item.smokePpm));

        realtimeChart.setOption({
          animation: false,
          color: ['#5E7CE0', '#24A986', '#FA9841', '#C7000B'],
          tooltip: {
            trigger: 'axis',
            backgroundColor: '#252B3A',
            borderWidth: 0,
            textStyle: { color: '#FFFFFF', fontSize: 12 }
          },
          legend: {
            top: 0,
            left: 'center',
            icon: 'roundRect',
            itemWidth: 10,
            itemHeight: 4,
            textStyle: { color: '#575D6C', fontSize: 12 }
          },
          grid: { left: 46, right: 46, top: 44, bottom: 26 },
          xAxis: {
            type: 'category',
            data: times,
            axisLine: { lineStyle: { color: '#DFE1E6' } },
            axisLabel: { color: '#8A8E99', fontSize: 11 }
          },
          yAxis: [
            {
              type: 'value',
              name: '°C',
              nameGap: 10,
              nameTextStyle: { color: '#8A8E99', fontSize: 11 },
              min: (v) => Math.floor(Math.min(Number.isFinite(v.min) ? v.min - 1.5 : 18, 18)),
              max: (v) => Math.ceil(Math.max(Number.isFinite(v.max) ? v.max + 1.5 : 26, 26)),
              splitLine: { lineStyle: { color: '#EBEEF5', type: 'dashed' } },
              axisLabel: { color: '#8A8E99', fontSize: 11 }
            },
            {
              type: 'value',
              name: '%',
              nameGap: 10,
              min: 0,
              max: 100,
              nameTextStyle: { color: '#8A8E99', fontSize: 11 },
              splitLine: { show: false },
              axisLabel: { color: '#8A8E99', fontSize: 11 }
            }
          ],
          series: [
            {
              name: '温度 (°C)',
              type: 'line',
              yAxisIndex: 0,
              smooth: 0.25,
              showSymbol: false,
              lineStyle: { width: 2.2 },
              areaStyle: { color: 'rgba(94, 124, 224, 0.09)' },
              data: temps
            },
            {
              name: '湿度 (%)',
              type: 'line',
              yAxisIndex: 1,
              smooth: 0.25,
              showSymbol: false,
              lineStyle: { width: 1.8 },
              data: hums
            },
            {
              name: '亮度 (%)',
              type: 'line',
              yAxisIndex: 1,
              smooth: 0.25,
              showSymbol: false,
              lineStyle: { width: 1.6 },
              data: luxes
            },
            {
              name: '烟雾 (%)',
              type: 'line',
              yAxisIndex: 1,
              smooth: 0.2,
              showSymbol: false,
              lineStyle: { width: 2.2 },
              markLine: {
                silent: true,
                symbol: 'none',
                lineStyle: { color: '#C7000B', type: 'dashed', width: 1.4 },
                label: { formatter: '烟雾联锁 50%', color: '#C7000B', fontSize: 11, position: 'insideEndTop' },
                data: [{ yAxis: status.targets.smokeThresholdPpm || 50 }]
              },
              data: smokes
            }
          ]
        });
      }

      // 图表渲染：历史遥测回放图（带 dataZoom）
      function renderHistoryChart() {
        if (!historyChartEl.value || activeTab.value !== 'history' || historyError.value) return;
        if (!historyChart) {
          historyChart = echarts.init(historyChartEl.value);
        }
        const list = [...historyItems.value].reverse();
        const times = list.map(r => formatDateTime(r.receivedAt).slice(5));
        const temps = list.map(r => cleanNum(r.tempC));
        const hums = list.map(r => cleanNum(r.humidityPct));
        const luxes = list.map(r => cleanNum(r.lightLux));
        const smokes = list.map(r => cleanNum(r.smokePct));

        const decisionMarks = [];
        list.forEach((r, idx) => {
          if (r.decisionAction === 'ACT' || r.decisionAction === 'ESCALATE') {
            decisionMarks.push({
              name: r.decisionAction,
              coord: [idx, cleanNum(r.tempC) ?? 22],
              value: r.decisionAction === 'ACT' ? 'ACT' : 'ESC',
              itemStyle: { color: r.decisionAction === 'ACT' ? '#5E7CE0' : '#FA9841' }
            });
          }
        });

        historyChart.setOption({
          color: ['#5E7CE0', '#24A986', '#FA9841', '#C7000B'],
          tooltip: {
            trigger: 'axis',
            backgroundColor: '#252B3A',
            borderWidth: 0,
            textStyle: { color: '#FFFFFF', fontSize: 12 }
          },
          legend: { top: 0, left: 'center', textStyle: { color: '#575D6C', fontSize: 12 } },
          grid: { left: 48, right: 48, top: 46, bottom: 64 },
          dataZoom: [
            { type: 'inside' },
            { type: 'slider', height: 22, bottom: 12, borderColor: '#DFE1E6' }
          ],
          xAxis: {
            type: 'category',
            data: times,
            axisLine: { lineStyle: { color: '#DFE1E6' } },
            axisLabel: { color: '#8A8E99', fontSize: 11 }
          },
          yAxis: [
            {
              type: 'value',
              name: '°C',
              nameGap: 10,
              min: (v) => Math.floor(Math.min(Number.isFinite(v.min) ? v.min - 1.5 : 18, 18)),
              max: (v) => Math.ceil(Math.max(Number.isFinite(v.max) ? v.max + 1.5 : 26, 26)),
              splitLine: { lineStyle: { color: '#EBEEF5', type: 'dashed' } },
              axisLabel: { color: '#8A8E99', fontSize: 11 }
            },
            {
              type: 'value',
              name: '%',
              nameGap: 10,
              min: 0,
              max: 100,
              splitLine: { show: false },
              axisLabel: { color: '#8A8E99', fontSize: 11 }
            }
          ],
          series: [
            {
              name: '温度 (°C)',
              type: 'line',
              yAxisIndex: 0,
              smooth: 0.2,
              showSymbol: false,
              data: temps,
              markPoint: decisionMarks.length <= 40 ? { symbolSize: 34, data: decisionMarks } : undefined
            },
            { name: '湿度 (%)', type: 'line', yAxisIndex: 1, smooth: 0.2, showSymbol: false, data: hums },
            { name: '亮度 (%)', type: 'line', yAxisIndex: 1, smooth: 0.2, showSymbol: false, data: luxes },
            {
              name: '烟雾 (%)',
              type: 'line',
              yAxisIndex: 1,
              smooth: 0.2,
              showSymbol: false,
              markLine: {
                silent: true,
                symbol: 'none',
                lineStyle: { color: '#C7000B', type: 'dashed' },
                data: [{ yAxis: status.targets.smokeThresholdPpm || 50 }]
              },
              data: smokes
            }
          ]
        }, true);
      }

      // 图表渲染：帕累托门控曲线
      function renderParetoChart() {
        if (!paretoChartEl.value || activeTab.value !== 'pareto') return;
        if (!paretoChart) {
          paretoChart = echarts.init(paretoChartEl.value);
        }
        const risk = simResult.value ? simResult.value.degradeRisk : 0.6;
        const conf = simResult.value ? simResult.value.confidence : 0.85;
        const xs = [];
        const actLine = [];
        const escLine = [];
        const actLoss = +(risk * sim.costWrongAct).toFixed(3);
        let closestLabel = '1.0';
        let closestDist = Infinity;
        for (let c = 0.2; c <= 10.01; c += 0.4) {
          const cv = +c.toFixed(1);
          const label = cv.toFixed(1);
          xs.push(label);
          actLine.push(actLoss);
          escLine.push(+(cv * (1 + (1 - conf))).toFixed(3));
          const dist = Math.abs(cv - sim.escalateCost);
          if (dist < closestDist) {
            closestDist = dist;
            closestLabel = label;
          }
        }

        paretoChart.setOption({
          color: ['#C7000B', '#5E7CE0'],
          tooltip: { trigger: 'axis' },
          legend: { top: 0, left: 'center', textStyle: { color: '#575D6C', fontSize: 12 } },
          grid: { left: 48, right: 24, top: 46, bottom: 38 },
          xAxis: {
            type: 'category',
            name: 'escalateCost',
            nameLocation: 'middle',
            nameGap: 24,
            data: xs,
            axisLine: { lineStyle: { color: '#DFE1E6' } },
            axisLabel: { color: '#8A8E99', fontSize: 11 }
          },
          yAxis: {
            type: 'value',
            name: '期望损失',
            splitLine: { lineStyle: { color: '#EBEEF5', type: 'dashed' } },
            axisLabel: { color: '#8A8E99', fontSize: 11 }
          },
          series: [
            {
              name: '本地动作期望损失 (actLoss)',
              type: 'line',
              lineStyle: { width: 2.2, type: 'dashed' },
              showSymbol: false,
              data: actLine
            },
            {
              name: '云端升级损失 (escalateLoss)',
              type: 'line',
              lineStyle: { width: 2.4 },
              showSymbol: false,
              areaStyle: { color: 'rgba(94, 124, 224, 0.08)' },
              markLine: {
                silent: true,
                symbol: 'none',
                lineStyle: { color: '#24A986', width: 2 },
                label: { formatter: `当前点 ${sim.escalateCost}`, color: '#167F63', fontSize: 11, position: 'insideMiddleTop' },
                data: [{ xAxis: closestLabel }]
              },
              data: escLine
            }
          ]
        }, true);
      }

      // 实时轮询主循环（2s）
      async function pollRealtime() {
        try {
          const [dash, win, cmds] = await Promise.all([
            apiJson('/api/dashboard/status'),
            apiJson('/api/telemetry/window?limit=60'),
            apiJson('/api/command/recent?limit=20')
          ]);

          status.serverTime = dash.serverTime || Date.now();
          status.lastTelemetryAt = dash.lastTelemetryAt || 0;
          if (dash.links) Object.assign(status.links, dash.links);
          status.latestTelemetry = dash.latestTelemetry || null;
          status.latestAssessment = dash.latestAssessment || null;
          status.gateMetrics = dash.gateMetrics || null;
          status.latestInterlock = dash.latestInterlock || null;
          status.lastDeviceEvent = dash.lastDeviceEvent || null;
          status.latestLlmReview = dash.latestLlmReview || null;
          if (dash.targets) Object.assign(status.targets, dash.targets);
          if (dash.operatingPoint) Object.assign(status.operatingPoint, dash.operatingPoint);
          if (dash.persistenceStats) Object.assign(status.persistenceStats, dash.persistenceStats);

          realtimeWindow.value = Array.isArray(win) ? win : [];
          recentCommands.value = Array.isArray(cmds) ? cmds : [];

          // 首次拿到硬件实测执行器时初始化滑块，用户手动修改后不再抢写
          const latest = latestTelemetry.value;
          if (latest && !slidersInitialized.value && !slidersDirty.value) {
            const w = cleanNum(latest.windowPct);
            const f = cleanNum(latest.fanPct);
            const l = cleanNum(latest.lightPct);
            if (w !== null && f !== null && l !== null) {
              cmdTarget.windowPct = Math.round(w);
              cmdTarget.fanPct = Math.round(f);
              cmdTarget.lightPct = Math.round(l);
              slidersInitialized.value = true;
            }
          }

          // 同步追踪当前命令状态与后续 seq 物理复核
          if (activeCommand.value) {
            const updated = recentCommands.value.find(c => c.id === activeCommand.value.id);
            if (updated) {
              activeCommand.value = updated;
            }
            if (activeCommand.value.state === 'APPLIED' && !activeCommandVerifiedSeq.value && latest) {
              const curSeq = latest.seq;
              const beforeSeq = activeCommandBeforeSeq.value;
              const seqAdvanced = curSeq != null && (beforeSeq == null || curSeq > beforeSeq || curSeq < beforeSeq);
              if (seqAdvanced) {
                const expectedW = activeCommand.value.op === 'stop' ? 0 : activeCommand.value.windowPct;
                const expectedF = activeCommand.value.op === 'stop' ? 0 : activeCommand.value.fanPct;
                const expectedL = activeCommand.value.op === 'stop' ? 0 : activeCommand.value.lightPct;
                if (Math.round(cleanNum(latest.windowPct) ?? -1) === expectedW
                    && Math.round(cleanNum(latest.fanPct) ?? -1) === expectedF
                    && Math.round(cleanNum(latest.lightPct) ?? -1) === expectedL) {
                  activeCommandVerifiedSeq.value = curSeq;
                }
              }
            }
          }

          // 开启 RDS 时顺带拉取总览最近事件流
          if (status.links.rdsEnabled && status.links.rdsHealthy && activeTab.value === 'overview') {
            apiJson('/api/history/events?excludeNoop=true&limit=10')
              .then(res => { overviewEvents.value = (res && res.items) || []; })
              .catch(() => {});
          }

          // 按版本号同步 DeepSeek 对话与自定义盯盘状态（零冗余轮询，有新预警秒级推送）
          const summary = dash.assistantSummary;
          if (summary && (!assistantInitialized || summary.stateVersion !== lastAssistantVersion)) {
            syncAssistantState();
          }

          nextTick(() => renderRealtimeChart());
        } catch (err) {
          // 轮询失败保持静默降级，避免反复弹窗
          console.warn('实时轮询失败:', err.message);
        }
      }

      // 控制指令操作
      function applyPreset(w, f, l) {
        cmdTarget.windowPct = w;
        cmdTarget.fanPct = f;
        cmdTarget.lightPct = l;
        slidersDirty.value = true;
      }

      function syncSlidersFromHardware() {
        const w = actualWindow.value;
        const f = actualFan.value;
        const l = actualLight.value;
        if (w === null && f === null && l === null) {
          pushToast('暂无硬件执行器实测值', 'warn');
          return;
        }
        cmdTarget.windowPct = Math.round(w ?? 0);
        cmdTarget.fanPct = Math.round(f ?? 0);
        cmdTarget.lightPct = Math.round(l ?? 0);
        slidersDirty.value = false;
        pushToast('已同步硬件当前实际开度', 'success');
      }

      function clampPct(v) {
        const n = Math.round(Number(v) || 0);
        return Math.max(0, Math.min(100, n));
      }

      async function sendSetCommand() {
        if (isEstop.value) {
          pushToast('硬件急停已锁存，禁止下发 SET 指令', 'error');
          return;
        }
        const payload = {
          op: 'set',
          window_pct: clampPct(cmdTarget.windowPct),
          fan_pct: clampPct(cmdTarget.fanPct),
          light_pct: clampPct(cmdTarget.lightPct),
          reason: 'console manual set'
        };
        sendingSet.value = true;
        activeCommandBeforeSeq.value = latestTelemetry.value ? latestTelemetry.value.seq : null;
        activeCommandVerifiedSeq.value = null;
        try {
          const res = await apiJson('/api/command', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(payload)
          });
          activeCommand.value = res.command || null;
          activeCommandMessage.value = res.message || '';
          if (res.published) {
            slidersDirty.value = false;
            pushToast(`指令已下发 (${res.command.id})，等待 STM32 ACK`, 'success');
          } else {
            pushToast(`指令未下发：${res.message}`, 'error');
          }
          pollRealtime();
        } catch (err) {
          pushToast(`下发失败：${err.message}`, 'error');
        } finally {
          sendingSet.value = false;
        }
      }

      async function sendGetTelemetry() {
        sendingGet.value = true;
        try {
          const res = await apiJson('/api/command', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ op: 'get', reason: 'console manual get' })
          });
          if (res.published) {
            pushToast('已发送 GET，ESP32 将立即突破 5 秒节流上报遥测', 'success');
          } else {
            pushToast(`GET 下发失败：${res.message}`, 'warn');
          }
          setTimeout(pollRealtime, 600);
        } catch (err) {
          pushToast(`拉取请求异常：${err.message}`, 'error');
        } finally {
          sendingGet.value = false;
        }
      }

      function openStopModal() {
        if (stopDialogEl.value && !stopDialogEl.value.open) {
          stopDialogEl.value.returnValue = '';
          stopDialogEl.value.showModal();
        }
      }

      function onStopDialogSubmit() {
        // 交由 close 监听统一读取 returnValue
      }

      async function executeStopCommand() {
        sendingStop.value = true;
        activeCommandBeforeSeq.value = latestTelemetry.value ? latestTelemetry.value.seq : null;
        activeCommandVerifiedSeq.value = null;
        try {
          const res = await apiJson('/api/command', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ op: 'stop', reason: 'console emergency stop' })
          });
          activeCommand.value = res.command || null;
          activeCommandMessage.value = res.message || '';
          if (res.published) {
            cmdTarget.windowPct = 0;
            cmdTarget.fanPct = 0;
            cmdTarget.lightPct = 0;
            slidersDirty.value = false;
            pushToast('紧急停止 (STOP) 已抢占下发，执行器归零中', 'warn');
          } else {
            pushToast(`急停下发失败：${res.message}`, 'error');
          }
          pollRealtime();
        } catch (err) {
          pushToast(`急停请求失败：${err.message}`, 'error');
        } finally {
          sendingStop.value = false;
        }
      }

      async function toggleAutoCommand() {
        const next = !status.links.autoCommandEnabled;
        togglingAuto.value = true;
        try {
          const res = await apiJson('/api/dashboard/auto-command', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ enabled: next })
          });
          status.links.autoCommandEnabled = !!res.autoCommandEnabled;
          pushToast(
            status.links.autoCommandEnabled
              ? '已开启 Laya 自动闭环控制：高置信度 ACT 与联锁将自动下发'
              : '已切换至人工观察模式：仅评估与审计，不自动下发',
            status.links.autoCommandEnabled ? 'warn' : 'success'
          );
        } catch (err) {
          pushToast(`切换失败：${err.message}`, 'error');
        } finally {
          togglingAuto.value = false;
        }
      }

      // DeepSeek 云端大模型复核与模式 A 一键采纳
      async function triggerLlmReview(fromSandbox) {
        llmRequesting.value = true;
        let body = {};
        if (fromSandbox) {
          const telemetry = {
            humidityPct: sim.humidityPct,
            lux: sim.lux,
            smokePpm: sim.smokePpm,
            gasPpm: 0,
            safety: 'ok',
            timestampMillis: Date.now()
          };
          if (!sim.tempMissing) telemetry.tempC = sim.tempC;
          body = { telemetry };
        }
        try {
          const rec = await apiJson('/api/llm/review', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(body)
          });
          status.latestLlmReview = rec;
          if (rec.status === 'FAILED') {
            pushToast(`DeepSeek 复核失败：${rec.error}`, 'error');
          } else {
            pushToast(`DeepSeek 复核完成：建议 ${rec.recommendedAction}（${rec.diagnosis}）`, 'success');
            if (fromSandbox) {
              activeTab.value = 'overview';
              // 按版本号同步 DeepSeek 对话与自定义盯盘状态（零冗余轮询，有新预警秒级推送）
          const summary = dash.assistantSummary;
          if (summary && (!assistantInitialized || summary.stateVersion !== lastAssistantVersion)) {
            syncAssistantState();
          }

          nextTick(() => renderRealtimeChart());
            }
          }
        } catch (err) {
          pushToast(`无法触发云端复核：${err.message}`, 'warn');
        } finally {
          llmRequesting.value = false;
        }
      }

      async function adoptLlmReview(review) {
        if (!review || !review.id) return;
        llmActing.value = true;
        activeCommandBeforeSeq.value = latestTelemetry.value ? latestTelemetry.value.seq : null;
        activeCommandVerifiedSeq.value = null;
        try {
          const res = await apiJson(`/api/llm/reviews/${encodeURIComponent(review.id)}/adopt`, {
            method: 'POST'
          });
          status.latestLlmReview = res.review || review;
          if (res.commandResult && res.commandResult.command) {
            activeCommand.value = res.commandResult.command;
            activeCommandMessage.value = res.commandResult.message || '已采纳 DeepSeek 建议并下发';
            pushToast(`已采纳建议并下发指令 (${res.commandResult.command.id})`, 'success');
          } else {
            pushToast('已确认采纳建议（保持观察）', 'success');
          }
          pollRealtime();
        } catch (err) {
          pushToast(`采纳执行失败：${err.message}`, 'error');
        } finally {
          llmActing.value = false;
        }
      }

      // ==================== DeepSeek 对话控制、自定义盯盘与系统提示词 ====================
      function scrollChatToBottom() {
        nextTick(() => {
          if (chatStreamEl.value) {
            chatStreamEl.value.scrollTop = chatStreamEl.value.scrollHeight;
          }
        });
      }

      function applyAssistantState(data) {
        if (!data) return;
        const prevCount = chatMessages.value.length;
        lastAssistantVersion = data.stateVersion || lastAssistantVersion;
        watchRules.value = Array.isArray(data.rules) ? data.rules : [];
        chatMessages.value = Array.isArray(data.messages) ? data.messages : [];
        watchAlerts.value = Array.isArray(data.alerts) ? data.alerts : [];
        unreadAlertCount.value = Number(data.unreadAlertCount || 0);

        // 首次加载只登记已有预警 ID，后续新增未读预警主动弹出 Toast 通知
        if (!assistantInitialized) {
          watchAlerts.value.forEach(a => seenAlertIds.add(a.id));
          assistantInitialized = true;
        } else {
          watchAlerts.value.forEach(a => {
            if (!seenAlertIds.has(a.id)) {
              seenAlertIds.add(a.id);
              if (!a.acknowledged) {
                pushToast(`盯盘预警：${a.message}`, a.severity === 'CRITICAL' ? 'error' : 'warn');
              }
            }
          });
        }
        if (chatMessages.value.length > prevCount) {
          scrollChatToBottom();
        }
      }

      async function syncAssistantState() {
        try {
          const data = await apiJson('/api/llm/assistant/state');
          applyAssistantState(data);
        } catch (err) {
          console.warn('同步 DeepSeek 助手状态失败:', err.message);
        }
      }

      function onChatKeydown(event) {
        if (event.key === 'Enter' && !event.shiftKey) {
          event.preventDefault();
          // IME 安全守卫：中文输入法组词按 Enter 上屏时不误提交（含 Safari keyCode 229 兼容）
          if (event.isComposing || event.keyCode === 229) {
            return;
          }
          sendLlmChat();
        }
      }

      function sendQuickPrompt(text) {
        llmChatInput.value = text;
        sendLlmChat();
      }

      async function sendLlmChat() {
        const text = (llmChatInput.value || '').trim();
        if (!text || llmChatSending.value) return;
        llmChatSending.value = true;
        llmChatInput.value = '';
        try {
          const res = await apiJson('/api/llm/chat', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ message: text })
          });
          if (res && res.state) {
            applyAssistantState(res.state);
          } else {
            await syncAssistantState();
          }
          const reply = res && res.assistantMessage;
          if (reply && reply.addedRules && reply.addedRules.length) {
            pushToast(`已下沉 ${reply.addedRules.length} 条自定义盯盘规则至边缘实时巡检`, 'success');
          } else if (reply && reply.error) {
            pushToast(`DeepSeek 调用失败：${reply.error}`, 'error');
          }
          scrollChatToBottom();
        } catch (err) {
          llmChatInput.value = text;
          pushToast(`发送失败：${err.message}`, 'warn');
        } finally {
          llmChatSending.value = false;
        }
      }

      async function clearLlmChat() {
        try {
          const data = await apiJson('/api/llm/chat', { method: 'DELETE' });
          applyAssistantState(data);
          pushToast('已清空对话记录（活跃盯盘规则已保留）', 'info');
        } catch (err) {
          pushToast(`清空失败：${err.message}`, 'error');
        }
      }

      async function adoptChatAction(msg) {
        if (!msg || !msg.id) return;
        llmChatActing.value = true;
        activeCommandBeforeSeq.value = latestTelemetry.value ? latestTelemetry.value.seq : null;
        activeCommandVerifiedSeq.value = null;
        try {
          const res = await apiJson(`/api/llm/chat/${encodeURIComponent(msg.id)}/adopt`, { method: 'POST' });
          if (res && res.commandResult && res.commandResult.command) {
            activeCommand.value = res.commandResult.command;
            activeCommandMessage.value = res.commandResult.message || '已采纳 DeepSeek 对话建议并下发';
            pushToast(`已采纳执行 (${res.commandResult.command.id})`, 'success');
          }
          await syncAssistantState();
          pollRealtime();
        } catch (err) {
          pushToast(`采纳执行失败：${err.message}`, 'error');
        } finally {
          llmChatActing.value = false;
        }
      }

      async function dismissChatAction(msg) {
        if (!msg || !msg.id) return;
        llmChatActing.value = true;
        try {
          await apiJson(`/api/llm/chat/${encodeURIComponent(msg.id)}/dismiss`, { method: 'POST' });
          await syncAssistantState();
          pushToast('已忽略该条建议', 'info');
        } catch (err) {
          pushToast(`操作失败：${err.message}`, 'error');
        } finally {
          llmChatActing.value = false;
        }
      }

      async function toggleWatchRule(rule) {
        if (!rule || !rule.id) return;
        try {
          const updated = await apiJson(`/api/llm/watch-rules/${encodeURIComponent(rule.id)}/toggle`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ enabled: !rule.enabled })
          });
          await syncAssistantState();
          pushToast(`${updated.name} 已${updated.enabled ? '恢复盯盘' : '暂停'}`, 'info');
        } catch (err) {
          pushToast(`切换失败：${err.message}`, 'error');
        }
      }

      async function deleteWatchRule(rule) {
        if (!rule || !rule.id) return;
        try {
          await apiJson(`/api/llm/watch-rules/${encodeURIComponent(rule.id)}`, { method: 'DELETE' });
          await syncAssistantState();
          pushToast(`已删除盯盘规则：${rule.name}`, 'info');
        } catch (err) {
          pushToast(`删除失败：${err.message}`, 'error');
        }
      }

      async function ackWatchAlerts(alertId) {
        try {
          await apiJson('/api/llm/alerts/ack', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(alertId ? { id: alertId } : {})
          });
          await syncAssistantState();
        } catch (err) {
          pushToast(`标记已阅失败：${err.message}`, 'error');
        }
      }

      async function refreshSystemPromptInfo() {
        loadingPrompt.value = true;
        try {
          const info = await apiJson('/api/llm/system-prompt');
          Object.assign(systemPromptInfo, info || {});
          extraPromptDraft.value = systemPromptInfo.extraPrompt || '';
        } catch (err) {
          pushToast(`读取系统提示词失败：${err.message}`, 'error');
        } finally {
          loadingPrompt.value = false;
        }
      }

      async function openPromptModal() {
        await refreshSystemPromptInfo();
        if (promptDialogEl.value && !promptDialogEl.value.open) {
          promptDialogEl.value.returnValue = '';
          promptDialogEl.value.showModal();
        }
      }

      function closePromptModal() {
        if (promptDialogEl.value && promptDialogEl.value.open) {
          promptDialogEl.value.close();
        }
      }

      async function saveExtraSystemPrompt() {
        savingPrompt.value = true;
        try {
          const info = await apiJson('/api/llm/system-prompt', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ extraPrompt: extraPromptDraft.value })
          });
          Object.assign(systemPromptInfo, info || {});
          pushToast('附加系统提示词已保存并实时注入 DeepSeek', 'success');
        } catch (err) {
          pushToast(`保存失败：${err.message}`, 'error');
        } finally {
          savingPrompt.value = false;
        }
      }

      async function dismissLlmReview(review) {
        if (!review || !review.id) return;
        llmActing.value = true;
        try {
          const res = await apiJson(`/api/llm/reviews/${encodeURIComponent(review.id)}/dismiss`, {
            method: 'POST'
          });
          status.latestLlmReview = res;
          pushToast('已忽略该条云端复核建议', 'info');
        } catch (err) {
          pushToast(`操作失败：${err.message}`, 'error');
        } finally {
          llmActing.value = false;
        }
      }

      // ==================== DeepSeek 对话控制、自定义盯盘与系统提示词 ====================
      function scrollChatToBottom() {
        nextTick(() => {
          if (chatStreamEl.value) {
            chatStreamEl.value.scrollTop = chatStreamEl.value.scrollHeight;
          }
        });
      }

      function applyAssistantState(data) {
        if (!data) return;
        const prevCount = chatMessages.value.length;
        lastAssistantVersion = data.stateVersion || lastAssistantVersion;
        watchRules.value = Array.isArray(data.rules) ? data.rules : [];
        chatMessages.value = Array.isArray(data.messages) ? data.messages : [];
        watchAlerts.value = Array.isArray(data.alerts) ? data.alerts : [];
        unreadAlertCount.value = Number(data.unreadAlertCount || 0);

        // 首次加载只登记已有预警 ID，后续新增未读预警主动弹出 Toast 通知
        if (!assistantInitialized) {
          watchAlerts.value.forEach(a => seenAlertIds.add(a.id));
          assistantInitialized = true;
        } else {
          watchAlerts.value.forEach(a => {
            if (!seenAlertIds.has(a.id)) {
              seenAlertIds.add(a.id);
              if (!a.acknowledged) {
                pushToast(`盯盘预警：${a.message}`, a.severity === 'CRITICAL' ? 'error' : 'warn');
              }
            }
          });
        }
        if (chatMessages.value.length > prevCount) {
          scrollChatToBottom();
        }
      }

      async function syncAssistantState() {
        try {
          const data = await apiJson('/api/llm/assistant/state');
          applyAssistantState(data);
        } catch (err) {
          console.warn('同步 DeepSeek 助手状态失败:', err.message);
        }
      }

      function onChatKeydown(event) {
        if (event.key === 'Enter' && !event.shiftKey) {
          event.preventDefault();
          // IME 安全守卫：中文输入法组词按 Enter 上屏时不误提交（含 Safari keyCode 229 兼容）
          if (event.isComposing || event.keyCode === 229) {
            return;
          }
          sendLlmChat();
        }
      }

      function sendQuickPrompt(text) {
        llmChatInput.value = text;
        sendLlmChat();
      }

      async function sendLlmChat() {
        const text = (llmChatInput.value || '').trim();
        if (!text || llmChatSending.value) return;
        llmChatSending.value = true;
        llmChatInput.value = '';
        try {
          const res = await apiJson('/api/llm/chat', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ message: text })
          });
          if (res && res.state) {
            applyAssistantState(res.state);
          } else {
            await syncAssistantState();
          }
          const reply = res && res.assistantMessage;
          if (reply && reply.addedRules && reply.addedRules.length) {
            pushToast(`已下沉 ${reply.addedRules.length} 条自定义盯盘规则至边缘实时巡检`, 'success');
          } else if (reply && reply.error) {
            pushToast(`DeepSeek 调用失败：${reply.error}`, 'error');
          }
          scrollChatToBottom();
        } catch (err) {
          llmChatInput.value = text;
          pushToast(`发送失败：${err.message}`, 'warn');
        } finally {
          llmChatSending.value = false;
        }
      }

      async function clearLlmChat() {
        try {
          const data = await apiJson('/api/llm/chat', { method: 'DELETE' });
          applyAssistantState(data);
          pushToast('已清空对话记录（活跃盯盘规则已保留）', 'info');
        } catch (err) {
          pushToast(`清空失败：${err.message}`, 'error');
        }
      }

      async function adoptChatAction(msg) {
        if (!msg || !msg.id) return;
        llmChatActing.value = true;
        activeCommandBeforeSeq.value = latestTelemetry.value ? latestTelemetry.value.seq : null;
        activeCommandVerifiedSeq.value = null;
        try {
          const res = await apiJson(`/api/llm/chat/${encodeURIComponent(msg.id)}/adopt`, { method: 'POST' });
          if (res && res.commandResult && res.commandResult.command) {
            activeCommand.value = res.commandResult.command;
            activeCommandMessage.value = res.commandResult.message || '已采纳 DeepSeek 对话建议并下发';
            pushToast(`已采纳执行 (${res.commandResult.command.id})`, 'success');
          }
          await syncAssistantState();
          pollRealtime();
        } catch (err) {
          pushToast(`采纳执行失败：${err.message}`, 'error');
        } finally {
          llmChatActing.value = false;
        }
      }

      async function dismissChatAction(msg) {
        if (!msg || !msg.id) return;
        llmChatActing.value = true;
        try {
          await apiJson(`/api/llm/chat/${encodeURIComponent(msg.id)}/dismiss`, { method: 'POST' });
          await syncAssistantState();
          pushToast('已忽略该条建议', 'info');
        } catch (err) {
          pushToast(`操作失败：${err.message}`, 'error');
        } finally {
          llmChatActing.value = false;
        }
      }

      async function toggleWatchRule(rule) {
        if (!rule || !rule.id) return;
        try {
          const updated = await apiJson(`/api/llm/watch-rules/${encodeURIComponent(rule.id)}/toggle`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ enabled: !rule.enabled })
          });
          await syncAssistantState();
          pushToast(`${updated.name} 已${updated.enabled ? '恢复盯盘' : '暂停'}`, 'info');
        } catch (err) {
          pushToast(`切换失败：${err.message}`, 'error');
        }
      }

      async function deleteWatchRule(rule) {
        if (!rule || !rule.id) return;
        try {
          await apiJson(`/api/llm/watch-rules/${encodeURIComponent(rule.id)}`, { method: 'DELETE' });
          await syncAssistantState();
          pushToast(`已删除盯盘规则：${rule.name}`, 'info');
        } catch (err) {
          pushToast(`删除失败：${err.message}`, 'error');
        }
      }

      async function ackWatchAlerts(alertId) {
        try {
          await apiJson('/api/llm/alerts/ack', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(alertId ? { id: alertId } : {})
          });
          await syncAssistantState();
        } catch (err) {
          pushToast(`标记已阅失败：${err.message}`, 'error');
        }
      }

      async function refreshSystemPromptInfo() {
        loadingPrompt.value = true;
        try {
          const info = await apiJson('/api/llm/system-prompt');
          Object.assign(systemPromptInfo, info || {});
          extraPromptDraft.value = systemPromptInfo.extraPrompt || '';
        } catch (err) {
          pushToast(`读取系统提示词失败：${err.message}`, 'error');
        } finally {
          loadingPrompt.value = false;
        }
      }

      async function openPromptModal() {
        await refreshSystemPromptInfo();
        if (promptDialogEl.value && !promptDialogEl.value.open) {
          promptDialogEl.value.returnValue = '';
          promptDialogEl.value.showModal();
        }
      }

      function closePromptModal() {
        if (promptDialogEl.value && promptDialogEl.value.open) {
          promptDialogEl.value.close();
        }
      }

      async function saveExtraSystemPrompt() {
        savingPrompt.value = true;
        try {
          const info = await apiJson('/api/llm/system-prompt', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ extraPrompt: extraPromptDraft.value })
          });
          Object.assign(systemPromptInfo, info || {});
          pushToast('附加系统提示词已保存并实时注入 DeepSeek', 'success');
        } catch (err) {
          pushToast(`保存失败：${err.message}`, 'error');
        } finally {
          savingPrompt.value = false;
        }
      }

      // 历史遥测查询
      function selectHistoryRange(minutes) {
        historyRangeMinutes.value = minutes;
        loadHistoryTelemetry();
      }

      async function loadHistoryTelemetry() {
        historyLoading.value = true;
        historyError.value = '';
        const to = Date.now();
        const from = to - historyRangeMinutes.value * 60 * 1000;
        try {
          const res = await apiJson(`/api/history/telemetry?from=${from}&to=${to}&limit=600`);
          historyItems.value = (res && res.items) || [];
          historyMeta.total = res ? res.total : historyItems.value.length;
          historyMeta.sampled = !!(res && res.sampled);
          nextTick(() => renderHistoryChart());
        } catch (err) {
          historyError.value = err.message || '历史遥测接口不可用';
          historyItems.value = [];
          historyMeta.total = null;
        } finally {
          historyLoading.value = false;
        }
      }

      // 审计中心加载
      async function loadAuditCenter() {
        try {
          const res = await apiJson('/api/history/commands?limit=50');
          auditCommands.value = (res && res.items) || [];
          auditCmdFallback.value = false;
        } catch (_) {
          // 降级展示内存最近命令
          auditCommands.value = recentCommands.value;
          auditCmdFallback.value = true;
        }
        await loadAuditEvents();
      }

      function selectAuditType(type) {
        auditTypeFilter.value = type;
        loadAuditEvents();
      }

      async function loadAuditEvents() {
        auditEventsError.value = '';
        try {
          const q = new URLSearchParams({
            type: auditTypeFilter.value,
            excludeNoop: String(auditExcludeNoop.value),
            limit: '80'
          });
          const res = await apiJson('/api/history/events?' + q.toString());
          auditEvents.value = (res && res.items) || [];
        } catch (err) {
          auditEventsError.value = err.message || '审计表未启用';
          auditEvents.value = [];
        }
      }

      function openPayloadModal(ev) {
        selectedAuditEvent.value = ev;
        if (payloadDialogEl.value && !payloadDialogEl.value.open) {
          payloadDialogEl.value.returnValue = '';
          payloadDialogEl.value.showModal();
        }
      }

      function closePayloadModal() {
        if (payloadDialogEl.value && payloadDialogEl.value.open) {
          payloadDialogEl.value.close();
        }
      }

      // 帕累托沙盒演练
      function applySimPreset(kind) {
        sim.tempMissing = false;
        if (kind === 'normal') {
          sim.tempC = 21.5; sim.humidityPct = 42; sim.lux = 36; sim.smokePpm = 26;
        } else if (kind === 'hot') {
          sim.tempC = 28.5; sim.humidityPct = 52; sim.lux = 38; sim.smokePpm = 27;
        } else if (kind === 'missing') {
          sim.tempMissing = true; sim.humidityPct = 62; sim.lux = 38; sim.smokePpm = 28;
        } else if (kind === 'smoke') {
          sim.tempC = 23.0; sim.humidityPct = 40; sim.lux = 35; sim.smokePpm = 65;
        }
        runSimulation();
      }

      async function runSimulation() {
        simLoading.value = true;
        const telemetry = {
          humidityPct: sim.humidityPct,
          lux: sim.lux,
          smokePpm: sim.smokePpm,
          gasPpm: 0,
          safety: 'ok',
          timestampMillis: Date.now()
        };
        const previous = {
          humidityPct: sim.humidityPct,
          lux: sim.lux,
          smokePpm: Math.max(20, sim.smokePpm - 2),
          gasPpm: 0,
          safety: 'ok',
          timestampMillis: Date.now() - 5000
        };
        if (!sim.tempMissing) {
          telemetry.tempC = sim.tempC;
          previous.tempC = Math.max(15, sim.tempC - 1.0);
        }
        try {
          const [assessRes, interlockRes] = await Promise.all([
            apiJson('/api/assess', {
              method: 'POST',
              headers: { 'Content-Type': 'application/json' },
              body: JSON.stringify({
                telemetry,
                previous,
                escalateCost: sim.escalateCost,
                costWrongAct: sim.costWrongAct,
                confidenceThreshold: sim.confidenceThreshold
              })
            }),
            apiJson('/api/interlock', {
              method: 'POST',
              headers: { 'Content-Type': 'application/json' },
              body: JSON.stringify(telemetry)
            })
          ]);
          simResult.value = assessRes;
          simInterlock.value = interlockRes;
          nextTick(() => renderParetoChart());
        } catch (err) {
          pushToast(`沙盒推演失败：${err.message}`, 'error');
        } finally {
          simLoading.value = false;
        }
      }

      // 导航切换
      function switchTab(tab) {
        activeTab.value = tab;
        const meta = TAB_META[tab] || TAB_META.overview;
        document.title = `${meta.title} | 华为云 · LabGuard 实验室环境边缘智能控制台`;
        nextTick(() => {
          if (tab === 'overview') {
            renderRealtimeChart();
            if (realtimeChart) realtimeChart.resize();
          } else if (tab === 'history') {
            loadHistoryTelemetry();
            setTimeout(() => { if (historyChart) historyChart.resize(); }, 80);
          } else if (tab === 'audit') {
            loadAuditCenter();
          } else if (tab === 'pareto') {
            if (!simResult.value) {
              runSimulation();
            } else {
              renderParetoChart();
              if (paretoChart) paretoChart.resize();
            }
          }
        });
      }

      function toggleSidebar() {
        sidebarCollapsed.value = !sidebarCollapsed.value;
        setTimeout(handleResize, 220);
      }

      function handleResize() {
        if (realtimeChart) realtimeChart.resize();
        if (historyChart) historyChart.resize();
        if (paretoChart) paretoChart.resize();
      }

      onMounted(() => {
        // 原生 <dialog> 关闭事件监听与 returnValue 重置（遵循 Modern Web Guidance）
        if (stopDialogEl.value) {
          stopDialogEl.value.addEventListener('close', () => {
            const action = stopDialogEl.value.returnValue;
            stopDialogEl.value.returnValue = '';
            if (action === 'confirm') {
              executeStopCommand();
            }
          });
        }
        // closedby="any" 在旧版 Safari 下的轻量降级
        if (!('closedBy' in HTMLDialogElement.prototype)) {
          [payloadDialogEl.value, promptDialogEl.value].filter(Boolean).forEach((dlg) => {
            const isOutside = (e) => {
              const r = dlg.getBoundingClientRect();
              return e.clientX < r.left || e.clientX > r.right || e.clientY < r.top || e.clientY > r.bottom;
            };
            let pressedOutside = false;
            dlg.addEventListener('pointerdown', (e) => { pressedOutside = isOutside(e); });
            dlg.addEventListener('pointerup', (e) => { if (pressedOutside && isOutside(e)) dlg.close(); });
          });
        }

        pollRealtime();
        syncAssistantState();
        pollTimer = setInterval(pollRealtime, 2000);
        window.addEventListener('resize', handleResize);
      });

      onUnmounted(() => {
        if (pollTimer) clearInterval(pollTimer);
        window.removeEventListener('resize', handleResize);
        if (realtimeChart) realtimeChart.dispose();
        if (historyChart) historyChart.dispose();
        if (paretoChart) paretoChart.dispose();
      });

      return {
        activeTab, sidebarCollapsed, overviewFeedTab, currentTabMeta,
        status, links, targets, operatingPoint, persistenceStats,
        realtimeWindow, recentCommands, overviewEvents,
        latestTelemetry, latestAssessment, gateMetrics, lastDeviceEvent, latestLlmReview,
        tempVal, humVal, luxVal, smokeVal, tempDelta, humDelta, luxDelta, smokeDelta, windowStats,
        actualWindow, actualFan, actualLight,
        isEstop, isInterlockTriggered, interlockReasonsText, setInflight,
        isTelemetryStale, lastTelemetryAgo, layaPillClass, layaPillText,
        llmPillClass, llmPillText, rdsPillClass, rdsPillText,
        smokeCardClass, smokeTagClass, smokeStatusLabel,
        cmdTarget, slidersDirty, sendingSet, sendingGet, sendingStop, togglingAuto,
        llmRequesting, llmActing,
        chatMessages, watchRules, watchAlerts, unreadAlertCount, activeWatchRuleCount, latestUnreadAlert,
        llmChatInput, llmChatSending, llmChatActing, chatStreamEl, chatInputEl,
        promptDialogEl, systemPromptInfo, extraPromptDraft, loadingPrompt, savingPrompt,
        activeCommand, activeCommandMessage, activeCommandVerifiedSeq,
        historyPresets, historyRangeMinutes, historyLoading, historyError, historyItems, historyMeta,
        auditCommands, auditCmdFallback, auditEvents, auditEventsError,
        auditTypeFilter, auditExcludeNoop, eventTypeFilters,
        sim, simLoading, simResult, simInterlock,
        stopDialogEl, payloadDialogEl, selectedAuditEvent, formattedSelectedPayload, toasts,
        realtimeChartEl, historyChartEl, paretoChartEl,
        formatTime, formatDateTime, fmtNum, fmtSigned, deltaClass, boolClass, boolLabel,
        metricStatusClass, metricTagClass, metricStatusLabel, safeBandStyle, pinStyle, pctWidth,
        actionBoxClass, actionTagClass, actionDesc, cmdStateClass, eventTypeClass,
        llmRiskClass, llmStatusClass, llmStatusLabel,
        summarizeEvent, cmdLatency,
        switchTab, toggleSidebar, applyPreset, syncSlidersFromHardware,
        sendSetCommand, sendGetTelemetry, openStopModal, onStopDialogSubmit, toggleAutoCommand,
        triggerLlmReview, adoptLlmReview, dismissLlmReview,
        onChatKeydown, sendQuickPrompt, sendLlmChat, clearLlmChat, adoptChatAction, dismissChatAction,
        toggleWatchRule, deleteWatchRule, ackWatchAlerts,
        openPromptModal, closePromptModal, refreshSystemPromptInfo, saveExtraSystemPrompt,
        selectHistoryRange, loadHistoryTelemetry, loadAuditCenter, selectAuditType, loadAuditEvents,
        openPayloadModal, closePayloadModal, applySimPreset, runSimulation
      };
    }
  }).mount('#app');
})();
