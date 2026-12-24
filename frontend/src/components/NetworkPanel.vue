<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { api, type InterceptionStatus, type MockRule, type RequestDetails, type RequestSummary, type RuleWithHits } from '../lib/api'
import { buildTree, formatSize, isFailed, parseUrl, pretty, statusText } from '../lib/traffic'
import RequestView from './RequestView.vue'
import RuleEditor from './RuleEditor.vue'
import TrafficTree from './TrafficTree.vue'

const WIDE_KEY = 'network-panel-wide'
const props = defineProps<{ serial: string }>()

const tab = ref<'requests' | 'rules'>('requests')
const view = ref<'sequence' | 'structure'>('sequence')
const status = ref<InterceptionStatus | null>(null)
const requests = ref<RequestSummary[]>([])
const rules = ref<RuleWithHits[]>([])
const details = ref<RequestDetails | null>(null)
const editing = ref<MockRule | null>(null)
const query = ref('')
/** Origin chosen in the structure view; everything else is hidden. */
const focus = ref('')
const expanded = ref(new Set<string>())
const wide = ref(localStorage.getItem(WIDE_KEY) !== 'false')
/** The list stands still while it is being read; requests are still recorded. */
const paused = ref(false)
const busy = ref(false)
const error = ref('')
let timer: number | undefined
let searchTimer: number | undefined
let alive = true

async function attempt(action: () => Promise<unknown>) {
  try {
    await action()
    error.value = ''
  } catch (e) {
    error.value = (e as Error).message
  }
}

async function refresh() {
  const q = query.value
  const [s, list, r] = await Promise.all([api.interception(props.serial), api.requests(props.serial, q), api.rules()])
  if (q !== query.value) return // an outdated answer
  if (!busy.value) status.value = s
  if (!paused.value) requests.value = list
  rules.value = r
  // opened before the server has answered
  const opened = details.value?.summary
  if (opened && opened.durationMs === undefined) {
    const updated = await api.requestDetails(opened.id)
    if (details.value?.summary.id === opened.id) details.value = updated
  }
}

/** The next poll starts after the previous one has finished. */
async function poll() {
  window.clearTimeout(timer)
  try {
    await refresh()
  } catch (e) {
    error.value = (e as Error).message
  }
  window.clearTimeout(timer)
  if (alive) timer = window.setTimeout(poll, 1500)
}

async function toggle() {
  busy.value = true
  await attempt(async () => {
    status.value = await api.setInterception(props.serial, !status.value?.active)
  })
  busy.value = false
}

async function open(r: RequestSummary) {
  editing.value = null
  await attempt(async () => {
    details.value = await api.requestDetails(r.id)
  })
}

/** A rule that returns the captured response, ready to be edited. */
function substitute(d: RequestDetails) {
  const url = d.summary.url.split('?')[0]
  const binary = d.responseBody !== undefined && d.responseBody.text === undefined
  editing.value = {
    enabled: true,
    method: d.summary.method,
    url: url + '*',
    mode: binary ? 'MODIFY' : 'MOCK',
    status: d.summary.status,
    headers: !binary && d.summary.contentType ? { 'Content-Type': d.summary.contentType } : {},
    body: binary ? undefined : pretty(d.responseBody?.text ?? ''),
    delayMs: 0,
  }
}

function editExisting(id: string) {
  const found = rules.value.find((r) => r.rule.id === id)
  if (found) editing.value = found.rule
}

async function save(rule: MockRule) {
  await attempt(async () => {
    await api.saveRule(rule)
    editing.value = null
    details.value = null
    tab.value = 'rules'
    await refresh()
  })
}

async function change(action: () => Promise<unknown>) {
  await attempt(async () => {
    await action()
    await refresh()
  })
}

async function clear() {
  details.value = null
  paused.value = false
  await change(() => api.clearRequests(props.serial))
}

function describe(rule: MockRule): string {
  const parts = [rule.mode === 'MOCK' ? 'свой ответ' : 'правка ответа']
  if (rule.status) parts.push(String(rule.status))
  if (rule.delayMs) parts.push(`+${rule.delayMs} мс`)
  const fields = Object.keys(rule.jsonSet ?? {})
  if (fields.length) parts.push(fields.join(', '))
  return parts.join(' · ')
}

const visible = computed(() => (focus.value ? requests.value.filter((r) => parseUrl(r.url).origin === focus.value) : requests.value))
const tree = computed(() => (view.value === 'structure' ? buildTree(visible.value) : []))

function toggleNode(key: string) {
  if (!expanded.value.delete(key)) expanded.value.add(key)
}

function toggleWide() {
  wide.value = !wide.value
  localStorage.setItem(WIDE_KEY, String(wide.value))
}

watch(query, () => {
  window.clearTimeout(searchTimer)
  searchTimer = window.setTimeout(() => {
    paused.value = false
    poll()
  }, 250)
})
onMounted(poll)
onUnmounted(() => {
  alive = false
  window.clearTimeout(timer)
  window.clearTimeout(searchTimer)
})
</script>

<template>
  <aside class="network" :class="{ wide }">
    <div class="row">
      <button :class="{ on: status?.active }" :disabled="busy || !status" @click="toggle">
        {{ busy ? 'Настройка устройства…' : status?.active ? '■ Остановить перехват' : '● Включить перехват' }}
      </button>
      <span v-if="status?.active" class="muted">порт {{ status.proxyPort }}</span>
      <button class="end" :title="wide ? 'Узкая панель' : 'Широкая панель'" @click="toggleWide">{{ wide ? '⇥' : '⇤' }}</button>
    </div>
    <p v-if="error" class="error">{{ error }}</p>
    <div v-if="status?.active && !status.systemCertificate" class="warn">
      Сертификат не установлен в системное хранилище, HTTPS виден не во всех приложениях.
      <a href="/api/interception/ca.crt">Скачать сертификат</a>
      <details v-if="status.note"><summary>Подробнее</summary>{{ status.note }}</details>
    </div>
    <p v-if="status?.rejectedHosts.length" class="warn">Приложение не приняло сертификат, без перехвата: {{ status.rejectedHosts.join(', ') }}</p>

    <div class="columns">
      <div v-if="wide || (!editing && !details)" class="column">
        <div class="row">
          <button :class="{ on: tab === 'requests' }" @click="tab = 'requests'">Запросы ({{ requests.length }})</button>
          <button :class="{ on: tab === 'rules' }" @click="tab = 'rules'">Правила ({{ rules.length }})</button>
        </div>

        <template v-if="tab === 'requests'">
          <div class="row">
            <input v-model="query" placeholder="Поиск в URL, заголовках и телах" />
            <button :class="{ on: paused }" :title="paused ? 'Продолжить обновление списка' : 'Остановить обновление списка'" @click="paused = !paused">
              {{ paused ? '▶' : '⏸' }}
            </button>
            <button title="Очистить журнал" @click="clear">🗑</button>
            <a class="button" title="Скачать журнал в формате HAR (открывается в Charles)" :href="api.harUrl(serial)">HAR</a>
          </div>
          <div class="row">
            <button :class="{ on: view === 'sequence' }" @click="view = 'sequence'">По порядку</button>
            <button :class="{ on: view === 'structure' }" @click="view = 'structure'">По хостам</button>
            <button v-if="focus" class="on focus" title="Показать все хосты" @click="focus = ''">{{ focus }} ✕</button>
          </div>
          <div class="scroll">
            <TrafficTree
              v-if="view === 'structure'"
              root
              :nodes="tree"
              :expanded="expanded"
              :selected="details?.summary.id"
              @toggle="toggleNode"
              @open="open"
              @focus="focus = $event"
            />
            <ul v-else>
              <li v-for="r in visible" :key="r.id" :class="{ selected: r.id === details?.summary.id }" @click="open(r)">
                <div class="line">
                  <span class="method">{{ r.method }}</span>
                  <span class="path" :title="r.url">
                    {{ parseUrl(r.url).path }}<span v-if="parseUrl(r.url).query" class="muted">?{{ parseUrl(r.url).query }}</span>
                  </span>
                  <span v-if="r.ruleId" class="badge" title="Ответ подменён">подмена</span>
                  <span class="code" :class="{ bad: isFailed(r) }">{{ statusText(r) }}</span>
                </div>
                <div class="line muted">
                  <span class="path">{{ parseUrl(r.url).host }}</span>
                  <span v-if="r.requestSize" title="Отправлено">↑{{ formatSize(r.requestSize) }}</span>
                  <span v-if="r.responseSize" title="Получено">↓{{ formatSize(r.responseSize) }}</span>
                  <span v-if="r.durationMs !== undefined">{{ r.durationMs }} мс</span>
                  <span>{{ new Date(r.time).toLocaleTimeString() }}</span>
                </div>
              </li>
            </ul>
            <p v-if="!visible.length" class="muted">
              {{
                query || focus
                  ? 'Ничего не найдено.'
                  : status?.active
                    ? 'Запросов пока нет. Откройте или перезапустите приложение.'
                    : 'Включите перехват, чтобы увидеть запросы приложений.'
              }}
            </p>
          </div>
        </template>

        <template v-else>
          <div class="row">
            <button @click="editing = { enabled: true, url: '', mode: 'MOCK', status: 200, headers: {}, body: '', delayMs: 0 }">+ Новое правило</button>
          </div>
          <ul class="scroll">
            <li v-for="{ rule, hits } in rules" :key="rule.id" :class="{ off: !rule.enabled, selected: rule.id === editing?.id }" @click="editing = rule">
              <div class="line">
                <input
                  type="checkbox"
                  :checked="rule.enabled"
                  title="Включено"
                  @click.stop
                  @change="change(() => api.saveRule({ ...rule, enabled: !rule.enabled }))"
                />
                <span class="path" :title="rule.url">{{ rule.name }}</span>
                <span class="muted" title="Сколько раз сработало">×{{ hits }}</span>
                <button class="small" title="Удалить" @click.stop="change(() => api.deleteRule(rule.id!))">✕</button>
              </div>
              <div class="muted">{{ rule.method ?? 'любой метод' }} · {{ describe(rule) }}</div>
            </li>
          </ul>
          <p v-if="!rules.length" class="muted">Правил нет. Откройте запрос и нажмите «Подменить ответ».</p>
        </template>
      </div>

      <div v-if="wide || editing || details" class="column">
        <RuleEditor v-if="editing" :key="editing.id ?? 'new'" :rule="editing" @save="save" @cancel="editing = null" />
        <RequestView
          v-else-if="details"
          :details="details"
          :closable="!wide"
          :has-rule="rules.some((r) => r.rule.id === details!.summary.ruleId)"
          @close="details = null"
          @substitute="substitute(details)"
          @edit-rule="editExisting(details.summary.ruleId!)"
        />
        <p v-else class="muted center">Выберите запрос, чтобы увидеть, что отправило приложение и что ответил сервер.</p>
      </div>
    </div>
  </aside>
</template>

<style scoped>
.network {
  width: 420px;
  flex-shrink: 0;
  display: flex;
  flex-direction: column;
  gap: 8px;
  min-height: 0;
  padding: 12px;
  background: var(--panel);
  border: 1px solid var(--border);
  border-radius: 12px;
}
.network.wide { width: auto; flex: 2.2; min-width: 0; }
.columns { flex: 1; min-height: 0; display: flex; gap: 12px; }
.column { flex: 1; min-width: 0; min-height: 0; display: flex; flex-direction: column; gap: 8px; }
.wide .column + .column { flex: 1.2; border-left: 1px solid var(--border); padding-left: 12px; }
.row { display: flex; gap: 6px; align-items: center; }
.row input { flex: 1; min-width: 0; }
.end { margin-left: auto; }
.on { border-color: var(--accent); }
.focus { min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.button { color: var(--text); text-decoration: none; background: var(--panel-2); border: 1px solid var(--border); border-radius: 8px; padding: 6px 10px; }
.button:hover { border-color: var(--accent); }
.scroll { flex: 1; min-height: 0; overflow-y: auto; }
ul { list-style: none; margin: 0; padding: 0; display: flex; flex-direction: column; gap: 4px; }
li { padding: 6px 8px; border: 1px solid var(--border); border-radius: 8px; background: var(--panel-2); cursor: pointer; }
li:hover, li.selected { border-color: var(--accent); }
li.off { opacity: .55; }
.line { display: flex; gap: 6px; align-items: center; }
.path { flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.method { font: 600 11px ui-monospace, monospace; color: var(--accent); }
.code { font: 12px ui-monospace, monospace; }
.code.bad, .error { color: var(--danger); }
.badge { color: var(--bg); background: var(--accent); border-radius: 6px; padding: 0 6px; font-size: 11px; font-weight: 600; }
.small { padding: 0 6px; }
.muted { color: var(--muted); font-size: 12px; }
.center { margin: auto; text-align: center; }
.warn { color: #f0b429; font-size: 12px; overflow-wrap: anywhere; }
.warn a { color: inherit; }
.error { overflow-wrap: anywhere; }
p { margin: 4px 0; }
summary { cursor: pointer; }
@media (max-width: 1100px) { .network:not(.wide) { width: 320px; } }
</style>
