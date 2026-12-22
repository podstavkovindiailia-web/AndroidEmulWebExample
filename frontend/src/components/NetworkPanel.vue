<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { api, type InterceptionStatus, type MockRule, type RequestDetails, type RequestSummary, type RuleWithHits } from '../lib/api'
import RuleEditor from './RuleEditor.vue'

const props = defineProps<{ serial: string }>()

const tab = ref<'requests' | 'rules'>('requests')
const status = ref<InterceptionStatus | null>(null)
const requests = ref<RequestSummary[]>([])
const rules = ref<RuleWithHits[]>([])
const details = ref<RequestDetails | null>(null)
const editing = ref<MockRule | null>(null)
const query = ref('')
const busy = ref(false)
const error = ref('')
let timer: number | undefined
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
  requests.value = list
  rules.value = r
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

async function editExisting(id: string) {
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

function pretty(text: string): string {
  try {
    return JSON.stringify(JSON.parse(text), null, 2)
  } catch {
    return text
  }
}

function shortUrl(url: string) {
  const u = URL.parse?.(url) ?? null
  return u ? { host: u.host, path: u.pathname + u.search } : { host: '', path: url }
}

function describe(rule: MockRule): string {
  const parts = [rule.mode === 'MOCK' ? 'свой ответ' : 'правка ответа']
  if (rule.status) parts.push(String(rule.status))
  if (rule.delayMs) parts.push(`+${rule.delayMs} мс`)
  const fields = Object.keys(rule.jsonSet ?? {})
  if (fields.length) parts.push(fields.join(', '))
  return parts.join(' · ')
}

const bodies = computed(() => {
  const d = details.value
  if (!d) return []
  return [
    { title: 'Ответ', headers: d.responseHeaders, body: d.responseBody },
    { title: 'Запрос', headers: d.requestHeaders, body: d.requestBody },
  ]
})

watch(query, poll)
onMounted(poll)
onUnmounted(() => {
  alive = false
  window.clearTimeout(timer)
})
</script>

<template>
  <aside class="network">
    <div class="row">
      <button class="toggle" :class="{ on: status?.active }" :disabled="busy || !status" @click="toggle">
        {{ busy ? 'Настройка устройства…' : status?.active ? '■ Остановить перехват' : '● Включить перехват' }}
      </button>
      <span v-if="status?.active" class="muted">порт {{ status.proxyPort }}</span>
    </div>
    <p v-if="error" class="error">{{ error }}</p>
    <p v-if="status?.active && !status.systemCertificate" class="warn">
      Сертификат не установлен в системное хранилище, HTTPS виден не во всех приложениях.
      <a href="/api/interception/ca.crt">Скачать сертификат</a>
      <details v-if="status.note"><summary>Подробнее</summary>{{ status.note }}</details>
    </p>
    <p v-if="status?.rejectedHosts.length" class="warn">Приложение не приняло сертификат, без перехвата: {{ status.rejectedHosts.join(', ') }}</p>

    <RuleEditor v-if="editing" :key="editing.id ?? 'new'" :rule="editing" @save="save" @cancel="editing = null" />

    <template v-else-if="details">
      <div class="row">
        <button @click="details = null">← Назад</button>
        <button v-if="details.summary.ruleId && rules.some((r) => r.rule.id === details!.summary.ruleId)" class="primary" @click="editExisting(details.summary.ruleId)">
          Изменить правило
        </button>
        <button v-else-if="details.summary.kind === 'HTTP'" class="primary" @click="substitute(details)">Подменить ответ</button>
      </div>
      <div class="scroll">
        <p class="url"><b>{{ details.summary.method }}</b> {{ details.summary.url }}</p>
        <p class="muted">
          {{ details.summary.status ?? '—' }} · {{ details.summary.durationMs ?? '…' }} мс
          <template v-if="details.summary.ruleName"> · правило «{{ details.summary.ruleName }}»</template>
        </p>
        <p v-if="details.summary.error" class="error">{{ details.summary.error }}</p>
        <section v-for="part in bodies" :key="part.title">
          <h3>{{ part.title }}</h3>
          <details>
            <summary>Заголовки ({{ part.headers.length }})</summary>
            <pre><template v-for="(h, i) in part.headers" :key="i">{{ h.name }}: {{ h.value }}{{ '\n' }}</template></pre>
          </details>
          <pre v-if="part.body?.text">{{ pretty(part.body.text) }}</pre>
          <p v-else class="muted">{{ part.body?.size ? `Двоичные данные, ${part.body.size} байт` : 'Пустое тело' }}</p>
          <p v-if="part.body?.truncated" class="warn">Показано только начало тела ({{ part.body.size }} байт всего)</p>
        </section>
      </div>
    </template>

    <template v-else>
      <div class="row tabs">
        <button :class="{ on: tab === 'requests' }" @click="tab = 'requests'">Запросы</button>
        <button :class="{ on: tab === 'rules' }" @click="tab = 'rules'">Правила ({{ rules.length }})</button>
      </div>

      <template v-if="tab === 'requests'">
        <div class="row">
          <input v-model="query" placeholder="Фильтр: api.example.com" />
          <button title="Очистить журнал" @click="change(() => api.clearRequests(serial))">🗑</button>
        </div>
        <ul class="scroll">
          <li v-for="r in requests" :key="r.id" @click="open(r)">
            <div class="line">
              <span class="method">{{ r.method }}</span>
              <span class="path" :title="r.url">{{ shortUrl(r.url).path }}</span>
              <span v-if="r.ruleId" class="badge" title="Ответ подменён">подмена</span>
              <span class="code" :class="{ bad: r.error || (r.status ?? 0) >= 400 }">{{ r.status ?? (r.error ? '✕' : r.kind === 'TUNNEL' ? '🔒' : '…') }}</span>
            </div>
            <div class="muted">{{ shortUrl(r.url).host }}</div>
          </li>
        </ul>
        <p v-if="!requests.length" class="muted">
          {{ status?.active ? 'Запросов пока нет. Откройте или перезапустите приложение.' : 'Включите перехват, чтобы увидеть запросы приложений.' }}
        </p>
      </template>

      <template v-else>
        <div class="row">
          <button @click="editing = { enabled: true, url: '', mode: 'MOCK', status: 200, headers: {}, body: '', delayMs: 0 }">+ Новое правило</button>
        </div>
        <ul class="scroll">
          <li v-for="{ rule, hits } in rules" :key="rule.id" :class="{ off: !rule.enabled }" @click="editing = rule">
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
    </template>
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
.row { display: flex; gap: 6px; align-items: center; }
.row input { flex: 1; }
.toggle.on, .tabs .on, .primary { border-color: var(--accent); }
.scroll { flex: 1; min-height: 0; overflow-y: auto; margin: 0; padding: 0; }
ul { list-style: none; display: flex; flex-direction: column; gap: 4px; }
li { padding: 6px 8px; border: 1px solid var(--border); border-radius: 8px; background: var(--panel-2); cursor: pointer; }
li:hover { border-color: var(--accent); }
li.off { opacity: .55; }
.line { display: flex; gap: 6px; align-items: center; }
.path { flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.method { font: 600 11px ui-monospace, monospace; color: var(--accent); }
.code { font: 12px ui-monospace, monospace; }
.code.bad, .error { color: var(--danger); }
.badge { color: var(--bg); background: var(--accent); border-radius: 6px; padding: 0 6px; font-size: 11px; font-weight: 600; }
.small { padding: 0 6px; }
.muted { color: var(--muted); font-size: 12px; overflow-wrap: anywhere; }
.warn { color: #f0b429; font-size: 12px; overflow-wrap: anywhere; }
.warn a { color: inherit; }
.url, .error { overflow-wrap: anywhere; }
p, h3 { margin: 4px 0; }
pre { white-space: pre-wrap; overflow-wrap: anywhere; font: 12px ui-monospace, monospace; background: var(--bg); padding: 8px; border-radius: 8px; margin: 4px 0; }
summary { cursor: pointer; color: var(--muted); font-size: 12px; }
@media (max-width: 1100px) { .network { width: 320px; } }
</style>
