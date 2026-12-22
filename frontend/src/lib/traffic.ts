import type { Header, RequestDetails, RequestSummary } from './api'

export interface TreeNode {
  /** Path from the root; stable between refreshes. */
  key: string
  name: string
  children: TreeNode[]
  /** Requests to exactly this path. */
  requests: RequestSummary[]
  /** Requests here and below. */
  total: number
}

export function parseUrl(url: string): { origin: string; host: string; path: string; query: string } {
  const m = /^([a-z]+:\/\/)([^/?#]*)([^?#]*)(?:\?(.*))?/i.exec(url)
  return m ? { origin: m[1] + m[2], host: m[2], path: m[3] || '/', query: m[4] ?? '' } : { origin: '', host: '', path: url, query: '' }
}

/** Host -> path segments -> requests, like the structure view of Charles. */
export function buildTree(requests: RequestSummary[]): TreeNode[] {
  const root: TreeNode = { key: '', name: '', children: [], requests: [], total: 0 }
  for (const r of requests) {
    const { origin, path } = parseUrl(r.url)
    let node = root
    for (const name of [origin, ...path.split('/').filter(Boolean)]) {
      let child = node.children.find((c) => c.name === name)
      if (!child) {
        child = { key: `${node.key}/${name}`, name, children: [], requests: [], total: 0 }
        node.children.push(child)
      }
      child.total++
      node = child
    }
    node.requests.push(r)
  }
  const sort = (nodes: TreeNode[]) => {
    nodes.sort((a, b) => a.name.localeCompare(b.name))
    nodes.forEach((n) => sort(n.children))
  }
  sort(root.children)
  return root.children
}

export function pretty(text: string): string {
  try {
    return JSON.stringify(JSON.parse(text), null, 2)
  } catch {
    return text
  }
}

export function headerValue(headers: Header[], name: string): string {
  return headers.find((h) => h.name.toLowerCase() === name.toLowerCase())?.value ?? ''
}

export function parseParams(query: string): Header[] {
  return [...new URLSearchParams(query)].map(([name, value]) => ({ name, value }))
}

export function formatSize(bytes?: number): string {
  if (bytes === undefined) return ''
  if (bytes < 1024) return `${bytes} Б`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} КБ`
  return `${(bytes / 1024 / 1024).toFixed(1)} МБ`
}

export function statusText(r: RequestSummary): string {
  if (r.status !== undefined) return String(r.status)
  if (r.error) return '✕'
  return r.kind === 'TUNNEL' ? '🔒' : '…'
}

export function isFailed(r: RequestSummary): boolean {
  return !!r.error || (r.status ?? 0) >= 400
}

export function toCurl(d: RequestDetails): string {
  const quote = (s: string) => `'${s.replace(/'/g, `'\\''`)}'`
  const skipped = ['host', 'content-length', 'connection', 'proxy-connection', 'accept-encoding', 'transfer-encoding']
  const parts = [`curl --compressed -X ${d.summary.method} ${quote(d.summary.url)}`]
  for (const h of d.requestHeaders) if (!skipped.includes(h.name.toLowerCase())) parts.push(`-H ${quote(`${h.name}: ${h.value}`)}`)
  if (d.requestBody?.text) parts.push(`--data-raw ${quote(d.requestBody.text)}`)
  return parts.join(' \\\n  ')
}
