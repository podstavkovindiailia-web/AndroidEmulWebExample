<script setup lang="ts">
import { computed, ref } from 'vue'
import type { RequestDetails } from '../lib/api'
import { formatSize, headerValue, parseParams, parseUrl, pretty, toCurl } from '../lib/traffic'

const props = defineProps<{ details: RequestDetails; hasRule: boolean; closable: boolean }>()
const emit = defineEmits<{ close: []; substitute: []; editRule: [] }>()

const side = ref<'request' | 'response'>('request')
const copied = ref('')

const part = computed(() => {
  const d = props.details
  return side.value === 'request' ? { headers: d.requestHeaders, body: d.requestBody } : { headers: d.responseHeaders, body: d.responseBody }
})
const query = computed(() => parseParams(parseUrl(props.details.summary.url).query))
/** Fields of an HTML form body. */
const form = computed(() => {
  const d = props.details
  const isForm = headerValue(d.requestHeaders, 'Content-Type').includes('application/x-www-form-urlencoded')
  return isForm && d.requestBody?.text ? parseParams(d.requestBody.text) : []
})

async function copy(label: string, text: string) {
  try {
    await navigator.clipboard.writeText(text)
    copied.value = label
  } catch {
    copied.value = 'Браузер запретил копирование'
  }
  window.setTimeout(() => (copied.value = ''), 1500)
}
</script>

<template>
  <div class="view">
    <div class="row">
      <button v-if="closable" @click="emit('close')">← Назад</button>
      <button v-if="hasRule" class="primary" @click="emit('editRule')">Изменить правило</button>
      <button v-else-if="details.summary.kind === 'HTTP'" class="primary" @click="emit('substitute')">Подменить ответ</button>
      <button v-if="details.summary.kind === 'HTTP'" @click="copy('cURL скопирован', toCurl(details))">cURL</button>
      <span class="muted">{{ copied }}</span>
    </div>
    <p class="url"><b>{{ details.summary.method }}</b> {{ details.summary.url }}</p>
    <p class="muted">
      {{ details.summary.status ?? '—' }} · {{ details.summary.durationMs ?? '…' }} мс · {{ new Date(details.summary.time).toLocaleTimeString() }}
      <template v-if="details.summary.ruleName"> · правило «{{ details.summary.ruleName }}»</template>
    </p>
    <p v-if="details.summary.error" class="error">{{ details.summary.error }}</p>

    <div class="row">
      <button :class="{ on: side === 'request' }" @click="side = 'request'">Запрос {{ formatSize(details.requestBody?.size) }}</button>
      <button :class="{ on: side === 'response' }" @click="side = 'response'">Ответ {{ formatSize(details.responseBody?.size) }}</button>
    </div>
    <div class="scroll">
      <template v-if="side === 'request'">
        <template v-for="table in [{ title: 'Параметры URL', rows: query }, { title: 'Поля формы', rows: form }]" :key="table.title">
          <template v-if="table.rows.length">
            <h3>{{ table.title }}</h3>
            <table>
              <tr v-for="(p, i) in table.rows" :key="i"><th>{{ p.name }}</th><td>{{ p.value }}</td></tr>
            </table>
          </template>
        </template>
      </template>
      <div class="row">
        <h3>Тело</h3>
        <button v-if="part.body?.text" class="small" @click="copy('Тело скопировано', part.body.text)">копировать</button>
      </div>
      <pre v-if="part.body?.text">{{ pretty(part.body.text) }}</pre>
      <p v-else class="muted">{{ part.body?.size ? `Двоичные данные, ${formatSize(part.body.size)}` : 'Пустое' }}</p>
      <p v-if="part.body?.truncated" class="warn">Показано только начало, всего {{ formatSize(part.body.size) }}</p>
      <h3>Заголовки ({{ part.headers.length }})</h3>
      <table>
        <tr v-for="(h, i) in part.headers" :key="i"><th>{{ h.name }}</th><td>{{ h.value }}</td></tr>
      </table>
    </div>
  </div>
</template>

<style scoped>
.view { flex: 1; min-height: 0; min-width: 0; display: flex; flex-direction: column; gap: 6px; }
.row { display: flex; gap: 6px; align-items: center; flex-wrap: wrap; }
.scroll { flex: 1; min-height: 0; overflow-y: auto; }
.on, .primary { border-color: var(--accent); }
.small { padding: 0 6px; font-size: 12px; }
.muted { color: var(--muted); font-size: 12px; }
.warn { color: #f0b429; font-size: 12px; }
.error { color: var(--danger); }
.url, .error { overflow-wrap: anywhere; max-height: 90px; overflow-y: auto; }
p, h3 { margin: 4px 0; }
pre { white-space: pre-wrap; overflow-wrap: anywhere; font: 12px ui-monospace, monospace; background: var(--bg); padding: 8px; border-radius: 8px; margin: 4px 0; }
table { width: 100%; border-collapse: collapse; font-size: 12px; }
th { text-align: left; font-weight: 600; color: var(--muted); vertical-align: top; width: 34%; }
th, td { padding: 3px 6px; border-bottom: 1px solid var(--border); overflow-wrap: anywhere; }
</style>
