// Fails if the first page needs more JavaScript than agreed. Run it after `npm run build`.
import { readdirSync, readFileSync } from 'node:fs'
import { gzipSync } from 'node:zlib'

const LIMIT_KB = 150
const html = readFileSync('dist/index.html', 'utf8')
const kilobytes = file => gzipSync(readFileSync(file)).length / 1024

const first = [...html.matchAll(/(?:src|href)="\/(assets\/[^"]+\.js)"/g)].map(m => `dist/${m[1]}`)
const total = first.reduce((sum, file) => sum + kilobytes(file), 0)
for (const file of readdirSync('dist/assets').filter(f => f.endsWith('.js'))) {
  console.log(`${kilobytes(`dist/assets/${file}`).toFixed(1).padStart(8)} KB  ${file}${first.includes(`dist/assets/${file}`) ? '  (first page)' : ''}`)
}
console.log(`First page: ${total.toFixed(1)} KB of at most ${LIMIT_KB} KB, compressed`)
if (first.length === 0 || total > LIMIT_KB) process.exit(1)
