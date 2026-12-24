<script setup lang="ts">
import { reactive, ref } from 'vue'
import type { MockRule } from '../lib/api'

const props = defineProps<{ rule: MockRule }>()
const emit = defineEmits<{ save: [rule: MockRule]; cancel: [] }>()

const form = reactive({
  name: props.rule.name ?? '',
  method: props.rule.method ?? '',
  url: props.rule.url,
  mode: props.rule.mode,
  status: props.rule.status?.toString() ?? '',
  delayMs: (props.rule.delayMs ?? 0).toString(),
  headers: Object.entries(props.rule.headers ?? {}).map(([k, v]) => `${k}: ${v}`).join('\n'),
  body: props.rule.body ?? '',
  jsonSet: Object.keys(props.rule.jsonSet ?? {}).length ? JSON.stringify(props.rule.jsonSet, null, 2) : '',
})
const error = ref('')

function parseNumber(text: string, label: string): number | undefined {
  if (!String(text).trim()) return undefined
  const n = Number(text)
  if (!Number.isInteger(n)) throw new Error(`${label}: нужно целое число`)
  return n
}

function submit() {
  try {
    const headers: Record<string, string> = {}
    for (const line of form.headers.split('\n').filter((l) => l.trim())) {
      const colon = line.indexOf(':')
      if (colon <= 0) throw new Error(`Заголовок без двоеточия: ${line}`)
      headers[line.slice(0, colon).trim()] = line.slice(colon + 1).trim()
    }
    let jsonSet: Record<string, unknown> = {}
    if (form.jsonSet.trim()) {
      try {
        jsonSet = JSON.parse(form.jsonSet)
      } catch (e) {
        throw new Error(`Поля JSON: ${(e as Error).message}`)
      }
      if (typeof jsonSet !== 'object' || jsonSet === null || Array.isArray(jsonSet)) throw new Error('Поля JSON: нужен объект {"путь": значение}')
    }
    emit('save', {
      ...props.rule,
      name: form.name.trim(),
      method: form.method || undefined,
      url: form.url.trim(),
      mode: form.mode,
      status: parseNumber(form.status, 'Код'),
      delayMs: parseNumber(form.delayMs, 'Задержка') ?? 0,
      headers,
      // an empty body in "modify" mode means "keep the body of the server"
      body: form.mode === 'MODIFY' && !form.body ? undefined : form.body,
      jsonSet,
    })
  } catch (e) {
    error.value = (e as Error).message
  }
}
</script>

<template>
  <form class="editor" @submit.prevent="submit">
    <div class="row">
      <select v-model="form.method" title="HTTP-метод">
        <option value="">любой</option>
        <option v-for="m in ['GET', 'POST', 'PUT', 'PATCH', 'DELETE', 'HEAD', 'OPTIONS']" :key="m">{{ m }}</option>
      </select>
      <input v-model="form.url" class="grow" required placeholder="api.example.com/v1/user*" title="Часть URL, шаблон со * для всего URL или regex:…" />
    </div>
    <input v-model="form.name" placeholder="Название (необязательно)" />
    <div class="row">
      <label><input v-model="form.mode" type="radio" value="MOCK" /> Свой ответ</label>
      <label><input v-model="form.mode" type="radio" value="MODIFY" /> Править ответ сервера</label>
    </div>
    <div class="row">
      <label class="grow">Код <input v-model="form.status" inputmode="numeric" :placeholder="form.mode === 'MOCK' ? '200' : 'как у сервера'" /></label>
      <label class="grow">Задержка, мс <input v-model="form.delayMs" inputmode="numeric" /></label>
    </div>
    <label>Заголовки<textarea v-model="form.headers" rows="2" placeholder="Content-Type: application/json" /></label>
    <label class="body">
      {{ form.mode === 'MOCK' ? 'Тело ответа' : 'Тело ответа (пусто — оставить тело сервера)' }}
      <textarea v-model="form.body" spellcheck="false" />
    </label>
    <label>
      Поля JSON, которые нужно заменить
      <textarea v-model="form.jsonSet" rows="3" spellcheck="false" placeholder='{"user.name": "Тест", "items[*].price": 0}' />
    </label>
    <p v-if="error" class="error">{{ error }}</p>
    <div class="row">
      <button type="submit" class="primary">Сохранить</button>
      <button type="button" @click="emit('cancel')">Отмена</button>
    </div>
  </form>
</template>

<style scoped>
.editor { flex: 1; min-height: 0; overflow-y: auto; display: flex; flex-direction: column; gap: 8px; }
.row { display: flex; gap: 8px; align-items: center; }
.row label input:not([type='radio']) { width: 100%; }
.grow { flex: 1; }
label { color: var(--muted); font-size: 12px; }
textarea { width: 100%; font: 12px ui-monospace, monospace; resize: vertical; }
.body { flex: 1; min-height: 160px; display: flex; flex-direction: column; }
.body textarea { flex: 1; }
.primary { border-color: var(--accent); }
.error { color: var(--danger); margin: 0; }
</style>
