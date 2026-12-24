// Fills a panel with demo sources and demo pages, then puts it back as it was on Ctrl+C.
// Usage: node tools/demo.mjs http://<tablet>:4124
// Album covers, the print thumbnail and the stream's pictures are served on :4125 of this machine; `mise run demo` maps that port to the tablet.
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
      { source: 'infra', key: 'alerts', title: 'Alerts', column: 1 },
      { source: 'infra', key: 'disks', title: 'Disks', column: 1 },
      { source: 'infra', key: 'cpu', title: 'CPU by cluster', column: 2 },
      { source: 'infra', key: 'memory', title: 'Memory by cluster', column: 2 },
      { source: 'workshop', key: 'print', title: 'Printer', column: 3 },
      { source: 'infra', key: 'argocd', title: 'ArgoCD', span: 'tile' },
      { source: 'infra', key: 'restarts', title: 'Restarts 24 h', span: 'tile' },
      { source: 'infra', key: 'backups', title: 'Backups', span: 'tile' },
      { source: 'infra', key: 'ceph', title: 'Ceph', span: 'tile' },
      { source: 'infra', key: 'certs', title: 'Certificates', span: 'tile' },
      { source: 'infra', key: 'traffic', title: 'Traffic', span: 'tile' },
    ],
  },
  {
    id: 'demo-series', title: 'Series', columns: 3, widgets: [
      { source: 'series', key: 'upcoming', title: 'Coming up', column: 1 },
      { source: 'series', key: 'queue', title: 'Downloads', column: 2 },
      { source: 'series', key: 'recent', title: 'Recently added', column: 3 },
      { source: 'series', key: 'health', title: 'Health', span: 'tile' },
      { source: 'series', key: 'missing', title: 'Missing', span: 'tile' },
      { source: 'series', key: 'queue', title: 'Downloads', span: 'tile' },
      { source: 'series', key: 'disk', title: 'Disk', span: 'tile' },
    ],
  },
  {
    id: 'demo-movies', title: 'Movies', columns: 3, widgets: [
      { source: 'media', key: 'playing', title: 'Now playing', column: 1 },
      { source: 'movies', key: 'upcoming', title: 'Coming up', column: 2 },
      { source: 'media', key: 'newMovies', title: 'Recently added', column: 3 },
      { source: 'media', key: 'streams', title: 'Streams', span: 'tile' },
      { source: 'media', key: 'bandwidth', title: 'Bandwidth', span: 'tile' },
      { source: 'movies', key: 'queue', title: 'Downloads', span: 'tile' },
      { source: 'movies', key: 'missing', title: 'Missing', span: 'tile' },
      { source: 'media', key: 'movies', title: 'Library', span: 'tile' },
    ],
  },
  {
    id: 'demo-live', title: 'Twitch', columns: 3, widgets: [
      { source: 'stream', key: 'stream', column: 1 },
      { source: 'stream', key: 'events', title: 'Events', column: 2 },
      { source: 'stream', key: 'chat', title: 'Chat', column: 3 },
      { source: 'stream', key: 'viewers', title: 'Viewers', span: 'tile' },
      { source: 'stream', key: 'followers', title: 'Followers', span: 'tile' },
      { source: 'stream', key: 'subs', title: 'Subs', span: 'tile' },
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

// A PNG, square unless `height` is given; `pixel` returns RGBA.
function png(size, pixel, height = size) {
  const row = size * 4 + 1
  const raw = Buffer.alloc(row * height)
  for (let y = 0; y < height; y++) {
    for (let x = 0; x < size; x++) pixel(x, y).forEach((v, c) => (raw[y * row + 1 + x * 4 + c] = Math.min(255, Math.max(0, v))))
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
  header.writeUInt32BE(height, 4)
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
// A stream preview: an editor full of code and a webcam corner.
const hash = (n) => ((Math.sin(n * 12.9898) * 43758.5453) % 1 + 1) % 1
const preview = png(640, (x, y) => {
  const inCam = x >= 424 && x < 624 && y >= 196 && y < 346
  if (inCam) {
    if (x < 427 || x > 620 || y < 199 || y > 342) return [145, 70, 255, 255]
    const head = Math.hypot(x - 524, y - 252) < 30
    const body = ((x - 524) / 74) ** 2 + ((y - 346) / 52) ** 2 < 1
    const t = (y - 196) / 150
    return head || body ? [26, 18, 40, 255] : [70 - 30 * t, 48 - 20 * t, 110 - 50 * t, 255]
  }
  if (y < 18) return [17, 17, 27, 255]
  if (x < 84) return x > 12 && x < 70 && y % 22 > 12 && y % 22 < 17 && hash(Math.floor(y / 22)) > 0.3 ? [69, 71, 90, 255] : [24, 24, 37, 255]
  const line = Math.floor((y - 26) / 15)
  const yIn = (y - 26) % 15
  const indent = Math.floor(hash(line + 1) * 4) * 22
  const end = 110 + indent + 60 + hash(line + 7) * 300
  if (line >= 0 && yIn > 3 && yIn < 10 && x > 104 + indent && x < end && hash(line + 3) > 0.12) {
    const word = Math.floor((x - indent) / 46 + line)
    const colors = [[203, 166, 247], [137, 180, 250], [166, 227, 161], [250, 179, 135], [205, 214, 244], [205, 214, 244]]
    return (x - indent) % 46 > 40 ? [30, 30, 46, 255] : [...colors[Math.floor(hash(word) * colors.length)], 255]
  }
  return [30, 30, 46, 255]
}, 360)
const avatar = cover([[145, 70, 255], [40, 20, 90]], 160)
// Emotes: a heart and a grin.
const heart = png(56, (x, y) => {
  const u = (x / 56) * 2.6 - 1.3
  const v = 1.25 - (y / 56) * 2.6
  const inside = (u * u + v * v - 1) ** 3 - u * u * v ** 3 <= 0
  return inside ? [255, 77 + 60 * Math.max(0, v), 109, 255] : [0, 0, 0, 0]
})
const grin = png(56, (x, y) => {
  const d = Math.hypot(x - 28, y - 28)
  if (d > 25) return [0, 0, 0, 0]
  const eye = Math.hypot(x - 19, y - 22) < 4 || Math.hypot(x - 37, y - 22) < 4
  const smile = y > 30 && Math.abs(Math.hypot(x - 28, y - 26) - 13) < 2.5
  return eye || smile ? [60, 40, 20, 255] : [255, 200 + (28 - y), 60, 255]
})
const pictures = { '/art/print.png': vase, '/art/stream.png': preview, '/art/avatar.png': avatar, '/art/heart.png': heart, '/art/grin.png': grin }
const covers = tracks.map((t) => cover(t.colors))
const art = createServer((req, res) => {
  const image = pictures[req.url] ?? covers[Number(req.url.match(/^\/art\/(\d+)\.png$/)?.[1])]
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

// ── Infra: plain HTTP, the way the grafana and signoz connectors publish it.
const post = (key, value) => http('POST', `/v1/sources/infra/state/${key}?name=Infra&kind=homelab`, value)
const now = Date.now()
const wave = (i, base, amp, period, noise) => base + amp * Math.sin(i / period) + noise * Math.sin(i * 1.7) * Math.cos(i / 3)
// The CPU lines scroll: each push shifts the waves by one point.
let phase = 0
const cpu = () => [['core', 62, 14], ['edge', 21, 6], ['lab', 38, 12]].map(([name, base, amp], s) => ({
  name,
  points: Array.from({ length: 180 }, (_, i) => [Date.now() - (179 - i) * 2 * MIN, Math.min(100, Math.max(2, wave(i + phase + s * 23, base, amp, 13 + s * 5, 5)))]),
}))
const memory = [['core', 71, 5], ['edge', 38, 3], ['lab', 54, 6]].map(([name, base, amp], s) => ({
  name,
  points: Array.from({ length: 180 }, (_, i) => [now - (180 - i) * 2 * MIN, base + amp * Math.sin(i / (24 + s * 9))]),
}))
const pushCpu = () => post('cpu', { unit: '%', series: cpu() })
await pushCpu()
await post('memory', { unit: '%', series: memory })
await post('alerts', {
  value: 1, label: 'Firing alerts', items: [
    { id: 'backup', title: 'Nightly backup failed', subtitle: 'nas', status: 'critical', detail: 'since 25 min' },
  ],
})
await post('disks', {
  empty: 'No disk data',
  items: [
    ['core /var', 'core · 12.4 GB free', 88],
    ['postgres/data', 'core · 21.7 GB free', 79],
    ['nas /tank', 'nas · 1.62 TB free', 64],
    ['edge /', 'edge · 38.2 GB free', 52],
    ['search/index', 'lab · 9.1 GB free', 47],
    ['lab /var', 'lab · 61.5 GB free', 33],
  ].map(([title, subtitle, fill]) => ({ title, subtitle, status: `${fill}%`, ...(fill >= 85 && { needsYou: true }) })),
})
await post('argocd', {
  empty: 'All synced',
  items: [
    { title: 'billing', subtitle: 'core · default', status: 'OutOfSync', needsYou: true },
    { title: 'search', subtitle: 'lab · default', status: 'Progressing' },
  ],
})
await post('restarts', {
  empty: 'No restart',
  items: [
    { title: 'search-indexer-0', subtitle: '14 restarts · lab · search', status: 'Crashloop', needsYou: true },
    { title: 'mail-relay-6f9c', subtitle: '2 restarts · core · mail', status: 'Restarted' },
  ],
})
await post('backups', { value: '7.5', unit: 'h', status: 'ok' })
await post('ceph', { value: 'OK', status: 'ok' })
await post('certs', { value: 0, label: 'not ready' })
let requests = 12.4
const pushTraffic = () => post('traffic', { value: requests.toFixed(1), unit: 'req/s' })
await pushTraffic()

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

// ── Twitch: a live stream with its chat and events, the way the twitch connector publishes them.
const live = (key, value) => http('POST', `/v1/sources/stream/state/${key}?name=Twitch&kind=twitch`, value)
const went = Date.now() - 83 * MIN
const audience = Array.from({ length: 83 }, (_, i) => Math.round(60 + i * 2.4 + (i > 52 ? 48 : 0) + 14 * Math.sin(i / 4)))
const pushStream = async () => {
  const viewers = audience.at(-1)
  await live('stream', {
    broadcast: {
      live: true, channel: 'Brewline', title: 'Building a desk dashboard in Kotlin · day 12',
      category: 'Software and Game Development', since: went, viewers, peak: Math.max(...audience),
      history: audience, image: `${artBase}/art/stream.png`, avatar: `${artBase}/art/avatar.png`,
    },
  })
  await live('viewers', { value: viewers, label: `peak ${Math.max(...audience)}` })
}
const events = [
  ['pixelpush', 'Subscribed · Tier 1', 'Sub', '#9887EF', 2],
  ['Night Owl Dev', 'Raided with 48 viewers', 'Raid', '#E76624', 9],
  ['kettle', 'Cheered 500 bits', 'Bits', '#338CED', 14],
  ['lea_rs', 'Followed', 'Follow', '#00A888', 17],
  ['mira_codes', 'Gifted 5 subs', 'Gift', '#9887EF', 25],
  ['sam_k', 'Resubscribed · 14 months · still here for the coffee', 'Sub', '#9887EF', 31],
  ['tobi', 'Followed', 'Follow', '#00A888', 40],
  ['quietfox', 'Followed', 'Follow', '#00A888', 52],
]
await live('events', {
  empty: 'No follows, subs or raids yet',
  items: events.map(([title, subtitle, status, color, m]) => ({ title, subtitle, status, color, detail: `${m} min ago` })),
})
await live('followers', { value: 12480, label: '+38 today' })
await live('subs', { value: 214, label: '251 points' })
const emote = (text) => {
  const found = []
  for (const [name, image] of [['sipHeart', 'heart'], ['sipGrin', 'grin']]) {
    for (let i = text.indexOf(name); i >= 0; i = text.indexOf(name, i + 1)) found.push({ from: i, to: i + name.length, image: `${artBase}/art/${image}.png` })
  }
  return found.length ? { emotes: found } : {}
}
const people = { Brewline: ['#E91916', 'broadcaster'], ModBot: ['#00FF7F', 'moderator'], mira_codes: ['#8A2BE2'], tobi: ['#1E90FF'], nightowl_dev: ['#FF7F50'], kettle: [], lea_rs: ['#2E8B57'], pixelpush: ['#DAA520'], sam_k: ['#5F9EA0'] }
const said = [
  ['tobi', 'is that Compose running on Android 8?'],
  ['mira_codes', 'the radar map is so clean sipHeart'],
  ['nightowl_dev', 'what font is that?'],
  ['Brewline', 'Inter for the text, JetBrains Mono for numbers'],
  ['kettle', 'sipGrin sipGrin sipGrin'],
  ['lea_rs', 'how do you read the chat without a token?'],
  ['Brewline', 'anonymous IRC, read only'],
  ['pixelpush', 'first time here, love the coffee colours'],
  ['ModBot', 'Be kind in chat. Links need a mod.'],
  ['tobi', 'does the page switch by itself when you go live?'],
  ['mira_codes', 'yes, focusWhen on the live key sipHeart'],
  ['sam_k', 'the tiles at the bottom are a nice touch'],
  ['nightowl_dev', 'raid squad still here sipGrin'],
  ['kettle', 'can it show my printer too?'],
  ['Brewline', 'it already does, look at the infra page'],
  ['lea_rs', 'ok I am building one this weekend'],
]
const chat = []
let spoken = 0
const say = () => {
  const [user, text] = said[spoken++ % said.length]
  const [color, badge] = people[user] ?? []
  chat.push({ id: `m${spoken}`, user, ...(color && { color }), ...(badge && { badge }), text, ...emote(text) })
  if (spoken === 9) chat.push({ id: 'sub', user: 'pixelpush', notice: "pixelpush subscribed at Tier 1. They've subscribed for 3 months!", text: 'keep it up sipHeart', ...emote('keep it up sipHeart') })
  chat.splice(0, Math.max(0, chat.length - 30))
}
for (let i = 0; i < 12; i++) say()
const pushChat = () => live('chat', { chat })
await pushStream()
await pushChat()
const chatter = setInterval(() => {
  say()
  pushChat().catch(() => {})
}, 2500)

// ── Series: the way the sonarr connector publishes them.
const show = (key, value) => http('POST', `/v1/sources/series/state/${key}?name=Sonarr&kind=sonarr`, value)
const clock = (days, h, m = 0) => {
  const d = new Date(at(days, h, m))
  const time = `${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}`
  return days === 0 ? `Today ${time}` : `Tomorrow ${time}`
}
await show('upcoming', {
  empty: 'Nothing airs in the next 7 days',
  items: [
    { title: 'The Long Harbor', subtitle: `${clock(0, 3)} · S03E07`, detail: 'Low Water', status: 'Downloaded' },
    { title: 'Copper & Pine', subtitle: `${clock(0, 9)} · S01E04`, detail: 'The Second Kiln', status: 'Downloading' },
    { title: 'Orbit Street', subtitle: `${clock(0, 21)} · S02E10`, detail: 'Apogee' },
    { title: 'Night Shift Kitchen', subtitle: `${clock(1, 2, 30)} · S05E02`, detail: 'Mise en Place' },
    { title: 'Lanternfall', subtitle: `${clock(1, 22)} · S01E01`, detail: 'Pilot' },
  ],
})
const downloads = [
  { id: 1, title: 'Copper & Pine', code: 'S01E04', detail: 'The Second Kiln', progress: 46, status: 'Downloading' },
  { id: 2, title: 'The Quiet Valley', code: 'S02E01–10', progress: 81, status: 'Downloading' },
  { id: 3, title: 'Orbit Street', subtitle: 'No files found are eligible for import', status: 'Blocked', needsYou: true },
  { id: 4, title: 'Night Shift Kitchen', code: 'S04E12', detail: 'Last Service', status: 'Queued' },
]
const pushQueue = () => show('queue', {
  empty: 'Nothing downloading',
  items: downloads.map(({ progress, code, ...d }) => ({
    ...d,
    ...(code && { subtitle: [...(progress !== undefined ? [`${progress}%`, `${Math.max(1, Math.round((100 - progress) / 3))}m`] : []), code].join(' · ') }),
  })),
})
await pushQueue()
await show('recent', {
  empty: 'Nothing imported yet',
  items: [
    ['The Long Harbor', 'S03E07 · Low Water', '40 min ago', 'WEBDL-1080p'],
    ['Lanternfall', 'S00E01 · Teaser', '3 h ago', 'WEBDL-720p'],
    ['Copper & Pine', 'S01E03 · Glaze', '1 d ago', 'WEBDL-1080p'],
    ['The Quiet Valley', 'S01E10 · First Snow', '2 d ago', 'Bluray-1080p'],
    ['Orbit Street', 'S02E09 · Perigee', '6 d ago', 'HDTV-1080p'],
  ].map(([title, episode, ago, status]) => {
    const [code, name] = episode.split(' · ')
    return { title, subtitle: `${code} · ${ago}`, detail: name, status }
  }),
})
await show('health', {
  value: 1, label: 'Sonarr health',
  items: [{ title: 'Indexers unavailable due to failures: Harbor Index', subtitle: 'Indexer status', status: 'warning', needsYou: true }],
})
await show('missing', { value: 12, label: 'aired, not downloaded' })
await show('disk', { value: '1.4', unit: 'TB', label: 'free on /tv' })

// ── Movies: the way the radarr and plex connectors publish them, under other ids than theirs.
const film = (key, value) => http('POST', `/v1/sources/movies/state/${key}?name=Radarr&kind=radarr`, value)
const plex = (key, value) => http('POST', `/v1/sources/media/state/${key}?name=Plex&kind=plex`, value)
const release = (days) => {
  if (days < 2) return days === 0 ? 'Today' : 'Tomorrow'
  const d = new Date(today + days * day)
  return days < 7 ? d.toLocaleDateString('en-GB', { weekday: 'short' }) : d.toLocaleDateString('en-GB', { day: 'numeric', month: 'short' })
}
await film('upcoming', {
  empty: 'No release in the next 30 days',
  items: [
    { title: 'Paper Comets', subtitle: `Digital · ${release(0)}`, status: 'Downloading' },
    { title: 'Northern Static', subtitle: `Digital · ${release(0)}`, status: 'Missing' },
    { title: 'The Salt Road', subtitle: `In cinemas · ${release(1)}` },
    { title: 'Quiet Engines', subtitle: `Digital · ${release(3)}` },
    { title: 'Midnight Ferry', subtitle: `Physical · ${release(5)}` },
    { title: 'Glass Orchard', subtitle: `In cinemas · ${release(12)}` },
  ],
})
await film('queue', {
  empty: 'Nothing downloading',
  items: [
    { id: 1, title: 'Paper Comets', subtitle: '63% · 12m · WEBDL-1080p', detail: '2026', status: 'Downloading' },
    { id: 2, title: 'Lantern Bay', subtitle: 'Bluray-2160p', detail: '2025', status: 'Queued' },
  ],
})
await film('missing', { value: 3, label: 'released, not downloaded' })
const viewers = [
  { id: 's1', title: 'Copper & Pine · S01E03', user: 'sam', done: 42, decision: 'Direct play', detail: 'Glaze', status: 'Playing' },
  { id: 's2', title: 'The Last Lighthouse', user: 'mira', done: 77, decision: 'Transcode', detail: '2019', status: 'Playing' },
  { id: 's3', title: 'Orbit Street · S02E09', user: 'alex', done: 18, decision: 'Direct stream', detail: 'Perigee', status: 'Paused' },
]
const pushPlaying = () => plex('playing', {
  empty: 'Nothing playing',
  items: viewers.map(({ user, done, decision, ...v }) => ({ ...v, subtitle: `${user} · ${done}% · ${decision}` })),
})
await pushPlaying()
await plex('streams', { value: 3, label: '1 transcoding' })
await plex('bandwidth', { value: '31', unit: 'Mbps', label: 'out to players' })
await plex('newMovies', {
  empty: 'No movie yet',
  items: [
    ['The Last Lighthouse', 2019, '2 h ago', '4K'],
    ['Saltwater Kings', 2024, '1 d ago', '1080p'],
    ['Kettle & Smoke', 2023, '2 d ago', '1080p'],
    ['A Field of Antennas', 2025, '4 d ago', '4K'],
    ['Copperline', 2021, '6 d ago', '1080p'],
    ['The Paper Tide', 2018, '9 d ago', 'SD'],
  ].map(([title, year, ago, status], i) => ({ id: `m${i}`, title, subtitle: `${year} · ${ago}`, status })),
})
await plex('movies', { value: 1284, label: 'movies' })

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
  downloads.forEach((d) => d.progress !== undefined && (d.progress = Math.min(99, d.progress + 1)))
  await pushQueue().catch(() => {})
  viewers.forEach((v) => v.status === 'Playing' && (v.done = Math.min(99, v.done + 1)))
  await pushPlaying().catch(() => {})
  requests = Math.max(6, requests + (Math.random() - 0.5) * 2)
  await pushTraffic().catch(() => {})
  audience.push(Math.max(40, audience.at(-1) + Math.round((Math.random() - 0.45) * 12)))
  await pushStream().catch(() => {})
}, 4000)

console.log('Demo running on', base, '- Ctrl+C restores the panel')
process.on('SIGINT', async () => {
  clearInterval(timer)
  clearInterval(chatter)
  agents.close()
  home.close()
  art.close()
  for (const id of ['infra', 'agents', 'home', 'code', 'workshop', 'stream', 'series', 'movies', 'media']) await http('DELETE', `/v1/sources/${id}`).catch(() => {})
  await http('PUT', '/v1/pages', before.pages).catch(() => {})
  await http('PUT', '/v1/settings', before.settings).catch(() => {})
  process.exit(0)
})
