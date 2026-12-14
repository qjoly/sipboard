// Fills a panel with demo sources and two demo pages, then puts it back as it was on Ctrl+C.
// Usage: node tools/demo.mjs http://<tablet>:4124
// Album covers and the print thumbnail are served on :4125 of this machine; `mise run demo` maps that port to the tablet.
import { createServer } from 'node:http'
import { crc32, deflateSync } from 'node:zlib'

const base = (process.argv[2] ?? 'http://127.0.0.1:4124').replace(/\/$/, '')
const artBase = process.env.DEMO_ART_BASE ?? 'http://127.0.0.1:4125'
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
    id: 'demo-today', title: 'Today', columns: 3, widgets: [
      { source: 'home', key: 'agenda', title: 'Agenda' },
      { source: 'home', key: 'weather', title: 'Weather' },
      { source: 'home', key: 'radar' },
      { source: 'home', key: 'music' },
      { source: 'home', key: 'living' },
    ],
  },
  {
    id: 'demo-code', title: 'Code', columns: 2, widgets: [
      { source: 'code', key: 'notifications', title: 'Notifications' },
      { source: 'agents', key: 'sessions', title: 'Agents' },
      { source: 'code', key: 'reviews', title: 'To review', span: 'tile' },
      { source: 'code', key: 'mentions', title: 'Mentions', span: 'tile' },
    ],
  },
  {
    id: 'demo-infra', title: 'Infra', columns: 3, widgets: [
      { source: 'infra', key: 'cpu', title: 'CPU' },
      { source: 'infra', key: 'memory', title: 'Memory' },
      { source: 'infra', key: 'alerts', title: 'Alerts' },
      { source: 'workshop', key: 'print', title: 'Printer' },
    ],
  },
])
await http('PUT', '/v1/settings', { rotate: true, rotateSeconds: 6, sourcePages: false })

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
// `more` is what a tap on a session shows, as hooked's desk-panel extension sends it.
const sessions = [
  {
    id: 'a1', title: 'Refactor the billing service', project: 'api', status: 'working', activity: 'Edit',
    branch: 'refactor/billing', model: 'Opus 5.5 · high', cost: '$4.12', context: '86k tokens', started: '1 h 20 ago', prompts: 6,
    todo: { done: 3, total: 5, label: 'Moving invoice totals to the money type' },
    asked: 'Split the billing service so that invoices and payments live in their own modules.',
    reply: 'Invoices have their own module now. Next I move the payment retries, then run the whole test suite.',
    question: 'The old invoice endpoint has no caller left. Remove it, or keep it for one more release?',
  },
  {
    id: 'a3', title: 'Investigate the flaky e2e test', project: 'web', status: 'working', activity: 'Bash',
    branch: 'fix/e2e-login', model: 'Sonnet 5 · medium', cost: '$0.86', context: '41k tokens', started: '25 min ago', prompts: 2,
    todo: { done: 1, total: 3, label: 'Reproducing the failure locally' },
    asked: 'The login e2e test fails one run in five on CI. Find out why.',
    reply: 'It only fails when it runs after the signup test: both use the same seeded user.',
    question: 'Should each test get its own database, or should I reset it between files?',
  },
  {
    id: 'a4', title: 'Upgrade Postgres to 18', project: 'infra', status: 'background', activity: null,
    branch: 'main', model: 'Opus 5.5 · xhigh', cost: '$2.40', context: '64k tokens', started: '2 h ago', prompts: 4,
    jobs: [{ title: 'pg_upgrade on the staging replica', subtitle: 'bash · started 12 min ago', status: 'running' }],
    asked: 'Upgrade the staging cluster to Postgres 18, replica first.',
    reply: 'The replica is upgrading. I will check replication lag once it is back, before touching the primary.',
  },
  {
    id: 'a5', title: 'Translate the onboarding emails', project: 'web', status: 'working', activity: 'Read',
    branch: 'feat/onboarding-i18n', model: 'Sonnet 5 · low', cost: '$0.31', context: '18k tokens', started: '12 min ago', prompts: 1,
    asked: 'Translate the three onboarding emails into German and Spanish, keeping the placeholders.',
    reply: 'German is done. Spanish next; two placeholders were inside links, I kept them as they were.',
  },
  {
    id: 'a6', title: 'Write the v2.3 release notes', project: 'docs', status: 'idle', activity: null,
    branch: 'docs/v2.3', model: 'Haiku 5', cost: '$0.08', context: '9k tokens', started: '3 h ago', prompts: 3,
    asked: 'Draft the release notes for v2.3 from the merged pull requests.',
    reply: 'The draft is in docs/releases/v2.3.md, grouped by area. Tell me if the breaking changes need a migration note.',
  },
]
const moreOf = (s) => ({
  subtitle: `${s.project} · ${s.branch}`,
  ...(s.todo && { progress: s.todo }),
  blocks: [
    ...(s.status === 'waiting' ? [{ label: 'Question', text: s.question }] : []),
    ...(s.jobs ? [{ label: 'Background', items: s.jobs }] : []),
    { label: 'You asked', text: s.asked },
    ...(s.status === 'waiting' ? [] : [{ label: 'Last reply', text: s.reply }]),
  ],
  facts: [
    { label: 'Model', value: s.model }, { label: 'Cost', value: s.cost }, { label: 'Context', value: s.context },
    { label: 'Started', value: s.started }, { label: 'Prompts', value: String(s.prompts) },
  ],
})
const agents = socketSource({ id: 'agents', name: 'Agents', kind: 'hooked' })
const pushSessions = () => {
  const items = sessions.map(({ id, title, project, status, activity, ...s }) => ({
    id, title, project, status, activity, needsYou: status === 'waiting' || status === 'attention',
    more: moreOf({ project, status, ...s }),
  }))
  agents.state('sessions', { value: items.filter((i) => i.needsYou).length, label: 'Waiting for you', items })
}

// ── Home: weather and a light group whose switch works.
const lights = [
  { id: 'lamp', label: 'Lamp', on: true, level: 80 },
  { id: 'ceiling', label: 'Ceiling', on: false, level: 0 },
]
const home = socketSource({ id: 'home', name: 'Home', kind: 'homeassistant' }, ({ key, item }) => {
  if (key === 'music') return playerAction(item)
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

// ── Music: a fictional player whose controls work.
const tracks = [
  { title: 'Slow Pour', artist: 'Kettle Club', album: 'Morning Batch', duration: 214, colors: [[214, 120, 72], [58, 32, 60]] },
  { title: 'Harbor Lights', artist: 'Low Tide Radio', album: 'Night Shift', duration: 252, colors: [[40, 90, 150], [14, 22, 48]] },
  { title: 'Static Bloom', artist: 'Ada & the Valves', album: 'Warm Up', duration: 178, colors: [[120, 170, 90], [30, 54, 40]] },
]
const player = { i: 0, playing: true, position: 63, positionAt: Date.now() }
const elapsed = () => player.position + (player.playing ? (Date.now() - player.positionAt) / 1000 : 0)
const playerAction = (item) => {
  const at = elapsed()
  if (item === 'playPause') Object.assign(player, { playing: !player.playing, position: at })
  else Object.assign(player, { i: (player.i + (item === 'next' ? 1 : tracks.length - 1)) % tracks.length, position: 0 })
  player.positionAt = Date.now()
  pushMusic()
}
const pushMusic = () => {
  const { title, artist, album, duration } = tracks[player.i]
  home.state('music', {
    media: {
      label: 'Office speaker', state: player.playing ? 'playing' : 'paused', title, artist, album,
      art: `${artBase}/art/${player.i}.png`, duration, position: player.position, positionAt: player.positionAt,
    },
    controls: ['previous', 'playPause', 'next'].map((id) => ({ id, tap: {} })),
  })
}

// A square PNG; `pixel` returns RGBA.
function png(size, pixel) {
  const row = size * 4 + 1
  const raw = Buffer.alloc(row * size)
  for (let y = 0; y < size; y++) {
    for (let x = 0; x < size; x++) pixel(x, y).forEach((v, c) => (raw[y * row + 1 + x * 4 + c] = Math.min(255, v)))
  }
  const chunk = (type, data) => {
    const out = Buffer.alloc(12 + data.length)
    out.writeUInt32BE(data.length)
    out.write(type, 4, 'latin1')
    data.copy(out, 8)
    out.writeUInt32BE(crc32(out.subarray(4, 8 + data.length)), 8 + data.length)
    return out
  }
  const header = Buffer.alloc(13)
  header.writeUInt32BE(size, 0)
  header.writeUInt32BE(size, 4)
  header[8] = 8 // bit depth
  header[9] = 6 // RGBA
  return Buffer.concat([
    Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]),
    chunk('IHDR', header), chunk('IDAT', deflateSync(raw)), chunk('IEND', Buffer.alloc(0)),
  ])
}
// A cover: a diagonal gradient with a soft disc.
const cover = ([a, b], size = 320) => png(size, (x, y) => {
  const t = (x + y) / (2 * size)
  const glow = Math.max(0, 1 - Math.hypot(x - size * 0.62, y - size * 0.4) / size / 0.22) ** 1.5 * 0.55
  return [0, 1, 2].map((c) => a[c] * (1 - t) + b[c] * t + 255 * glow).concat(255)
})
// A slicer-style thumbnail: an orange vase with visible layers on a transparent background.
const vase = png(300, (x, y) => {
  const t = (y - 30) / 240
  const w = 55 + 35 * Math.sin(t * Math.PI * 1.2 + 0.3)
  const dx = x - 150
  if (t < 0 || t > 1 || Math.abs(dx) > w) return [0, 0, 0, 0]
  const shade = 0.65 + 0.35 * Math.cos((dx / w) * 1.2) - (y % 6 < 1 ? 0.12 : 0)
  return [230 * shade, 120 * shade, 60 * shade, 255]
})
const covers = tracks.map((t) => cover(t.colors))
const art = createServer((req, res) => {
  const image = req.url === '/art/print.png' ? vase : covers[Number(req.url.match(/^\/art\/(\d+)\.png$/)?.[1])]
  if (!image) return res.writeHead(404).end()
  res.writeHead(200, { 'content-type': 'image/png' }).end(image)
}).listen(Number(new URL(artBase).port || 80))

const day = 24 * 60 * MIN
const today = new Date().setHours(12, 0, 0, 0)

// ── Agenda: the next meeting in 25 minutes, then tomorrow (later days would show in the tablet's language).
const midnight = new Date().setHours(0, 0, 0, 0)
const soon = (minutes) => Math.ceil((Date.now() + minutes * MIN) / (5 * MIN)) * 5 * MIN
const at = (days, h, m = 0) => midnight + days * day + (h * 60 + m) * MIN
const event = (title, start, minutes, calendar, location) => ({ title, start, end: start + minutes * MIN, calendar, location })
home.state('agenda', {
  calendars: ['Work', 'Personal', 'Family'],
  agenda: [
    event('Standup', soon(25), 15, 'Work'),
    event('Design review', soon(180), 60, 'Work', 'Room 2'),
    { title: "Alex's birthday", start: at(1, 0), end: at(2, 0), allDay: true, calendar: 'Family' },
    event('Dentist', at(1, 9, 30), 45, 'Personal', 'Main Street'),
    event('Lunch with Sam', at(1, 12, 30), 60, 'Personal'),
  ].sort((a, b) => a.start - b.start),
})
home.state('weather', {
  condition: 'partlycloudy', temperature: 18, unit: '°C', humidity: 62, wind: '14 km/h',
  forecast: [['partlycloudy', 19, 11], ['sunny', 22, 12], ['sunny', 23, 13], ['rainy', 17, 10], ['cloudy', 18, 9]]
    .map(([condition, high, low], i) => ({
      t: today + i * day,
      day: i ? new Date(today + i * day).toLocaleDateString('en-US', { weekday: 'short' }) : 'Today',
      condition, high, low,
    })),
})

// ── Radar: RainViewer's real frames over a city that is nobody's home here.
const esri = 'https://server.arcgisonline.com/ArcGIS/rest/services/Canvas'
const pushRadar = async () => {
  const maps = await (await fetch('https://api.rainviewer.com/public/weather-maps.json')).json()
  home.state('radar', {
    label: 'Radar',
    map: {
      lat: 52.37, lon: 4.9, zoom: 9, scale: 1.5,
      tiles: `${esri}/World_Dark_Gray_Base/MapServer/tile/{z}/{y}/{x}`,
      labels: `${esri}/World_Dark_Gray_Reference/MapServer/tile/{z}/{y}/{x}`,
      overlayMaxZoom: 7, faint: '#A8D4F0',
      overlay: maps.radar.past.map((f) => ({ t: f.time * 1000, tiles: `${maps.host}${f.path}/256/{z}/{x}/{y}/2/1_1.png` })),
      attribution: 'Esri, HERE, Garmin, © OpenStreetMap · RainViewer',
    },
  })
}
await pushRadar().catch(() => {})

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

// ── Code: pull requests to review and CI on main, the way the github connector publishes them.
const code = (key, value) => http('POST', `/v1/sources/code/state/${key}?name=GitHub&kind=github`, value)
await code('reviews', {
  value: 2, label: 'Waiting for your review', items: [
    { id: 'web#412', title: 'Add dark mode to the settings page', subtitle: 'web #412 · maya', detail: '12 min ago', status: 'Passing' },
    { id: 'api#127', title: 'Bump the Postgres driver to 42.8', subtitle: 'api #127 · renovate', detail: '3 h ago', status: 'Failing' },
  ],
})
await code('notifications', {
  value: 5, label: 'Unread notifications', items: [
    { id: 'n1', title: 'Can we ship the export before Friday?', subtitle: 'acme/web · Issue', detail: '8 min ago', status: 'Mention', needsYou: true },
    { id: 'n2', title: 'Add dark mode to the settings page', subtitle: 'acme/web · PR', detail: '12 min ago', status: 'Review' },
    { id: 'n3', title: 'Release notes for v2.3', subtitle: 'acme/docs · CI', detail: '2 h ago', status: 'CI' },
    { id: 'n4', title: 'Postgres 18 on staging', subtitle: 'acme/infra · PR', detail: '6 h ago', status: 'Comment' },
    { id: 'n5', title: 'v2.2.1', subtitle: 'acme/api · Release', detail: 'yesterday', status: 'Watching' },
  ],
})
await code('mentions', {
  value: 1, label: 'Mentioning you', items: [
    { id: 'n1', title: 'Can we ship the export before Friday?', subtitle: 'acme/web · Issue', detail: '8 min ago', status: 'Mention', needsYou: true },
  ],
})
const repos = [
  { title: 'web', subtitle: 'main · Fix the flaky e2e login test', detail: '5 min ago', status: 'Pending' },
  { title: 'api', subtitle: 'main · Refactor the billing service', detail: '18 min ago', status: 'Passing' },
  { title: 'docs', subtitle: 'main · Release notes for v2.3', detail: '2 h ago', status: 'Failing' },
  { title: 'mobile', subtitle: 'main · Cache the settings screen', detail: '4 h ago', status: 'Passing' },
  { title: 'infra', subtitle: 'main · Postgres 18 on staging', detail: '6 h ago', status: 'Passing' },
  { title: 'design', subtitle: 'main · New button sizes', detail: 'yesterday', status: 'Passing' },
]
const pushCi = () => {
  return code('ci', { items: repos.map((r) => ({ id: r.title, ...r, ...(r.status === 'Failing' && { needsYou: true }) })) })
}
await pushCi()

// ── Printer: a print under way, the way the moonraker connector publishes it.
const print = { progress: 0.62, elapsed: 4460, estimate: 7300 }
const pushPrint = () => http('POST', '/v1/sources/workshop/state/print?name=Printer&kind=moonraker', {
  print: {
    state: 'printing', label: 'Printing', file: 'twisted-vase', thumbnail: `${artBase}/art/print.png`,
    progress: print.progress, elapsed: print.elapsed, left: print.estimate - print.elapsed,
    layer: Math.round(print.progress * 180), layers: 180,
    temps: [{ name: 'Nozzle', value: 214.6, target: 215 }, { name: 'Bed', value: 59.8, target: 60 }],
  },
})
await pushPrint()

pushSessions()
pushLights()
pushMusic()

// Something happens every few seconds.
let tick = 0
const timer = setInterval(async () => {
  tick++
  const s = sessions[tick % 2]
  s.status = s.status === 'waiting' ? 'working' : 'waiting'
  s.activity = s.status === 'working' ? ['Edit', 'Bash', 'Grep'][tick % 3] : null
  pushSessions()
  phase += 2
  // The web build finishes, then a new push starts it again.
  repos[0].status = tick % 4 < 2 ? 'Pending' : 'Passing'
  await pushCi().catch(() => {})
  if (elapsed() >= tracks[player.i].duration) playerAction('next')
  await pushCpu().catch(() => {})
  Object.assign(print, { progress: Math.min(0.99, print.progress + 0.004), elapsed: print.elapsed + 30 })
  await pushPrint().catch(() => {})
}, 4000)

console.log('Demo running on', base, '- Ctrl+C restores the panel')
process.on('SIGINT', async () => {
  clearInterval(timer)
  agents.close()
  home.close()
  art.close()
  for (const id of ['infra', 'agents', 'home', 'code', 'workshop']) await http('DELETE', `/v1/sources/${id}`).catch(() => {})
  await http('PUT', '/v1/pages', before.pages).catch(() => {})
  await http('PUT', '/v1/settings', before.settings).catch(() => {})
  process.exit(0)
})
