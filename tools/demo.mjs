// Fills a panel with demo sources and two demo pages, then puts it back as it was on Ctrl+C.
// Usage: node tools/demo.mjs http://<tablet>:4124
const base = (process.argv[2] ?? 'http://127.0.0.1:4124').replace(/\/$/, '')
const MIN = 60_000

const http = (method, path, body) =>
  fetch(base + path, { method, body: body === undefined ? undefined : JSON.stringify(body) }).then((r) => {
    if (!r.ok) throw new Error(`${method} ${path}: ${r.status}`)
    return r.status === 204 ? null : r.json()
  })

// Saved first, restored on exit.
const before = { pages: await http('GET', '/v1/pages'), settings: await http('GET', '/v1/settings') }

await http('PUT', '/v1/pages', [
  {
    id: 'demo-today', title: 'Today', columns: 2, widgets: [
      { source: 'agents', key: 'sessions', title: 'Agents' },
      { source: 'home', key: 'weather', title: 'Weather' },
      { source: 'home', key: 'living' },
    ],
  },
  {
    id: 'demo-infra', title: 'Infra', columns: 2, widgets: [
      { source: 'infra', key: 'cpu', title: 'CPU' },
      { source: 'infra', key: 'memory', title: 'Memory' },
      { source: 'infra', key: 'alerts', title: 'Alerts' },
    ],
  },
])
await http('PUT', '/v1/settings', { rotate: true, rotateSeconds: 8, sourcePages: false })

// A source that pushes over WebSocket and gets taps back.
function socketSource(info, onAction = () => {}) {
  const ws = new WebSocket(`${base.replace(/^http/, 'ws')}/v1/ws`)
  const queue = []
  const send = (msg) => (ws.readyState === WebSocket.OPEN ? ws.send(JSON.stringify(msg)) : queue.push(msg))
  ws.addEventListener('open', () => {
    ws.send(JSON.stringify({ type: 'hello', protocol: 1, source: info }))
    queue.splice(0).forEach(send)
  })
  ws.addEventListener('message', (e) => {
    const msg = JSON.parse(e.data)
    if (msg.type === 'action') onAction(msg)
  })
  return { state: (key, value) => send({ type: 'state', key, value }), close: () => ws.close() }
}

// ── Agents: sessions that move between working and waiting for you.
const sessions = [
  { id: 'a1', title: 'Refactor the billing service', project: 'api', status: 'working', activity: 'Edit' },
  { id: 'a2', title: 'Write the v2.3 release notes', project: 'docs', status: 'working', activity: 'Read' },
  { id: 'a3', title: 'Investigate the flaky e2e test', project: 'web', status: 'working', activity: 'Bash' },
  { id: 'a4', title: 'Upgrade Postgres to 18', project: 'infra', status: 'background', activity: null },
]
const agents = socketSource({ id: 'agents', name: 'Agents', kind: 'hooked' })
const pushSessions = () => {
  const items = sessions.map((s) => ({ ...s, needsYou: s.status === 'waiting' || s.status === 'attention' }))
  agents.state('sessions', { value: items.filter((i) => i.needsYou).length, label: 'Waiting for you', items })
}

// ── Home: weather and a light group whose switch works.
const lights = [
  { id: 'lamp', label: 'Lamp', on: true, level: 80 },
  { id: 'ceiling', label: 'Ceiling', on: false, level: 0 },
]
const home = socketSource({ id: 'home', name: 'Home', kind: 'homeassistant' }, ({ key, item }) => {
  if (key !== 'living') return
  if (item === 'living') {
    const on = !lights.some((l) => l.on)
    lights.forEach((l) => Object.assign(l, { on, level: on ? 80 : 0 }))
  } else {
    const l = lights.find((x) => x.id === item)
    if (l) Object.assign(l, { on: !l.on, level: l.on ? 0 : 80 })
  }
  pushLights()
})
const pushLights = () => {
  const on = lights.filter((l) => l.on)
  const summary = !on.length ? 'All off' : on.length === lights.length ? 'All on · 80%' : `${on.length} of ${lights.length} on`
  home.state('living', {
    id: 'living', label: 'Living room', switch: on.length > 0, summary, tap: {},
    parts: lights.map((l) => ({ id: l.id, label: l.label, switch: l.on, state: l.on ? 'on' : 'off', tap: {} })),
  })
}
const day = 24 * 60 * MIN
const today = new Date().setHours(12, 0, 0, 0)
home.state('weather', {
  condition: 'partlycloudy', temperature: 18, unit: '°C', humidity: 62, wind: '14 km/h',
  forecast: [['partlycloudy', 19, 11], ['sunny', 22, 12], ['sunny', 23, 13], ['rainy', 17, 10], ['cloudy', 18, 9]]
    .map(([condition, high, low], i) => ({
      t: today + i * day,
      day: i ? new Date(today + i * day).toLocaleDateString('en-US', { weekday: 'short' }) : 'Today',
      condition, high, low,
    })),
})

// ── Infra: plain HTTP, the way a script on a server would push.
const post = (key, value) => http('POST', `/v1/sources/infra/state/${key}?name=Infra&kind=homelab`, value)
const now = Date.now()
const wave = (i, base, amp, period, noise) => base + amp * Math.sin(i / period) + noise * Math.sin(i * 1.7) * Math.cos(i / 3)
// The CPU line scrolls: each push shifts the wave by one point.
let phase = 0
const cpu = () => Array.from({ length: 180 }, (_, i) => [Date.now() - (179 - i) * 2 * MIN, Math.max(2, wave(i + phase, 34, 14, 14, 6))])
const memory = ['api', 'db', 'cache'].map((name, s) => ({
  name,
  points: Array.from({ length: 180 }, (_, i) => [now - (180 - i) * 2 * MIN, (1.2 + s * 0.9 + 0.25 * Math.sin(i / (20 + s * 7))) * 1024 ** 3]),
}))
const pushCpu = () => post('cpu', { label: 'Last 6 hours', unit: '%', series: [{ name: 'cpu', points: cpu() }] })
await pushCpu()
await post('memory', { label: 'Last 6 hours', unit: 'bytes', series: memory })
await post('alerts', {
  value: 1, label: 'Firing alerts', items: [
    { id: 'backup', title: 'Nightly backup failed', subtitle: 'nas', status: 'critical', detail: 'since 25 min' },
  ],
})

pushSessions()
pushLights()

// Something happens every few seconds.
let tick = 0
const timer = setInterval(async () => {
  tick++
  const s = sessions[tick % 3]
  s.status = s.status === 'waiting' ? 'working' : 'waiting'
  s.activity = s.status === 'working' ? ['Edit', 'Bash', 'Grep'][tick % 3] : null
  pushSessions()
  phase += 2
  await pushCpu().catch(() => {})
}, 4000)

console.log('Demo running on', base, '- Ctrl+C restores the panel')
process.on('SIGINT', async () => {
  clearInterval(timer)
  agents.close()
  home.close()
  for (const id of ['infra', 'agents', 'home']) await http('DELETE', `/v1/sources/${id}`).catch(() => {})
  await http('PUT', '/v1/pages', before.pages).catch(() => {})
  await http('PUT', '/v1/settings', before.settings).catch(() => {})
  process.exit(0)
})
