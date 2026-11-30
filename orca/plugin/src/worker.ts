// Роли метаоркестратора: настройки в Settings Orca → файл, который читает metaorc-launch.
//
// Почему файл, а не «оркестратор спросит у Orca»: харнес и модель выбирает metaorc-launch при
// каждом запуске агента, а у CLI Orca нет доступа к настройкам плагинов. Через файл правка в
// Settings действует на следующий запуск сразу — и у оркестраторов, которые работают давно и
// помнят из скилла старую таблицу. Их переубеждать не нужно.
//
// Плагин здесь — только форма. Без него файл правится руками, и launcher работает так же.
import type { OrcaWorkerApi } from 'orca/worker'
import { execFile } from 'node:child_process'
import { mkdirSync, renameSync, writeFileSync } from 'node:fs'
import { homedir } from 'node:os'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'

const ROLES = ['planner', 'implementer', 'researcher', 'reviewer'] as const
const FILE = process.env.METAORC_ROLES || join(homedir(), '.config', 'metaorc', 'roles.json')

type Role = { harness: string; model?: string; effort?: string }

function str(value: unknown): string {
  return typeof value === 'string' ? value.trim() : ''
}

function agent(value: unknown, effortValue?: unknown): Role {
  // Значение списка — `<харнес>:<модель>` (см. gen-manifest.py): одна строка в Settings на роль.
  const [harness, model] = str(value).split(':', 2)
  const effort = str(effortValue)
  const entry: Role = { harness: harness || 'claude' }
  if (model) entry.model = model
  if (effort && effort !== 'default') entry.effort = effort
  return entry
}

async function sync(orca: OrcaWorkerApi): Promise<void> {
  const all = await orca.settings.get()
  const roles: Record<string, unknown> = {}
  roles.orchestrator = agent(all['orchestrator.agent'], all['orchestrator.effort'])
  for (const role of ROLES) roles[role] = agent(all[`${role}.agent`], all[`${role}.effort`])
  // Состав итогового ревью — как reviewPanel плагина PhpStorm: харнес → сколько и на чём.
  // `role` в модели — «как у роли Ревьюер», модель тогда не пишем, launcher возьмёт её из роли.
  const panel: Role[] = []
  for (const harness of ['claude', 'codex', 'b24']) {
    const count = Math.max(0, Math.min(3, Number(all[`review.${harness}.count`]) || 0))
    const model = str(all[`review.${harness}.model`])
    const member = model && model !== 'role' ? agent(model) : { harness }
    for (let i = 0; i < count; i++) panel.push(member)
  }
  roles.reviewPanel = panel
  // Через временный файл: launcher может читать в ту же секунду, полузаписанный JSON он счёл
  // бы сломанной настройкой и отказал бы в запуске.
  mkdirSync(dirname(FILE), { recursive: true })
  const tmp = `${FILE}.${process.pid}.tmp`
  writeFileSync(tmp, JSON.stringify(roles, null, 2) + '\n')
  renameSync(tmp, FILE)

  orca.log('роли записаны: ' + JSON.stringify(roles))
}

// Списки моделей в Settings — `enum` манифеста, другого источника у настройки нет. Новые модели
// Orca сама заносит в свой каталог; gen-manifest.py пересобирает из него манифест (только если
// что-то поменялось), и Orca перечитывает плагин. Раз в час — чтобы не ждать перезапуска Orca.
const PLUGIN_DIR = join(dirname(fileURLToPath(import.meta.url)), '..')
const REFRESH_MS = 60 * 60 * 1000

function refreshModels(orca: OrcaWorkerApi): void {
  execFile('python3', [join(PLUGIN_DIR, 'gen-manifest.py')], { timeout: 30_000 }, (error, stdout, stderr) =>
    orca.log(error ? `список моделей не обновлён: ${stderr || error}` : `список моделей: ${stdout.trim()}`))
}

export default function activate(orca: OrcaWorkerApi): void {
  refreshModels(orca)
  setInterval(() => refreshModels(orca), REFRESH_MS)
  // Пункт статус-бара в манифесте — не для показа: Orca держит воркер живым, только пока у плагина
  // есть такой пункт, а без живого воркера правка в Settings не дошла бы до файла. Разработчику
  // строка внизу не нужна (его решение), поэтому сразу скрываем.
  void orca.host.call('statusBar.update', { id: 'roles', visible: false }).catch(() => {})
  const run = () => sync(orca).catch(error => orca.log(`роли не записаны: ${String(error)}`))
  void run()
  orca.settings.onDidChange(() => void run())
  // Поменять настройку из терминала тем же путём, что и Settings (onDidChange → файл):
  // `orca plugin dev request orca/plugin roles.set --data '{"key":"researcher.agent","value":"claude:sonnet"}'`.
  // Нужен для проверки цепочки без кликов и для скриптов.
  orca.panels.handle('roles.set', async (input: unknown) => {
    const { key, value } = (input ?? {}) as { key?: string; value?: unknown }
    if (!key) throw new Error('нужен key')
    await orca.settings.set(key, value as never)
    return { ok: true, key, value }
  })
}
