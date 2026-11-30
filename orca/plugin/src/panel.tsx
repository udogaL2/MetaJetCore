// Панель «Роли агентов» в правом сайдбаре Orca — то же, что страница плагина в Settings, но
// сгруппировано: оркестратор, роли, состав итогового ревью.
//
// Почему панель, а не только Settings: страницу Settings рисует Orca плоским списком «подпись —
// поле», без групп. Левый сайдбар плагинам закрыт (sidebarCards в манифесте зарезервирован).
// Значения — те же настройки плагина (settings:own): worker слышит правку отсюда так же, как из
// Settings, и пишет ~/.config/metaorc/roles.json.
import {
  atom, Badge, Card, Grid, Row, Select, Stack, Text, read, set, settings,
} from 'orca'
import type { PanelContext } from 'orca'
import { AGENTS } from './catalog'

type Values = Record<string, unknown>

const values = atom<Values>({})
const loaded = atom(false)
const failure = atom('')

const ROLES = [
  { id: 'planner', title: 'Планировщик' },
  { id: 'implementer', title: 'Имплементер' },
  { id: 'researcher', title: 'Ресерчер' },
  { id: 'reviewer', title: 'Ревьюер' },
]
const EFFORTS = [
  { value: 'default', label: 'как у модели' },
  ...['low', 'medium', 'high', 'xhigh', 'max', 'ultra'].map(e => ({ value: e, label: e })),
]
const COUNTS = [
  { value: '0', label: 'нет' },
  { value: '1', label: '1' },
  { value: '2', label: '2' },
  { value: '3', label: '3' },
]
const AS_ROLE = { value: 'role', label: 'как у роли «Ревьюер»' }
const agents = (prefix?: string) =>
  // Без «Claude · » / «Codex · »: в узком сайдбаре префикс съедает имя модели, а Opus и GPT и так различимы.
  AGENTS.filter(a => !prefix || a.value.startsWith(prefix + ':'))
    .map(a => ({ value: a.value, label: a.label.split(' · ').pop() ?? a.label }))

async function reload(): Promise<void> {
  try {
    const got = (await settings.get()) as Values & { settings?: Values }
    // Хост отдаёт то плоский объект, то { settings } (форма вызова settings.get) — берём оба.
    set(values, got && typeof got.settings === 'object' ? got.settings : got)
  } catch (error) {
    set(failure, String(error))
  }
  set(loaded, true)
}

export function setup(ctx: PanelContext): void {
  void reload()
  ctx.subscriptions.push(settings.onDidChange(() => void reload()))
}

function str(key: string, fallback = ''): string {
  const v = read(values)[key]
  return v === undefined || v === null ? fallback : String(v)
}

function save(key: string, value: unknown): void {
  set(values, { ...read(values), [key]: value })
  void settings.set(key, value as never)
}

function AgentRow(props: { label: string; prefix: string }) {
  return (
    <Grid columns={2} gap="sm">
      <Select label={props.label} value={str(props.prefix + '.agent')} options={agents()}
        onChange={v => save(props.prefix + '.agent', v)} />
      <Select label="effort" value={str(props.prefix + '.effort', 'default')} options={EFFORTS}
        onChange={v => save(props.prefix + '.effort', v)} />
    </Grid>
  )
}

function ReviewRow(props: { harness: 'claude' | 'codex' | 'b24'; label: string }) {
  const countKey = `review.${props.harness}.count`
  const modelKey = `review.${props.harness}.model`
  return (
    <Grid columns={2} gap="sm">
      <Select label={props.label} value={str(countKey, '0')} options={COUNTS}
        onChange={v => save(countKey, Number(v))} />
      {props.harness === 'b24'
        ? <Text muted size="xs">модель — слот Qwen Code в Settings → Agents</Text>
        : <Select label="модель" value={str(modelKey, 'role')} options={[AS_ROLE, ...agents(props.harness)]}
            onChange={v => save(modelKey, v)} />}
    </Grid>
  )
}

function panelSummary(): string {
  const parts = (['claude', 'codex', 'b24'] as const)
    .map(h => [h, Number(str(`review.${h}.count`, '0'))] as const)
    .filter(([, n]) => n > 0)
    .map(([h, n]) => (n > 1 ? `${n}×` : '') + ({ claude: 'Claude', codex: 'Codex', b24: 'b24' })[h])
  return parts.length ? parts.join(' + ') : 'один ревьюер роли'
}

export default function Panel() {
  if (!read(loaded)) return <Text muted>Загружаю настройки…</Text>
  if (read(failure)) return <Text tone="danger">Настройки не прочитаны: {read(failure)}</Text>
  return (
    <Stack gap="md">
      <Card title="Оркестратор задачи" description="Его /metaorc из основного checkout запускает на стенде задачи">
        <AgentRow label="агент" prefix="orchestrator" />
      </Card>

      <Card title="Роли" description="Агент и модель каждой роли. Действует со следующего запуска агента — и у уже работающих оркестраторов">
        <Stack gap="sm">
          {ROLES.map(r => <AgentRow label={r.title} prefix={r.id} />)}
        </Stack>
      </Card>

      <Card title="Итоговое ревью" description="Состав финального ревью. Гейты по ходу фичи — один ревьюер роли">
        <Stack gap="sm">
          <Row justify="between">
            <Text size="xs" muted>состав</Text>
            <Badge tone="accent">{panelSummary()}</Badge>
          </Row>
          <ReviewRow harness="claude" label="Claude" />
          <ReviewRow harness="codex" label="Codex" />
          <ReviewRow harness="b24" label="b24" />
        </Stack>
      </Card>

      <Text muted size="xs">Модели — из каталога Orca, обновляются сами. Файл: ~/.config/metaorc/roles.json</Text>
    </Stack>
  )
}
