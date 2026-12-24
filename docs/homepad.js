// In-memory sample rooms only. No Android bridge or home network is needed.
const rooms = [
  {name: 'Living room', title: 'Alpine Afterglow', app: 'YouTube', state: 'playing', volume: 32, position: 215, duration: 900},
  {name: 'Bedroom', title: 'The Crossing', app: 'Netflix', state: 'paused', volume: 16, position: 680, duration: 2520},
  {name: 'Office', title: 'Into the Forest', app: 'YouTube', state: 'off', volume: 22, position: 0, duration: 640}
]
const $ = id => document.getElementById(id)
const film = $('walkthrough')
// Keep the poster and native controls for reduced motion, data saver or autoplay restrictions.
if (!matchMedia('(prefers-reduced-motion: reduce)').matches && !navigator.connection?.saveData) {
  film.play().catch(() => {})
}
const buttons = document.querySelectorAll('.rooms button')
const screenPanel = document.querySelector('.screen')
const clock = seconds => `${Math.floor(seconds / 60)}:${String(seconds % 60).padStart(2, '0')}`
let room = rooms[0]

function timeline() {
  const off = room.state === 'off'
  $('seek').max = room.duration
  $('seek').value = off ? 0 : room.position
  $('time').textContent = off ? '—' : `${clock(room.position)} / ${clock(room.duration)}`
  $('seek').setAttribute('aria-valuetext', $('time').textContent)
}

function render() {
  buttons.forEach((button, i) => {
    const item = rooms[i]
    button.setAttribute('aria-pressed', item === room)
    button.setAttribute('aria-label', `${item.name}, ${item.state}${item.state === 'off' ? '' : ', ' + item.title}`)
    button.dataset.state = item.state
    button.querySelector('small').textContent = item.state === 'off' ? 'Off' : item.title
  })
  const off = room.state === 'off', playing = room.state === 'playing'
  screenPanel.dataset.channel = rooms.indexOf(room)
  screenPanel.dataset.state = room.state
  $('status').textContent = {off: 'Off', playing: 'Playing', paused: 'Paused'}[room.state]
  $('title').textContent = off ? room.name : room.title
  $('source').textContent = off ? 'Press power to turn on this TV' : `${room.name} · ${room.app}`
  $('power').setAttribute('aria-label', off ? 'Turn on' : 'Turn off')
  $('toggle').setAttribute('aria-label', playing ? 'Pause' : 'Play')
  $('toggle').querySelector('path').setAttribute('d', playing ? 'M8 5v14m8-14v14' : 'M7 4l12 8-12 8z')
  $('toggle').disabled = $('seek').disabled = off
  $('volume').textContent = off ? '—' : room.volume
  $('more').disabled = off || room.volume === 100
  $('less').disabled = off || room.volume === 0
  timeline()
}

buttons.forEach((button, i) => button.onclick = () => { room = rooms[i]; render() })
$('toggle').onclick = () => {
  if (room.position === room.duration) room.position = 0
  room.state = room.state === 'playing' ? 'paused' : 'playing'
  render()
}
$('power').onclick = () => { room.state = room.state === 'off' ? 'paused' : 'off'; render() }
$('more').onclick = () => { room.volume = Math.min(100, room.volume + 2); render() }
$('less').onclick = () => { room.volume = Math.max(0, room.volume - 2); render() }
$('seek').oninput = () => {
  room.position = $('seek').valueAsNumber
  if (room.position === room.duration) room.state = 'paused'
  render()
}
render()
setInterval(() => {
  if (document.hidden) return
  for (const item of rooms) {
    if (item.state === 'playing' && ++item.position >= item.duration) {
      item.state = 'paused'
      render()
    }
  }
  if (room.state === 'playing') timeline()
}, 1000)

const choices = document.querySelectorAll('.choices button')
for (const button of choices) {
  button.onclick = () => {
    for (const other of choices) other.setAttribute('aria-pressed', other === button)
    $('shot').src = `images/${button.dataset.shot}.png`
    $('shot').alt = button.dataset.alt
  }
}
