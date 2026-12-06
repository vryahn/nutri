import { readFileSync } from 'node:fs'
import { stdout } from 'node:process'
import { URL } from 'node:url'

const plan = readFileSync(new URL('../docs/REVISION-INTEGRAL.md', import.meta.url), 'utf8')
const cases = [...plan.matchAll(/^\| ([A-Z]+-\d+)(\\\*)? \| ([^|\n]+) \|/gm)]
if (!cases.length || new Set(cases.map(match => match[1])).size !== cases.length) {
  throw new Error('La batería debe contener casos con identificadores únicos.')
}

const lines = [
  '# Ejecución de la batería de regresión de Nutri',
  '',
  'Catálogo y criterios de aceptación en el repositorio: `docs/REVISION-INTEGRAL.md`.',
  '',
  '- Fecha y responsable: ____',
  '- Versión web, commit nativo y builds: ____',
  '- Navegador, dispositivo, SO, tipo de cuenta de prueba y servicios reales o simulados: ____',
  '',
  'Para cada cliente, registra estado y variante. En la evidencia anota resultado esperado y observado, recibo y limpieza. Para un caso abierto, indica responsable y siguiente comprobación.',
  '',
  '| ID | Caso | Web/PWA | macOS | iPhone | Evidencia y siguiente paso |',
  '| --- | --- | --- | --- | --- | --- |',
]
for (const [, id, critical = '', name] of cases) {
  lines.push(`| ${id}${critical} | ${name} | Pendiente | Pendiente | Pendiente | |`)
}
stdout.write(lines.join('\n') + '\n')
