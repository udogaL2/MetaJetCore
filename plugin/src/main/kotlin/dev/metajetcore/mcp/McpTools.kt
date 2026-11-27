package dev.metajetcore.mcp

import dev.metajetcore.registry.CallerResolver
import dev.metajetcore.registry.SessionRecord
import com.intellij.openapi.project.Project
import dev.metajetcore.agents.AgentInfo
import dev.metajetcore.agents.AgentManager
import dev.metajetcore.agents.BriefResult
import dev.metajetcore.agents.CloseResult
import dev.metajetcore.agents.DeliveryResult
import dev.metajetcore.agents.ResetResult
import dev.metajetcore.harness.Harness
import dev.metajetcore.agents.SpawnResult
import dev.metajetcore.agents.WakeResult
import dev.metajetcore.roles.Role
import dev.metajetcore.roles.RoleInstaller
import dev.metajetcore.settings.MjcSettings
import dev.metajetcore.util.Json

/**
 * Определения и диспетчер MCP-инструментов.
 *
 * Контракт инструментов держим стабильным: он — единственное, что видит оркестратор.
 * Всё, что может меняться между версиями IDE, спрятано за AgentManager и Terminal,
 * так что смена терминального API не должна менять эти сигнатуры.
 */
class McpTools(private val project: Project) {

    private val manager: AgentManager get() = project.getService(AgentManager::class.java)

    /**
     * Кто вызвал инструмент — по соединению запроса (см. [CallerResolver]). Подменяется в
     * тестах: там вызовы идут не по сети.
     */
    internal var resolveCaller: (Caller?) -> SessionRecord? = { caller ->
        caller?.let { CallerResolver.recordFor(it.clientPort, it.serverPort) }
    }

    fun definitions(): List<Json> = listOf(
        tool(
            name = "spawn_agent",
            description =
                "Открыть новую вкладку с полноценной сессией Claude Code в этой IDE. Это НЕ " +
                    "субагент: отдельный процесс, свой контекст, свой адрес для SendMessage. " +
                    "СНАЧАЛА посмотри list_agents: если агент нужной роли уже работает над " +
                    "этим же участком, новый не нужен — отдай задачу ему через SendMessage, " +
                    "у него уже набран контекст. Новый заводи, когда участок другой. " +
                    "Задачу инструмент НЕ передаёт — после успешного спавна отправь её сам " +
                    "через SendMessage на возвращённый адрес. Агент входит в ТВОЮ группу: " +
                    "плагин определяет тебя сам, по соединению.",
            properties = Json.obj(
                "role" to schema(
                    "string",
                    "Роль агента",
                    enumValues = Role.entries.map { it.id },
                ),
                "task" to schema("string", "Брифинг: что сделать, и файловый домен агента"),
                "parent" to schema(
                    "string",
                    "Имя ТВОЕЙ сессии (первая строка вывода ListAgents) — для журнала. " +
                        "Кто ты, плагин определяет сам, по соединению: имя не уникально.",
                ),
                "name" to schema("string", "Переопределить имя сессии; обычно не нужно"),
                "workdir" to schema(
                    "string",
                    "Абсолютный путь каталога, где стартует агент и куда он пишет. По умолчанию — твой " +
                        "рабочий каталог. ОБЯЗАТЕЛЕН, если фича ведётся не там, где запущен ты (клон " +
                        "`bx clone` рядом с основным checkout): агент Codex пишет только в свой каталог, " +
                        "и скиллы, AGENTS.md, CLAUDE.md видит оттуда же.",
                ),
                "model" to schema("string", "Переопределить модель роли"),
                "domain" to schema(
                    "string",
                    "Короткий суффикс имени: участок агента — be, fe, p1, tests, sec. Различает агентов одной роли. " +
                        "reviewer + review — итоговое ревью: откроется весь состав ревьюверов из настроек " +
                        "плагина (например Claude и Codex), ответ назовёт всех и скажет, кто сводит отчёты.",
                ),
                "harness" to schema(
                    "string",
                    "Чем запустить агента; обычно не нужно — харнес роли задан в настройках " +
                        "плагина. Агент Codex или b24 получает задачу сразу при старте, его ответ будит " +
                        "тебя будильником (фоновая команда из ответа плагина) и забирается " +
                        "await_messages, новые задачи — через send_to_agent. Модель роли из настроек " +
                        "относится к харнесу роли; на другом харнесе без model — модель из конфига его CLI.",
                    enumValues = Harness.entries.map { it.key },
                ),
            ),
            required = listOf("role", "task", "parent"),
        ),
        tool(
            name = "send_to_agent",
            description = "Отправить сообщение агенту НЕ-Claude (Codex, b24): новая задача, " +
                "«Продолжай: фаза P+1», правки после гейта. Сообщение встаёт в его очередь " +
                "новым ходом, текст доезжает как есть. Агентам Claude Code пиши SendMessage — " +
                "этот инструмент им не доставляет. Ответ разбудит тебя сам, если взведён " +
                "будильник (фоновая команда — её даёт плагин); забрать — await_messages.",
            properties = Json.obj(
                "name" to schema("string", "Имя агента"),
                "text" to schema("string", "Текст сообщения, целиком"),
            ),
            required = listOf("name", "text"),
        ),
        tool(
            name = "await_messages",
            description = "Дождаться ответов агентов НЕ-Claude (Codex, b24): плагин читает их " +
                "ленты и отдаёт завершённые ходы. С names — ждёт, пока ответит каждый (волна " +
                "tempo), без — первый ответ любого. По таймауту возвращает что есть и кто ещё " +
                "в работе. Долго ждать здесь не нужно: взведи будильник — фоновую команду, " +
                "которую плагин подскажет в ответе, — он разбудит тебя, когда агент ответит; " +
                "тогда забери ответы с timeout_s=0. Ответы агентов Claude Code приходят сами, " +
                "через SendMessage, их здесь не ждут.",
            properties = Json.obj(
                "names" to Json.obj(
                    "type" to Json.of("array"),
                    "items" to Json.obj("type" to Json.of("string")),
                    "description" to Json.of("Имена агентов, чьи ответы ждём; пусто — любой"),
                ),
                "timeout_s" to schema("integer", "Сколько ждать, секунд (по умолчанию 45, максимум 120)"),
            ),
            required = emptyList(),
        ),
        tool(
            name = "list_agents",
            description = "Агенты ТВОЕЙ группы — те, кого ты запустил через spawn_agent, — со " +
                "статусом и точным адресом для SendMessage. Других сессий для тебя нет: " +
                "в ListAgents видны и чужие (личные сессии разработчика, агенты других " +
                "оркестраторов) — им не пиши никогда.",
            properties = Json.obj(),
            required = emptyList(),
        ),
        tool(
            name = "brief_agent",
            description = "АВАРИЙНЫЙ канал: впечатать текст во вкладку агента как ввод " +
                "пользователя. Только ASCII — терминал искажает остальное, и такой вызов " +
                "будет отклонён. Любая содержательная переписка идёт через SendMessage; это нужно " +
                "только когда агент перестал отвечать на сообщения.",
            properties = Json.obj(
                "name" to schema("string", "Имя агента"),
                "text" to schema("string", "Текст, только ASCII"),
            ),
            required = listOf("name", "text"),
        ),
        tool(
            name = "reset_agent",
            description = "Сбросить контекст агента: печатает /clear в его вкладке. " +
                "Применять при переходе между этапами, НЕ внутри этапа: сохранённый контекст " +
                "внутри этапа — главная экономия схемы. Новую задачу после сброса отправь " +
                "сам через SendMessage.",
            properties = Json.obj("name" to schema("string", "Имя агента")),
            required = listOf("name"),
        ),
        tool(
            name = "close_agent",
            description = "Мягко завершить агента (/exit) и закрыть его вкладку.",
            properties = Json.obj("name" to schema("string", "Имя агента")),
            required = listOf("name"),
        ),
        tool(
            name = "focus_agent",
            description = "Показать вкладку агента разработчику.",
            properties = Json.obj("name" to schema("string", "Имя агента")),
            required = listOf("name"),
        ),
        tool(
            name = "read_tab",
            description = "Прочитать, что сейчас на экране вкладки агента. Применять, когда " +
                "агент запустился, но не отвечает: скорее всего он упёрся в интерактивный " +
                "вопрос, и увидеть его можно только так.",
            properties = Json.obj("name" to schema("string", "Имя агента")),
            required = listOf("name"),
        ),
        tool(
            name = "diagnostics",
            description = "Состояние плагина: нашлось ли терминальное API, команда запуска, " +
                "что вычищается из окружения. Для разбора проблем.",
            properties = Json.obj(),
            required = emptyList(),
        ),
    )

    /** Откуда пришёл вызов: порт клиента и порт нашего сервера. */
    data class Caller(val clientPort: Int, val serverPort: Int)

    fun call(params: Json?, caller: Caller? = null): Json {
        val name = params?.get("name")?.asString
            ?: return textResult("ошибка: не указано имя инструмента", isError = true)
        val args = params["arguments"] ?: Json.obj()

        return try {
            if (name == "diagnostics") return diagnostics()
            if (name !in AGENT_TOOLS) return textResult("неизвестный инструмент: $name", isError = true)
            // Сразу, пока соединение открыто: по нему и определяется вызывающий. Без него
            // инструменты не работают вовсе — «по всему проекту» означало бы чужих агентов
            // (docs/PLAN-TEAM.md).
            val me = resolveCaller(caller) ?: return textResult(NO_CALLER, isError = true)
            val result = when (name) {
                "spawn_agent" -> spawnAgent(args, me)
                "send_to_agent" -> sendToAgent(args, me)
                "await_messages" -> awaitMessages(args, me)
                "list_agents" -> listAgents(me)
                "brief_agent" -> briefAgent(args, me)
                "reset_agent" -> resetAgent(args, me)
                "close_agent" -> closeAgent(args, me)
                "focus_agent" -> focusAgent(args, me)
                else -> readTab(args, me)
            }
            withWakeHint(result, me)
        } catch (e: Throwable) {
            // Инструмент, бросивший исключение, для оркестратора выглядит как обрыв связи.
            // Возвращаем текстом, чтобы он мог принять решение сам.
            textResult("инструмент '$name' упал: ${e.message ?: e.javaClass.simpleName}", isError = true)
        }
    }

    // ---------------------------------------------------------------- actions

    private fun spawnAgent(args: Json, callerRecord: SessionRecord): Json {
        val roleId = args["role"]?.asString
            ?: return textResult("ошибка: не указана role", isError = true)
        val role = Role.fromId(roleId)
            ?: return textResult(
                "неизвестная роль '$roleId'; доступны: ${Role.entries.joinToString { it.id }}",
                isError = true,
            )
        val task = args["task"]?.asString.orEmpty()
        val parent = args["parent"]?.asString
        val harnessKey = args["harness"]?.asString?.takeIf { it.isNotBlank() }
        val harness = harnessKey?.let {
            Harness.fromKey(it) ?: return textResult(
                "неизвестный харнес '$it'; доступны: ${Harness.entries.joinToString { h -> h.key }}",
                isError = true,
            )
        }

        val requestedName = args["name"]?.asString
        val requestedModel = args["model"]?.asString
        val domain = args["domain"]?.asString
        val workdirArg = args["workdir"]?.asString?.trim()?.takeIf { it.isNotEmpty() }
        val workdir = workdirArg?.let {
            val path = runCatching { java.nio.file.Paths.get(it) }.getOrNull()
            // Отказ, а не каталог по умолчанию: агент в чужом каталоге и есть исходная поломка.
            if (path == null || !path.isAbsolute || !java.nio.file.Files.isDirectory(path)) {
                return textResult("workdir '$it' — не абсолютный путь существующего каталога", isError = true)
            }
            path.toRealPath()
        }
        val panel = MjcSettings.getInstance().reviewPanelMembers()
        // Итоговое ревью разворачивается в состав из настроек одним вызовом: оркестратору не
        // нужно знать настройки, и второго ревьювера не «забыть». Явный harness или name —
        // просьба об одном конкретном агенте, её уважаем.
        if (role == Role.REVIEWER && harness == null && requestedName.isNullOrBlank() &&
            domain?.trim().equals(REVIEW_DOMAIN, ignoreCase = true) && panel.isNotEmpty()
        ) {
            return spawnReviewPanel(panel, task, parent, requestedModel, callerRecord, workdir)
        }

        return when (
            val result = manager.spawn(
                role = role,
                task = task,
                parentName = parent,
                requestedName = requestedName,
                requestedModel = requestedModel,
                domain = domain,
                requestedHarness = harness,
                caller = callerRecord,
                workdir = workdir,
            )
        ) {
            is SpawnResult.Started -> textResult("Агент запущен.\n" + describeStarted(result))

            is SpawnResult.Manual -> textResult(
                buildString {
                    append("Автоматически открыть вкладку не вышло: ${result.reason}.\n")
                    append("Попроси разработчика выполнить в новой вкладке:\n\n")
                    append(result.command)
                    append("\n\nЗапущенный вручную агент в твою группу не попадёт: плагин его не ")
                    append("запускал. Если разработчик не может открыть вкладку — работай без агента.")
                },
            )

            is SpawnResult.Failed -> textResult("не удалось: ${result.reason}", isError = true)
        }
    }

    private fun describeStarted(result: SpawnResult.Started, skipSiblings: Set<String> = emptySet()): String =
        buildString {
            append(describe(result.agent))
            // Дублирование роли не запрещаем: несколько имплементеров по разным
            // доменам — штатная схема. Но назвать уже живых обязаны: оркестратор
            // сам на них не смотрит (живой прогон: четыре имплементера подряд), а
            // после спавна ещё не поздно отдать задачу тому, кто в теме.
            val siblings = result.siblings.filter { it.name !in skipSiblings }
            if (siblings.isNotEmpty()) {
                append("\n\nВНИМАНИЕ: этой же роли в твоей группе уже работают ")
                append(siblings.joinToString(", ") { it.name })
                append(". Если задача про их участок — отдай её им (SendMessage на их адрес из list_agents), ")
                append("а этого закрой через close_agent: у них набран контекст, ")
                append("новый агент входит в задачу с нуля. Если участок другой — ")
                append("всё верно, продолжай.")
            }
            if (result.taskDelivered) {
                // Codex и b24 получают задачу аргументом при старте (у Codex без первого
                // сообщения сессии нет вовсе). Повторно слать её нельзя — будет два хода.
                append("\n\nЗадача УЖЕ передана агенту при старте — повторно не отправляй. ")
                append("Это агент ${result.agent.harness.displayName}: SendMessage ему не ")
                append("доставляет. Ответ забери через await_messages(names=[\"${result.agent.name}\"]), ")
                append("следующие задачи — через send_to_agent.")
            } else if (result.agent.harness != Harness.CLAUDE) {
                append("\n\nЭто агент ${result.agent.harness.displayName}: SendMessage ему не доставляет. ")
                append("Задачу отправь через send_to_agent(name=\"${result.agent.name}\"), ")
                append("ответ забери через await_messages(names=[\"${result.agent.name}\"]).")
            } else {
                append("\n\nСЛЕДУЮЩИЙ ШАГ, ОБЯЗАТЕЛЬНО: отправь агенту задачу через ")
                append("SendMessage(to=\"${sendTo(result.agent)}\"). ")
                if (result.agent.address != null) {
                    append("Пиши ему только на этот адрес, не по имени: имя не уникально, и ")
                    append("сообщение по нему может уйти чужой сессии. ")
                }
                append("Плагин задачу не передаёт намеренно: терминал искажает не-ASCII ")
                append("(проверено живым прогоном), а сообщения доставляются как есть. ")
                append("Отправь ему это:\n\n")
                append(result.pendingBriefing)
            }
        }

    /**
     * Итоговое ревью составом: по агенту на участника, каждый — со своим файлом отчёта.
     *
     * Отказ одного участника не отменяет остальных: ревью одним харнесом лучше, чем никакого,
     * а оркестратор увидит, кого не хватает. Сводит отчёты первый Claude-участник, а не
     * оркестратор: тому писать файлы нельзя (ARCHITECTURE §5.1), а у ревьювера уже есть
     * контекст ветки.
     */
    private fun spawnReviewPanel(
        members: List<MjcSettings.PanelMember>,
        task: String,
        parent: String?,
        requestedModel: String?,
        callerRecord: SessionRecord,
        workdir: java.nio.file.Path?,
    ): Json {
        val started = mutableListOf<SpawnResult.Started>()
        val sections = mutableListOf<String>()
        for (member in members) {
            val memberTask = if (members.size > 1) task + panelNote(members.size, member.slot) else task
            val title = "${member.harness.displayName} (${member.slot})"
            sections += when (
                val result = manager.spawn(
                    role = Role.REVIEWER,
                    task = memberTask,
                    parentName = parent,
                    requestedName = null,
                    requestedModel = member.model ?: requestedModel,
                    domain = member.slot,
                    requestedHarness = member.harness,
                    caller = callerRecord,
                    workdir = workdir,
                )
            ) {
                is SpawnResult.Started -> {
                    started += result
                    "— $title\n" + describeStarted(result, skipSiblings = started.map { it.agent.name }.toSet())
                }
                is SpawnResult.Manual ->
                    "— $title: открыть вкладку не вышло (${result.reason}). Команда для ручного запуска:\n${result.command}"
                is SpawnResult.Failed -> "— $title: не удалось — ${result.reason}"
            }
        }
        val text = buildString {
            append("Итоговое ревью — состав из настроек плагина: ${members.size}, запущено: ${started.size}.\n\n")
            append(sections.joinToString("\n\n"))
            if (started.size > 1) {
                val merger = started.firstOrNull { it.agent.harness == Harness.CLAUDE } ?: started.first()
                val channel = if (merger.agent.harness == Harness.CLAUDE) "SendMessage" else "send_to_agent"
                val to = if (merger.agent.harness == Harness.CLAUDE) sendTo(merger.agent) else merger.agent.name
                append("\n\nСВЕДЕНИЕ. Каждый пишет свой файл отчёта (суффикс слота к пути из задачи). ")
                append("Когда ответят все, отправь ${merger.agent.name} ($channel на \"$to\") пути отчётов остальных и ")
                append("попроси свести их в итоговый файл по исходному пути из задачи: находки объединить, ")
                append("дубли схлопнуть, расхождения между ревьюверами отметить, STATUS: FAIL, если FAIL хотя ")
                append("бы у одного. Повторное ревью дельты — всем участникам, тем же агентам.")
            }
        }
        return textResult(text, isError = started.isEmpty())
    }

    private fun listAgents(me: SessionRecord): Json {
        val agents = manager.list(me)
        if (agents.isEmpty()) {
            return textResult(
                "В твоей группе агентов нет. Сессии, которые видны в ListAgents, — не твои: " +
                    "им не пиши. Агент нужен — spawn_agent.",
            )
        }
        return textResult(
            "Твоя группа:\n" + agents.joinToString("\n") { describe(it) } +
                "\n\nАгент с ролью — это готовая к работе сессия с набранным контекстом. " +
                "Задачу по участку, который агент уже вёл, отправляй ему: Claude-агенту — " +
                "SendMessage на его адрес, Codex и b24 — send_to_agent. Новый агент на то же " +
                "место входит в задачу с нуля. Никаким другим сессиям не пиши.",
        )
    }

    private fun briefAgent(args: Json, me: SessionRecord): Json {
        val name = args["name"]?.asString ?: return textResult("ошибка: нет name", isError = true)
        val text = args["text"]?.asString ?: return textResult("ошибка: нет text", isError = true)
        return when (val result = manager.brief(me, name, text)) {
            is BriefResult.Sent -> textResult("отправлено в '$name'")

            is BriefResult.NotAscii -> textResult(
                "не отправлено: терминал искажает не-ASCII, а в тексте есть " +
                    "'${result.offending}'. Отправь это через SendMessage — там кодировка " +
                    "не портится. brief_agent годится только для коротких ASCII-команд.",
                isError = true,
            )

            is BriefResult.UnknownTab -> textResult(notInGroup(name), isError = true)
        }
    }

    private fun resetAgent(args: Json, me: SessionRecord): Json {
        val name = args["name"]?.asString ?: return textResult("ошибка: нет name", isError = true)
        return when (val result = manager.reset(me, name)) {
            ResetResult.Done -> textResult(
                "контекст '$name' сброшен; новую задачу отправь через " +
                    if (manager.isExternal(me, name)) "send_to_agent" else "SendMessage на его адрес из list_agents",
            )
            ResetResult.UnknownTab -> textResult(notInGroup(name), isError = true)
            is ResetResult.Unsupported -> textResult(result.reason, isError = true)
        }
    }

    private fun sendToAgent(args: Json, me: SessionRecord): Json {
        val name = args["name"]?.asString ?: return textResult("ошибка: нет name", isError = true)
        val text = args["text"]?.asString ?: return textResult("ошибка: нет text", isError = true)
        return when (val result = manager.deliver(me, name, text)) {
            DeliveryResult.Sent ->
                textResult("отправлено '$name'; ответ забери через await_messages(names=[\"$name\"])")
            is DeliveryResult.Queued -> textResult(
                // Очередь бывает и без идущего хода — короткая пауза после сброса (/clear ответа не
                // даёт). Поэтому не обещаем «ответ на текущий ход»: оркестратор ждал бы лишний.
                "'$name' сейчас не принимает сообщение: оно в очереди плагина (позиция " +
                    "${result.position}) и уйдёт отдельным ходом, как только агент освободится. " +
                    "Ответ на него придёт через await_messages(names=[\"$name\"]) после ответов на " +
                    "то, что ты отправил раньше.",
            )
            is DeliveryResult.UseSendMessage -> textResult(
                "'$name' — сессия Claude Code: пиши ей SendMessage(to=\"${result.address ?: name}\"). " +
                    "Плагин второй канал не заводит — у двух очередей не было бы порядка между собой.",
                isError = true,
            )
            DeliveryResult.UnknownAgent -> textResult(notInGroup(name), isError = true)
            is DeliveryResult.Failed -> textResult("не доставлено: ${result.reason}", isError = true)
            is DeliveryResult.WaitsForTurn -> textResult(
                "'$name' сейчас в ходе" + (result.turnSince?.let { " (с ${dev.metajetcore.agents.clock(it)})" } ?: "") +
                    ": сообщение принято в очередь Codex и станет следующим ходом, когда текущий " +
                    "кончится" + (result.inQueue?.let { "; в очереди сейчас: $it" } ?: "") + ". На " +
                    "экране вкладки до этого его не будет. Ответ придёт через await_messages / будильник " +
                    "после ответа на текущий ход, с подписью «в ответ на». Больше не досылай: копи правки и " +
                    "отправь одним пронумерованным заданием после ответа.",
            )
        }
    }

    private fun awaitMessages(args: Json, me: SessionRecord): Json {
        val names = args["names"]?.asList?.mapNotNull { it.asString }?.takeIf { it.isNotEmpty() }
        val timeout = (args["timeout_s"]?.asLong ?: DEFAULT_AWAIT_S).coerceIn(0, MAX_AWAIT_S)
        val result = manager.awaitMessages(me, names, timeout * 1000)
        return textResult(
            buildString {
                if (result.messages.isEmpty()) append("Новых ответов нет.\n")
                for (message in result.messages) {
                    append("=== от ${message.from} ===\n")
                    // Пустой ход бывает, когда Codex встал на вопросе во вкладке (меню «choose a
                    // rewrite» фильтра 16.11): без подсказки оркестратор ждёт ответа, которого нет.
                    append(
                        message.text.ifBlank {
                            "(ход без текста: агент мог остановиться на вопросе во вкладке — посмотри read_tab)"
                        },
                    )
                    append("\n\n")
                }
                if (result.stillWorking.isNotEmpty()) {
                    append("Ещё в работе: ${result.stillWorking.joinToString()}. Вызови await_messages снова.\n")
                }
                if (result.notInMailbox.isNotEmpty()) {
                    append(
                        "Не ждём: ${result.notInMailbox.joinToString()} — это Claude-агенты (их ответы " +
                            "приходят через SendMessage) или не агенты твоей группы.\n",
                    )
                }
            }.trimEnd(),
        )
    }

    private fun closeAgent(args: Json, me: SessionRecord): Json {
        val name = args["name"]?.asString ?: return textResult("ошибка: нет name", isError = true)
        // До закрытия: потом агента в группе нет. Сообщения из очереди Codex с закрытием
        // пропадают молча — 16.11 так ушли две поправки оркестратора. Говорим, чтобы он
        // переотправил их новому агенту.
        val lost = manager.undelivered(me, name)?.takeIf { it > 0 }
            ?.let { "\nВнимание: $it сообщ. так и не стали ходом (ждали в очереди Codex) — новому агенту их нужно отправить заново." }
            .orEmpty()
        return when (val result = manager.close(me, name)) {
            is CloseResult.Closed -> textResult("'$name' завершён, вкладка закрыта$lost")
            is CloseResult.UnknownTab -> textResult(notInGroup(name), isError = true)
            // Не ошибка: агент завершён, то есть инструмент своё дело сделал. Ошибкой это
            // выглядело бы как «закрыть не удалось», и оркестратор пошёл бы повторять вызов
            // на уже мёртвой сессии.
            is CloseResult.TabLeftOpen -> textResult(result.reason + lost)
        }
    }

    private fun focusAgent(args: Json, me: SessionRecord): Json {
        val name = args["name"]?.asString ?: return textResult("ошибка: нет name", isError = true)
        return if (manager.focus(me, name)) textResult("вкладка '$name' показана")
        else textResult(notInGroup(name), isError = true)
    }

    private fun readTab(args: Json, me: SessionRecord): Json {
        val name = args["name"]?.asString ?: return textResult("ошибка: нет name", isError = true)
        val screen = manager.readScreen(me, name)
        return when {
            screen != null -> textResult("экран вкладки '$name':\n\n$screen")
            manager.list(me).none { it.name == name } -> textResult(notInGroup(name), isError = true)
            else -> textResult("экран вкладки '$name' прочитать не удалось", isError = true)
        }
    }

    /**
     * Чужой и несуществующий агент — один ответ: оркестратору незачем знать, что у соседа
     * есть агент с таким именем, а «закрыть не удалось, попробуй ещё» звало бы повторять.
     */
    private fun notInGroup(name: String): String =
        "в твоей группе нет агента '$name' — плагин работает только с агентами, которых ты " +
            "запустил сам. Твоя группа — list_agents."

    /** Куда писать Claude-агенту: точный адрес, имя — только если адреса нет. */
    private fun sendTo(agent: AgentInfo): String = agent.address ?: agent.name

    private fun diagnostics(): Json {
        val settings = dev.metajetcore.settings.MjcSettings.getInstance()
        return textResult(
            buildString {
                append("проект: ${project.name}\n")
                append("префикс имён: ${manager.prefix()}\n")
                append("команда запуска: ${settings.launchCommand}\n")
                append("команда Codex: ${settings.codexLaunchCommand} ${settings.codexArgs}\n")
                append("команда b24: ${settings.b24LaunchCommand} ${settings.b24Args}\n")
                append("харнесы ролей: ")
                append(Role.entries.filter { it != Role.ORCHESTRATOR }.joinToString { "${it.id}=${settings.harnessFor(it).key}" })
                append('\n')
                append("агенты терминала IDE: ${dev.metajetcore.terminal.Terminal.terminalAgentKeys().ifEmpty { listOf("(API недоступно)") }}\n")
                append("роли в: ${RoleInstaller.agentsDirectory()}\n")
                append("режим прав агентов: ${settings.permissionMode.ifBlank { "(не задан)" }}\n")
                append("вычищаем из окружения: ${manager.inheritedMarkers().ifEmpty { listOf("(нечего)") }}\n")
                append(manager.describeTerminal())
                append("вкладки под управлением: ${manager.knownTabs().size}\n")
                append("\nпример команды для ручного режима:\n")
                append(manager.manualCommand(Role.IMPLEMENTER, "${manager.prefix()}-impl", "opus"))
            },
        )
    }

    // -------------------------------------------------------------- будильник

    /**
     * Кто ждёт будильника и жив ли его процесс. Процесс — тот, что держит соединение (`curl`),
     * вызывающий — `claude` над ним. Подменяется в тестах: там вызовы идут не по сети.
     */
    internal var resolveWaiter: (Caller?) -> Pair<SessionRecord, () -> Boolean>? = { caller ->
        caller?.let { CallerResolver.resolve(it.clientPort, it.serverPort) }?.let { resolved ->
            resolved.record to {
                resolved.pids.any { pid -> ProcessHandle.of(pid).map { it.isAlive }.orElse(false) }
            }
        }
    }

    /**
     * `GET /mjc/wait`: держать соединение, пока агент Codex/b24 группы не ответит или не
     * пропадёт (docs/PLAN-WAKE.md). Возвращает текст, который оркестратор увидит, когда его
     * разбудит завершение фоновой команды. Текст обязан объяснять себя сам: будильник
     * переживает `/clear`, и проснуться может сессия с пустым контекстом (проверено живьём).
     */
    fun wait(caller: Caller?): String = try {
        val (me, alive) = resolveWaiter(caller)
            ?: return "MetaJetCore: будильник не взведён — $NO_CALLER"
        when (val result = manager.wake(me, alive)) {
            is WakeResult.Replies ->
                "MetaJetCore: ответили агенты твоей группы: ${result.from.joinToString()}. " +
                    "Забери ответы: await_messages(timeout_s=0). Если кто-то из Codex/b24 ещё в " +
                    "работе, снова запусти в фоне (Bash, run_in_background=true): ${wakeCommand()}"
            is WakeResult.Gone ->
                "MetaJetCore: из твоей группы пропали ${result.names.joinToString()} — вкладка " +
                    "закрыта или процесс агента завершился. Проверь list_agents; если ждёшь " +
                    "других агентов Codex/b24, снова запусти в фоне: ${wakeCommand()}"
            is WakeResult.Stuck ->
                "MetaJetCore: ${result.names.joinToString()} не работают, а твои сообщения ждут в " +
                    "очереди Codex — ход сам не начнётся. Посмотри вкладку: read_tab(name). Скорее " +
                    "всего, там вопрос или меню; разбери его (brief_agent) или скажи разработчику. " +
                    "Затем снова запусти в фоне: ${wakeCommand()}"
            WakeResult.NoAgents ->
                "MetaJetCore: в твоей группе нет агентов Codex или b24 — будить нечем. " +
                    "Агенты Claude Code пишут тебе сами, через SendMessage."
            WakeResult.Replaced -> "MetaJetCore: этот будильник заменён более новым — ничего делать не нужно."
            WakeResult.ClientGone -> ""
            WakeResult.Stopped ->
                "MetaJetCore: плагин остановлен (IDE закрывается или плагин обновляется). " +
                    "Когда IDE поднимется, вызови list_agents — он скажет, как снова взвести будильник."
        }
    } catch (e: Throwable) {
        "MetaJetCore: будильник упал: ${e.message ?: e.javaClass.simpleName}. Вызови list_agents."
    }

    /**
     * Команда будильника. `curl`, а не свой скрипт: ставить нечего, а правило прав читается из
     * самой команды. Хвост `|| echo` — на обрыв связи: без него оркестратор проснулся бы с
     * голым кодом ошибки curl.
     */
    internal fun wakeCommand(): String {
        val port = runCatching { project.getService(McpServerService::class.java)?.boundPort }.getOrNull() ?: -1
        return "curl -sS http://127.0.0.1:$port$WAKE_PATH || echo 'MetaJetCore: связь с плагином " +
            "оборвалась — IDE закрыта или плагин перезагружен. Когда IDE поднимется, вызови list_agents.'"
    }

    /**
     * Подсказка, если группа ждёт Codex/b24 без будильника. Дописывается к ответу любого
     * инструмента: модель, забывшая взвести будильник или перевзвести его после
     * пробуждения, видит это при первом же обращении к плагину.
     */
    internal fun wakeHint(me: SessionRecord): String? {
        val waiting = manager.unattended(me) ?: return null
        return buildString {
            append("БУДИЛЬНИК НЕ ВЗВЕДЁН. ")
            if (waiting.unread.isNotEmpty()) {
                append("Непрочитанные ответы: ${waiting.unread.joinToString()} — забери await_messages(timeout_s=0). ")
            }
            if (waiting.working.isNotEmpty()) append("В работе: ${waiting.working.joinToString()}. ")
            append("Не жди их циклом await_messages: запусти один раз в фоне (Bash, ")
            append("run_in_background=true): ${wakeCommand()} — команда завершится, когда агент ")
            append("Codex/b24 твоей группы ответит или пропадёт, и Claude Code разбудит тебя. Пока она ")
            append("ждёт, работай дальше. Проснулся — забери ответы await_messages(timeout_s=0) и, если ")
            append("кто-то ещё в работе, запусти её снова.")
        }
    }

    private fun withWakeHint(result: Json, me: SessionRecord): Json {
        val hint = runCatching { wakeHint(me) }.getOrNull() ?: return result
        val obj = result as? Json.Obj ?: return result
        val content = (obj["content"] as? Json.Arr)?.items ?: return result
        val note = Json.obj("type" to Json.of("text"), "text" to Json.of(hint))
        return Json.Obj(obj.fields + ("content" to Json.arr(content + note)))
    }

    // ---------------------------------------------------------------- helpers

    private fun describe(agent: AgentInfo): String = buildString {
        append("- ${agent.name}")
        append("  роль=${agent.role?.id ?: "неизвестна"}")
        if (agent.harness != Harness.CLAUDE) append("  харнес=${agent.harness.key}")
        // Пустая модель у Codex и b24 — флаг -m не передан: модель берёт сам CLI из своего
        // конфига. Говорим это прямо, иначе оркестратор додумывает модель сам.
        if (agent.model.isNotBlank()) append("  модель=${agent.model}")
        else if (agent.harness != Harness.CLAUDE) append("  модель=из конфига ${agent.harness.displayName}")
        agent.status?.let { append("  статус=$it") }
        agent.pid?.let { append("  pid=$it") }
        // Без адреса — не «пиши по имени»: по имени сообщение может уйти чужой сессии. Адреса
        // нет, пока процесс жив, а записи в реестре нет (сессия пересоздаёт её, например по /clear).
        if (agent.harness == Harness.CLAUDE) append("  адрес=${agent.address ?: "(пока нет — повтори list_agents через минуту)"}")
        if (!agent.managed) append("  (вкладка не найдена)")
    }

    private fun tool(
        name: String,
        description: String,
        properties: Json.Obj,
        required: List<String>,
    ): Json = Json.obj(
        "name" to Json.of(name),
        "description" to Json.of(description),
        "inputSchema" to Json.obj(
            "type" to Json.of("object"),
            "properties" to properties,
            "required" to Json.arr(required.map { Json.of(it) }),
        ),
    )

    private fun schema(type: String, description: String, enumValues: List<String>? = null): Json {
        val fields = linkedMapOf<String, Json>(
            "type" to Json.of(type),
            "description" to Json.of(description),
        )
        if (enumValues != null) fields["enum"] = Json.arr(enumValues.map { Json.of(it) })
        return Json.Obj(fields)
    }


    private fun textResult(text: String, isError: Boolean = false): Json = Json.obj(
        "content" to Json.arr(
            listOf(Json.obj("type" to Json.of("text"), "text" to Json.of(text))),
        ),
        "isError" to Json.of(isError),
    )

    internal companion object {
        const val DEFAULT_AWAIT_S = 45L
        const val MAX_AWAIT_S = 120L
        const val REVIEW_DOMAIN = "review"

        /** Путь будильника на сервере плагина (docs/PLAN-WAKE.md). */
        const val WAKE_PATH = "/mjc/wait"

        /** Инструменты, которые работают с агентами и потому — только в группе вызывающего. */
        val AGENT_TOOLS = setOf(
            "spawn_agent", "send_to_agent", "await_messages", "list_agents", "brief_agent",
            "reset_agent", "close_agent", "focus_agent", "read_tab",
        )

        const val NO_CALLER =
            "не удалось определить, какая сессия вызывает инструмент (по соединению с плагином). " +
                "Без этого плагин не работает с агентами: он показывает и трогает только агентов " +
                "группы вызывающего, а угадывать группу нельзя — это были бы чужие агенты. " +
                "Скажи разработчику: подробности в idea.log по строке «вызывающий по порту»."

        /**
         * Приписка к задаче участника состава. Плагин дописывает её сам, потому что промпт
         * tempo называет один путь отчёта, и без приписки ревьюверы писали бы в один файл;
         * Codex и b24 задачу получают при старте, позже её не поправить.
         */
        fun panelNote(size: Int, slot: String): String =
            "\n\n---\nТы — один из $size ревьюверов этой проверки (твой слот: $slot). Если задача " +
                "называет файл отчёта, пиши в файл с тем же путём и суффиксом `-$slot` перед " +
                "расширением (например review.md → review-$slot.md). Файл по исходному пути " +
                "соберёт один из участников по просьбе оркестратора — сам его не пиши, пока не попросят."
    }
}
