#!/usr/bin/env python3
"""Установить набор метаоркестратора для Orca: роли, профили Codex, скилл /metaorc, metaorc-launch, metaorc-stand.

    python3 orca/install.py            # установить или обновить
    python3 orca/install.py --dry-run  # показать, что будет сделано

Имена — metaorc-*, а не mjc-* и orchestrate: те пишет плагин MetaJetCore при старте IDE и
перезаписал бы наши файлы, а живые сессии PhpStorm подхватили бы чужую версию. Переименуем,
когда PhpStorm уйдёт.

Роли и профили генерируются (роль = текст роли + общий протокол), скилл и metaorc-launch —
ссылки на репозиторий: правка в репозитории действует сразу, без переустановки.
Чужие файлы (без нашей пометки) не перезаписываются.
"""
import json
import os
import sys

ROOT = os.path.dirname(os.path.realpath(__file__))
HOME = os.path.expanduser("~")
MARK = "metaorc: файл генерируется orca/install.py репозитория MetaJetCore — правьте исходник"
ROLES = ("planner", "implementer", "researcher", "reviewer")
DRY = "--dry-run" in sys.argv


def read(path):
    with open(path, encoding="utf-8") as f:
        return f.read()


def split_frontmatter(text):
    meta, body = {}, text
    if text.startswith("---"):
        _, head, body = text.split("---", 2)
        for line in head.strip().splitlines():
            key, _, value = line.partition(":")
            meta[key.strip()] = value.strip()
    return meta, body.strip()


def write_generated(path, text):
    if os.path.lexists(path) and MARK not in read(path):
        print("ПРОПУСК (чужой файл): " + path)
        return
    print("пишу  " + path)
    if not DRY:
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "w", encoding="utf-8") as f:
            f.write(text)


def link(target, path):
    if os.path.islink(path):
        if os.path.realpath(path) == os.path.realpath(target):
            print("есть  " + path)
            return
        print("обновляю ссылку " + path)
        if not DRY:
            os.unlink(path)
    elif os.path.exists(path):
        print("ПРОПУСК (не ссылка, чужое): " + path)
        return
    else:
        print("ссылка " + path + " -> " + target)
    if not DRY:
        os.makedirs(os.path.dirname(path), exist_ok=True)
        os.symlink(target, path)


# Метки записей Orca: у Codex — `orca-agent-hook-form`, у Qwen — путь к её скрипту.
ORCA_HOOK_MARKS = ("orca-agent-hook-form", "/.orca/agent-hooks/qwen-code-hook")


def is_orca_hook(group):
    text = json.dumps(group)
    return any(m in text for m in ORCA_HOOK_MARKS)


def mirror_qwen_hooks_to_b24():
    """Хуки статуса Orca для слота Qwen — ещё и в конфиг b24.

    b24 в Orca запускается слотом Qwen Code (команда `bgpt`), но читает свой
    ~/.b24-cowork-code/settings.json, а Orca ставит хуки Qwen в ~/.qwen/settings.json. Без хуков
    Orca не видит, что b24 работает или ждёт, и не показывает его в списке агентов слева.
    Копируем только записи Orca (с её меткой), свои хуки b24 не трогаем. Вне Orca они пустые:
    скрипт Orca срабатывает лишь при ORCA_PANE_KEY. Хуков Qwen ещё нет — Orca ставит их при
    запуске; перезапусти Orca и установщик.
    """
    src = os.path.join(HOME, ".qwen", "settings.json")
    dst = os.path.join(HOME, ".b24-cowork-code", "settings.json")
    if not (os.path.isfile(src) and os.path.isfile(dst)):
        return
    orca_hooks = {}
    for event, groups in (json.loads(read(src)).get("hooks") or {}).items():
        ours = [g for g in groups if is_orca_hook(g)]
        if ours:
            orca_hooks[event] = ours
    if not orca_hooks:
        print("хуков Orca для Qwen нет (~/.qwen/settings.json) — перезапусти Orca, затем установщик")
        return
    raw = read(dst)
    settings = json.loads(raw)
    hooks = settings.setdefault("hooks", {})
    for event in list(hooks):
        hooks[event] = [g for g in hooks[event] if not is_orca_hook(g)]
        if not hooks[event]:
            del hooks[event]
    for event, groups in orca_hooks.items():
        hooks.setdefault(event, []).extend(groups)
    text = json.dumps(settings, ensure_ascii=False, indent=2) + "\n"
    if text == raw:
        print("есть  хуки Orca в " + dst)
        return
    print("пишу  хуки Orca (%s) в %s" % (", ".join(sorted(orca_hooks)), dst))
    if not DRY:
        backup = dst + ".before-metaorc"
        if not os.path.exists(backup):
            with open(backup, "w", encoding="utf-8") as f:
                f.write(raw)
        with open(dst, "w", encoding="utf-8") as f:
            f.write(text)


def main():
    protocol = read(os.path.join(ROOT, "roles", "_protocol.md")).strip()
    for role in ROLES:
        meta, body = split_frontmatter(read(os.path.join(ROOT, "roles", role + ".md")))
        prompt = body + "\n\n" + protocol + "\n"
        name = "metaorc-" + role

        claude = "---\nname: %s\ndescription: %s\nmodel: %s\n---\n\n<!-- %s -->\n\n%s" % (
            name, meta["description"], meta.get("model", "inherit"), MARK, prompt)
        write_generated(os.path.join(HOME, ".claude", "agents", name + ".md"), claude)

        # Профиль Codex: `codex -p metaorc-<role>` читает ~/.codex/metaorc-<role>.config.toml.
        # json.dumps даёт корректную базовую строку TOML (\n, \", \uXXXX).
        codex = "# %s\nmodel_auto_compact_token_limit = 300000\ndeveloper_instructions = %s\n" % (
            MARK, json.dumps(prompt, ensure_ascii=False))
        write_generated(os.path.join(HOME, ".codex", name + ".config.toml"), codex)

    # Скилл — как ставит свои Orca: копия в общем ~/.agents/skills, ссылки из каталогов агентов.
    skill = os.path.join(ROOT, "skills", "metaorc")
    shared = os.path.join(HOME, ".agents", "skills", "metaorc")
    link(skill, shared)
    link(shared, os.path.join(HOME, ".claude", "skills", "metaorc"))
    link(shared, os.path.join(HOME, ".codex", "skills", "metaorc"))

    for tool in ("metaorc-launch", "metaorc-stand"):
        link(os.path.join(ROOT, "bin", tool), os.path.join(HOME, ".local", "bin", tool))
    mirror_qwen_hooks_to_b24()
    print("готово" + (" (dry-run)" if DRY else ""))


if __name__ == "__main__":
    main()
