export interface Device {
  serial: string
  state: string
  model?: string
  emulator: boolean
  streaming: boolean
}

export interface InterceptionStatus {
  serial: string
  active: boolean
  proxyPort?: number
  systemCertificate?: boolean
  note?: string
  rejectedHosts: string[]
}

export interface RequestSummary {
  id: number
  time: string
  kind: 'HTTP' | 'WEBSOCKET' | 'TUNNEL'
  method: string
  url: string
  status?: number
  contentType?: string
  requestSize?: number
  responseSize?: number
  durationMs?: number
  ruleId?: string
  ruleName?: string
  error?: string
}

export interface Header {
  name: string
  value: string
}

export interface Body {
  size: number
  truncated: boolean
  /** absent for binary data */
  text?: string
}

export interface RequestDetails {
  summary: RequestSummary
  requestHeaders: Header[]
  requestBody?: Body
  responseHeaders: Header[]
  responseBody?: Body
}

/** Fields the editor does not show (jsonSet, replace, bodyBase64...) are kept as they are. */
export interface MockRule {
  id?: string
  name?: string
  enabled: boolean
  serial?: string
  method?: string
  url: string
  mode: 'MOCK' | 'MODIFY'
  status?: number
  headers?: Record<string, string>
  body?: string
  bodyBase64?: string
  jsonSet?: Record<string, unknown>
  replace?: { find: string; replace: string; regex: boolean }[]
  delayMs?: number
}

export interface RuleWithHits {
  rule: MockRule
  hits: number
}

async function request<T>(url: string, init?: RequestInit): Promise<T> {
  const res = await fetch(url, init)
  const body = await res.json().catch(() => ({}))
  if (!res.ok) throw new Error((body as { error?: string }).error ?? `HTTP ${res.status}`)
  return body as T
}

export const api = {
  devices: () => request<Device[]>('/api/devices'),
  connect: (address: string) =>
    request<{ result: string }>(`/api/devices/connect?address=${encodeURIComponent(address)}`, { method: 'POST' }),

  interception: (serial: string) => request<InterceptionStatus>(`/api/interception/devices/${encodeURIComponent(serial)}`),
  setInterception: (serial: string, on: boolean) =>
    request<InterceptionStatus>(`/api/interception/devices/${encodeURIComponent(serial)}/${on ? 'start' : 'stop'}`, { method: 'POST' }),
  /** text is looked up in the URL, headers and bodies */
  requests: (serial: string, text: string) =>
    request<RequestSummary[]>(`/api/interception/requests?${new URLSearchParams({ serial, text, limit: '1000' })}`),
  harUrl: (serial: string) => `/api/interception/requests.har?${new URLSearchParams({ serial })}`,
  requestDetails: (id: number) => request<RequestDetails>(`/api/interception/requests/${id}`),
  clearRequests: (serial: string) => request<unknown>(`/api/interception/requests?${new URLSearchParams({ serial })}`, { method: 'DELETE' }),
  rules: () => request<RuleWithHits[]>('/api/interception/rules'),
  saveRule: (rule: MockRule) =>
    request<MockRule>('/api/interception/rules', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(rule),
    }),
  deleteRule: (id: string) => request<unknown>(`/api/interception/rules/${encodeURIComponent(id)}`, { method: 'DELETE' }),
}
