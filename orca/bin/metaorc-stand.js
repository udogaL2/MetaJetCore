#!/usr/bin/env node
/*
 * Показать или скрыть стенд пула карточкой слева в Orca — на время задачи, а не всегда.
 *
 *     metaorc-stand show <путь стенда>   # после bx-pool take
 *     metaorc-stand hide <путь стенда>   # перед bx-pool release
 *     metaorc-stand list <путь стенда>   # что сейчас показано явно
 *
 * Почему так. Стенды пула — внешние worktree (git worktree add из bx-pool), у modules они скрыты,
 * и правильно: «показывать все» вываливает barista, /tmp и чужие клоны. По одному стенд показывает
 * кнопка «Show worktree»: она кладёт путь в importedExternalWorktreePaths репозитория, и
 * shouldShowWorktree пускает такой путь раньше общего правила. CLI это поле не выставляет
 * (`repo set` знает только видимость целиком), а RPC repo.update его принимает. Поэтому берём
 * клиент самого CLI Orca и зовём тот же RPC: свой протокол не пишем, токен и сокет — его забота.
 *
 * Хрупкое место — путь к клиенту внутри Orca.app. Сломается при обновлении Orca — команда
 * печатает ошибку и выходит с кодом 1; стенд и агенты работают, просто карточка не появится.
 * Запускать через metaorc-stand (обёртка находит node, встроенный в Orca).
 */
const path = require('path');

const APP = process.env.ORCA_APP || '/Applications/Orca.app';
const CLIENT = path.join(APP, 'Contents/Resources/app.asar.unpacked/out/cli/runtime/client.js');

function out(obj, code) {
  process.stdout.write(JSON.stringify(obj) + '\n');
  process.exit(code);
}

async function main() {
  const [action, standArg] = process.argv.slice(2);
  if (!['show', 'hide', 'list'].includes(action) || !standArg) {
    out({ ok: false, error: 'usage: metaorc-stand show|hide|list <путь стенда>' }, 2);
  }
  const stand = path.resolve(standArg);
  let RuntimeClient;
  try {
    ({ RuntimeClient } = require(CLIENT));
  } catch (e) {
    out({ ok: false, error: 'нет клиента Orca CLI (' + CLIENT + '): ' + e.message }, 1);
  }
  const client = new RuntimeClient();
  // Репозиторий — по стенду: worktree.show знает и скрытые внешние, если селектор path:.
  const wt = await client.call('worktree.show', { worktree: 'path:' + stand });
  const repoId = wt.result.worktree.repoId;
  const shown = await client.call('repo.show', { repo: 'id:' + repoId });
  const current = shown.result.repo.importedExternalWorktreePaths || [];
  if (action === 'list') out({ ok: true, repoId, imported: current }, 0);

  const others = current.filter((p) => path.resolve(p) !== stand);
  const next = action === 'show' ? others.concat([stand]) : others;
  if (next.length === current.length && next.every((p, i) => p === current[i])) {
    out({ ok: true, action, stand, changed: false, imported: current }, 0);
  }
  const res = await client.call('repo.update', {
    repo: 'id:' + repoId,
    updates: { importedExternalWorktreePaths: next },
  });
  out({ ok: true, action, stand, changed: true, imported: res.result.repo.importedExternalWorktreePaths || next }, 0);
}

main().catch((e) => out({ ok: false, error: String((e && e.message) || e) }, 1));
