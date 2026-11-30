#!/usr/bin/env python3
"""Собрать orca-plugin.json: списки моделей берутся из каталога моделей Orca.

    python3 orca/plugin/gen-manifest.py     # вручную; обычно зовёт сам плагин (старт и раз в час)

Почему генерация, а не руками: Settings Orca показывают выпадающий список только из `enum`
манифеста, своего источника вариантов у настройки нет. Каталог (agent-model-catalog.db) Orca
сама обновляет из Claude Code и Codex — берём модели оттуда, чтобы не выдумывать id. У самих CLI
команды «список моделей» нет, каталог Orca — единственный готовый источник.
Из Claude — только алиасы (opus, sonnet…): они ведут на последнюю версию, и настройку не надо
трогать при каждом выпуске. Из Codex — текущее поколение (у Codex алиасов нет).
"""
import json
import os
import sqlite3

HERE = os.path.dirname(os.path.realpath(__file__))
CATALOG = os.path.expanduser("~/Library/Application Support/orca/agent-model-catalog.db")
ROLES = [("planner", "Планировщик", "claude:opus"), ("implementer", "Имплементер", "claude:opus"),
         ("researcher", "Ресерчер", "codex:gpt-6.2-sol"), ("reviewer", "Ревьюер", "codex:gpt-6.2-sol")]
CLAUDE_ALIASES = ("opus", "fable", "sonnet", "haiku")
CODEX_LIMIT = 6
EFFORTS = ["default", "low", "medium", "high", "xhigh", "max", "ultra"]


def catalog():
    models = {"claude": [], "codex": []}
    try:
        db = sqlite3.connect("file:%s?mode=ro" % CATALOG, uri=True)
        rows = db.execute("select value from rows order by seq desc").fetchall()
    except sqlite3.Error:
        rows = []
    for (value,) in rows:
        d = json.loads(value)
        agent = d.get("agent")
        if agent in models and not models[agent]:
            models[agent] = [(m["id"], m.get("label") or m["id"]) for m in d["discovered"]["models"]]
    claude = [m for m in models["claude"] if m[0] in CLAUDE_ALIASES] or [(a, a.capitalize()) for a in CLAUDE_ALIASES]
    codex = models["codex"][:CODEX_LIMIT] or [("gpt-6.2-sol", "GPT-6.2-Sol")]
    return [("claude:" + i, "Claude · " + l) for i, l in claude] + [("codex:" + i, "Codex · " + l) for i, l in codex]


def agent_setting(key, title, default, agents, description=None, extra=()):
    values = [v for v, _ in agents]
    entry = {"key": key, "title": title, "type": "string",
             "default": default if default in values else values[0],
             "enum": list(extra and [e[0] for e in extra]) + values,
             "enumLabels": list(extra and [e[1] for e in extra]) + [l for _, l in agents]}
    if description:
        entry["description"] = description
    return entry


def effort_setting(key, title):
    return {"key": key, "title": title, "type": "string", "default": "default", "enum": EFFORTS,
            "enumLabels": ["как у модели"] + EFFORTS[1:], "description": "ultra — только у Codex"}


def write_if_changed(path, text):
    if os.path.exists(path) and open(path, encoding="utf-8").read() == text:
        return False
    with open(path + ".tmp", "w", encoding="utf-8") as f:
        f.write(text)
    os.replace(path + ".tmp", path)
    return True


def main():
    agents = catalog()
    claude = [a for a in agents if a[0].startswith("claude:")]
    codex = [a for a in agents if a[0].startswith("codex:")]
    # Порядок = порядок на странице Settings: групп Orca не рисует, поэтому группа — в начале
    # подписи, а строки одной группы идут подряд.
    settings = [agent_setting("orchestrator.agent", "Оркестратор задачи", "claude:opus", agents,
                              "Сессия, которую /metaorc из основного checkout запускает на стенде задачи"),
                effort_setting("orchestrator.effort", "Оркестратор задачи — effort")]
    for role, title, default in ROLES:
        settings.append(agent_setting(role + ".agent", "Роль · " + title, default, agents))
        settings.append(effort_setting(role + ".effort", "Роль · " + title + " — effort"))
    as_role = [("role", "как у роли «Ревьюер»")]
    counts = {"key": None, "type": "integer", "enum": [0, 1, 2, 3], "enumLabels": ["нет", "1", "2", "3"]}
    for harness, label, default_count, models, default_model in (
            ("claude", "Claude", 0, claude, "claude:opus"),
            ("codex", "Codex", 1, codex, "codex:gpt-6.2-sol")):
        settings.append({**counts, "key": "review.%s.count" % harness, "default": default_count,
                         "title": "Итоговое ревью · %s — сколько" % label,
                         **({"description": "Все нули — один ревьюер по настройке роли. Только итоговое "
                                            "ревью: гейты по ходу фичи — один ревьюер."} if harness == "claude" else {})})
        settings.append(agent_setting("review.%s.model" % harness, "Итоговое ревью · %s — модель" % label,
                                      default_model, models, extra=as_role))
    settings.append({**counts, "key": "review.b24.count", "default": 1, "title": "Итоговое ревью · b24 — сколько",
                     "description": "Модель b24 задаёт слот Qwen Code в Settings → Agents"})
    manifest = {
        "manifestVersion": 2,
        "id": "metaorc-roles",
        "name": "metaorc: роли агентов",
        "version": "0.3.0",
        "description": "Оркестратор задачи, роли агентов и состав итогового ревью metaorc — как в "
                       "настройках плагина PhpStorm. Действует со следующего запуска агента, в том "
                       "числе у уже работающих оркестраторов.",
        "engines": {"orca": ">=1.4.248"},
        "execution": "trusted-worker",
        "pluginApi": 1,
        "main": "src/worker.ts",
        "contributes": {
            "panels": [{"id": "roles", "title": "Роли агентов", "icon": "bot", "entry": "src/panel.tsx",
                        "ui": "components"}],
            "settings": settings,
            # Служебный и скрытый: только пока он есть, Orca держит воркер живым (см. worker.ts).
            "statusBarItems": [{"id": "roles", "text": "служебный, скрыт",
                                "tooltip": "Держит плагин запущенным, чтобы настройки ролей сразу попадали в файл"}],
        },
        "capabilities": [{"kind": "settings:own"}],
    }
    # Тот же список — панели (src/panel.tsx): ей sqlite не прочитать, а расходиться с Settings нельзя.
    catalog_ts = ("// Генерирует gen-manifest.py из каталога моделей Orca — не править руками.\n"
                  "export const AGENTS = %s as const\n" % json.dumps(
                      [{"value": v, "label": l} for v, l in agents], ensure_ascii=False, indent=2))
    write_if_changed(os.path.join(HERE, "src", "catalog.ts"), catalog_ts)
    path = os.path.join(HERE, "orca-plugin.json")
    text = json.dumps(manifest, ensure_ascii=False, indent=2) + "\n"
    # Только при изменении: запись манифеста перезагружает плагин, а плагин при старте зовёт нас —
    # без этой проверки они гоняли бы друг друга по кругу.
    if os.path.exists(path) and open(path, encoding="utf-8").read() == text:
        print("без изменений")
        return
    with open(path + ".tmp", "w", encoding="utf-8") as f:
        f.write(text)
    os.replace(path + ".tmp", path)
    print("агентов в списке: %d, настроек: %d" % (len(agents), len(settings)))


if __name__ == "__main__":
    main()
