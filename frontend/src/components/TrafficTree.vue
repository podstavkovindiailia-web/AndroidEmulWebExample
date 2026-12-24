<script setup lang="ts">
import type { RequestSummary } from '../lib/api'
import { isFailed, statusText, type TreeNode } from '../lib/traffic'

defineProps<{ nodes: TreeNode[]; expanded: Set<string>; selected?: number; root?: boolean }>()
const emit = defineEmits<{ toggle: [key: string]; open: [request: RequestSummary]; focus: [origin: string] }>()
</script>

<template>
  <ul :class="{ root }">
    <li v-for="n in nodes" :key="n.key">
      <div class="node" @click="emit('toggle', n.key)">
        <span class="arrow">{{ expanded.has(n.key) ? '▾' : '▸' }}</span>
        <span class="name" :title="n.name">{{ n.name }}</span>
        <button v-if="root" class="small" title="Показать только этот хост" @click.stop="emit('focus', n.name)">◎</button>
        <span class="muted">{{ n.total }}</span>
      </div>
      <template v-if="expanded.has(n.key)">
        <TrafficTree
          v-if="n.children.length"
          :nodes="n.children"
          :expanded="expanded"
          :selected="selected"
          @toggle="emit('toggle', $event)"
          @open="emit('open', $event)"
        />
        <ul v-if="n.requests.length">
          <li v-for="r in n.requests" :key="r.id" class="node request" :class="{ selected: r.id === selected }" @click="emit('open', r)">
            <span class="method">{{ r.method }}</span>
            <span class="name muted">{{ new Date(r.time).toLocaleTimeString() }}</span>
            <span v-if="r.ruleId" class="badge" title="Ответ подменён">подмена</span>
            <span class="code" :class="{ bad: isFailed(r) }">{{ statusText(r) }}</span>
          </li>
        </ul>
      </template>
    </li>
  </ul>
</template>

<style scoped>
ul { list-style: none; margin: 0; padding: 0 0 0 14px; }
ul.root { padding: 0; }
.node { display: flex; gap: 6px; align-items: center; padding: 3px 6px; border-radius: 6px; cursor: pointer; }
.node:hover { background: var(--panel-2); }
.node.selected { background: var(--panel-2); box-shadow: inset 2px 0 0 var(--accent); }
.arrow { width: 10px; color: var(--muted); }
.name { flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.muted { color: var(--muted); font-size: 12px; }
.method { font: 600 11px ui-monospace, monospace; color: var(--accent); }
.code { font: 12px ui-monospace, monospace; }
.code.bad { color: var(--danger); }
.small { padding: 0 6px; }
.badge { color: var(--bg); background: var(--accent); border-radius: 6px; padding: 0 6px; font-size: 11px; font-weight: 600; }
</style>
