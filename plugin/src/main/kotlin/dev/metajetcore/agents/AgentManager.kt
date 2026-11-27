package dev.metajetcore.agents

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import dev.metajetcore.harness.B24
import dev.metajetcore.harness.Codex
import dev.metajetcore.harness.Harness
import dev.metajetcore.registry.SessionRecord
import dev.metajetcore.registry.SessionRegistry
import dev.metajetcore.roles.Role
import dev.metajetcore.roles.RoleInstaller
import dev.metajetcore.settings.MjcSettings
import dev.metajetcore.shell.ShellDialect
import dev.metajetcore.terminal.TabHandle
import dev.metajetcore.terminal.TabPlacement
import dev.metajetcore.terminal.SessionTab
import dev.metajetcore.terminal.TabResolver
import dev.metajetcore.terminal.Terminal
import dev.metajetcore.util.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** Что плагин знает про запущенного агента. */
data class AgentInfo(
    val name: String,
    /** null — сессию плагин не заводил и роль из реестра не выводится. */
    val role: Role?,
    val model: String,
    val sessionId: String?,
    val pid: Int?,
    val status: String?,
    val managed: Boolean,
    val harness: Harness = Harness.CLAUDE,
    /**
     * Точный адрес Claude-агента для `SendMessage` (`uds:<сокет>`). Имя для этого не годится:
     * оно не уникально, и сообщение по нему может уйти чужой сессии (docs/PLAN-TEAM.md).
     */
    val address: String? = null,
)

/** Ответ агента не-Claude, собранный плагином (для Claude-агентов канал — SendMessage). */
data class AgentMessage(val from: String, val text: String)

/** Результат ожидания ответов: что пришло и кого ещё ждём. */
data class AwaitResult(
    val messages: List<AgentMessage>,
    val stillWorking: List<String>,
    /** Имена, ответы которых через ящик не приходят: Claude-агенты или неизвестные. */
    val notInMailbox: List<String>,
)

/**
 * Чем кончилось ожидание будильника (docs/PLAN-WAKE.md). Ответы будильник не забирает — только
 * называет, от кого они: их отдаёт `await_messages`, и потерять ответ в оборванном соединении
 * нельзя.
 */
sealed interface WakeResult {
    /** В ящике группы есть ответы этих агентов. */
    data class Replies(val from: List<String>) : WakeResult

    /** Агенты пропали из группы: закрыты или их процесс завершился. */
    data class Gone(val names: List<String>) : WakeResult

    /**
     * Агенты не работают, а их сообщения ждут в очереди харнеса: без человека или оркестратора
     * ход не начнётся. Будить, а не ждать: 16.11 такое полчаса выглядело как «ещё в работе».
     */
    data class Stuck(val names: List<String>) : WakeResult

    /** В группе нет агентов Codex и b24 — ждать нечего. */
    data object NoAgents : WakeResult

    /** Та же группа взвела будильник ещё раз; этот больше не нужен. */
    data object Replaced : WakeResult

    /** Процесс, который ждал, умер, — отвечать некому. */
    data object ClientGone : WakeResult

    /** Плагин останавливается. */
    data object Stopped : WakeResult
}

private val CLOCK = java.time.format.DateTimeFormatter.ofPattern("HH:mm")

/** Время по часам разработчика: оркестратор сверяет его с тем, что видит человек. */
internal fun clock(millis: Long): String =
    CLOCK.format(java.time.Instant.ofEpochMilli(millis).atZone(java.time.ZoneId.systemDefault()))

internal fun ago(millis: Long): String {
    val s = ((System.currentTimeMillis() - millis) / 1000).coerceAtLeast(0)
    return if (s < 60) "$s с назад" else "${s / 60} мин назад"
}

/** Результат отправки задачи агенту через плагин. */
sealed interface DeliveryResult {
    data object Sent : DeliveryResult

    /**
     * Агент занят ходом (или стоит пауза после сброса), сообщение ждёт в очереди плагина и
     * уйдёт, когда агент освободится. Так у b24: сообщение посреди хода он вливает в текущий ход (docs/PLAN-B24.md §2.6).
     */
    data class Queued(val position: Int) : DeliveryResult

    /**
     * Агент — сессия Claude Code: ей пишут SendMessage, плагин второй канал не заводит.
     * [address] — точный адрес для `SendMessage`, имя для этого не годится.
     */
    data class UseSendMessage(val address: String?) : DeliveryResult

    data object UnknownAgent : DeliveryResult

    data class Failed(val reason: String) : DeliveryResult

    /**
     * Codex принял сообщение в свою очередь, но идёт ход: ходом оно станет после его конца.
     * Отдельно от [Sent]: 16.11 оркестратор принял «отправлено» за начатую работу, не увидел её
     * на экране и решил, что сообщение пропало. [turnSince] — начало идущего хода, [inQueue] —
     * сколько сообщений ждут, включая это (null — узнать нечем).
     */
    data class WaitsForTurn(val turnSince: Long?, val inQueue: Int?) : DeliveryResult
}

sealed interface ResetResult {
    data object Done : ResetResult
    data object UnknownTab : ResetResult
    data class Unsupported(val reason: String) : ResetResult
}

/** Результат печати текста во вкладку. */
sealed interface BriefResult {
    data object Sent : BriefResult

    /** Вкладки с таким именем плагин не знает и сопоставить её не смог. */
    data object UnknownTab : BriefResult

    /** В тексте есть символы, которые терминал исказит. Отправлять такое нельзя. */
    data class NotAscii(val offending: String) : BriefResult
}

/**
 * Результат закрытия агента.
 *
 * Boolean тут не хватало: «вкладку не закрыли» и «вкладки не знаем» — разные новости для
 * оркестратора, и в первом случае агент всё-таки завершён.
 */
sealed interface CloseResult {
    /** Сессия завершена, вкладка закрыта. */
    data object Closed : CloseResult

    /** Вкладки с таким именем плагин не знает. */
    data object UnknownTab : CloseResult

    /**
     * Сессия завершена, но во вкладке остался живой процесс, поэтому вкладку не закрывали:
     * платформа спросила бы подтверждение модальным диалогом.
     */
    data class TabLeftOpen(val reason: String) : CloseResult
}

/** Результат спавна: либо агент поднят, либо команда, которую надо выполнить руками. */
sealed interface SpawnResult {
    /**
     * @param pendingBriefing текст, который оркестратор обязан отправить агенту через
     *   SendMessage. Плагин его не печатает: см. комментарий в [AgentManager.spawn].
     * @param siblings агенты той же роли, которые уже работали в проекте на момент вызова.
     *   Непустой список — не ошибка: несколько имплементеров по непересекающимся доменам
     *   это штатная схема. Но оркестратор обязан увидеть, что он только что продублировал
     *   роль, — сам он этого не проверяет (см. комментарий в [AgentManager.spawn]).
     */
    data class Started(
        val agent: AgentInfo,
        val pendingBriefing: String,
        val siblings: List<AgentInfo> = emptyList(),
        /**
         * Задача уже у агента: Codex и b24 получают её аргументом при старте. Codex — потому
         * что без первого сообщения его сессия не создаётся вовсе (docs/PLAN-0.4.md §4.6),
         * b24 — потому что так задача не ждёт отдельного канала (docs/PLAN-B24.md §2.4).
         */
        val taskDelivered: Boolean = false,
    ) : SpawnResult

    /** Терминал недоступен или сессия не поднялась. Оркестратор попросит разработчика. */
    data class Manual(val command: String, val reason: String) : SpawnResult

    data class Failed(val reason: String) : SpawnResult
}

/**
 * Где родитель на экране: вкладка терминала или файл вкладки AIR (Agent Threads). Оба null —
 * не нашли, агент откроется в текущем окне редактора.
 */
internal data class ParentPlace(val handle: TabHandle?, val file: VirtualFile?)

/**
 * Агент без SendMessage (Codex, b24). Всё, что про него известно, — у плагина: адрес, лента
 * ответов, доставка. Отдельный тип, а не ветки `if codex` по всему менеджеру: каждая операция
 * (список, закрытие, сброс, ожидание) иначе обрастала бы случаем на каждый харнес.
 */
private interface ExternalAgent {
    val harness: Harness
    val sessionId: String

    /** Ход идёт или сообщения ждут отправки — ответ ещё будет. */
    val busy: Boolean

    /** Статус для list_agents. */
    fun status(): String

    /** Ответы завершённых ходов с прошлого вызова. */
    fun readCompletedTurns(): List<String>
    fun deliver(text: String): DeliveryResult
    fun reset(): ResetResult

    /** Агент забыт: убрать то, что плагин заводил под него. */
    fun dispose() {}

    /**
     * Ход не идёт, а сообщения ждут в очереди харнеса — сами они ходом не станут, кто-то
     * должен посмотреть вкладку (меню, вопрос). Будит будильник.
     */
    fun stuck(): Boolean = false

    /** Сообщения, так и не ставшие ходом; null — узнать нечем. */
    fun undelivered(): Int? = null
}

@Service(Service.Level.PROJECT)
class AgentManager(private val project: Project) : Disposable {

    private val log = Logger.getInstance(AgentManager::class.java)
    private val tabs = ConcurrentHashMap<String, TabHandle>()
    private val spawned = ConcurrentHashMap<String, AgentInfo>()

    /**
     * Агенты не-Claude: их нет в реестре Claude Code, поэтому всё, что про них известно, —
     * только здесь. Адрес — UUID сессии, ответы — из ленты агента.
     */
    private val externalAgents = ConcurrentHashMap<String, ExternalAgent>()

    /** Собранные, но ещё не отданные оркестратору ответы агентов не-Claude. */
    private val pending = ConcurrentHashMap<String, MutableList<String>>()
    private val repliesLock = Any()

    /**
     * Кто какого агента запустил. Всё, что плагин делает с агентами, ограничено группой
     * вызывающего оркестратора (docs/PLAN-TEAM.md); граница хранится на диске, чтобы
     * пережить перезагрузку плагина, при которой агенты в терминалах остаются живы.
     */
    internal val team: TeamStore
        get() = teamStore ?: synchronized(this) {
            teamStore ?: TeamStore(reportsDirectory().parent.resolve(TEAM_FILE)).also { teamStore = it }
        }

    @Volatile
    private var teamStore: TeamStore? = null

    @Volatile
    private var restored = false

    /**
     * Тестам — свой файл групп. Сервис проекта в лёгкой фикстуре один на все тесты, а файл по
     * умолчанию лежит в настоящем `~/.claude`: без подмены тесты делили бы группы между собой
     * и с живыми агентами разработчика.
     */
    internal fun useTeamFile(file: Path) {
        teamStore = TeamStore(file)
        restored = false
        tabs.clear()
        spawned.clear()
        externalAgents.values.forEach { it.dispose() }
        externalAgents.clear()
        pending.clear()
    }

    /**
     * Свою сессию Codex опознаём как «новая лента в этом каталоге после момента старта».
     * Два одновременных старта так не развести, поэтому спавны Codex идут по одному.
     */
    private val codexSpawnLock = Any()

    private inner class CodexAgent(val session: Codex.Session) : ExternalAgent {
        val reader = Codex.RolloutReader(session.rollout)
        override val harness get() = Harness.CODEX
        override val sessionId get() = session.id
        override val busy get() = reader.busy

        /**
         * Не просто busy/idle: экран вкладки Codex бывает несвежим (16.11 ход, начатый
         * `codex queue`, на нём не показывался), и оркестратору нужно видеть по ленте, что ход
         * идёт и агент жив, а по очереди — что его сообщения ждут.
         */
        override fun status(): String = buildString {
            val queued = undelivered() ?: 0
            if (reader.busy) {
                append("busy")
                reader.turnStartedAt?.let { append(", ход с ${clock(it)}") }
                reader.lastEventAt?.let { append(", последнее событие ленты ${clock(it)} (${ago(it)})") }
            } else if (stuck()) {
                append("застрял: хода нет, а $queued сообщ. ждут в очереди Codex — посмотри read_tab")
                return@buildString
            } else {
                append("idle")
            }
            if (queued > 0) append(", ждут в очереди Codex (станут ходом после текущего): $queued")
        }

        override fun readCompletedTurns() = reader.readCompletedTurns()

        // Занятость — до отправки: менеджер только что дочитал ленту (collectReplies), а
        // после отправки свободный тред мог уже взять сообщение в ход, и «занят» соврал бы.
        override fun deliver(text: String): DeliveryResult {
            val busyBefore = reader.busy
            val result = deliverToCodex(session.id, text)
            if (result != DeliveryResult.Sent || !busyBefore) return result
            return DeliveryResult.WaitsForTurn(reader.turnStartedAt, undelivered())
        }

        override fun undelivered(): Int? = Codex.queuedMessages(session.id)

        /** Пауза — чтобы не звать застрявшим тред, который как раз берёт сообщение в ход. */
        override fun stuck(): Boolean {
            if (reader.busy) return false
            val quietFor = System.currentTimeMillis() - (reader.lastEventAt ?: return false)
            return quietFor > STUCK_AFTER_MS && (undelivered() ?: 0) > 0
        }

        // `/new` в Codex заводит новый тред с новым UUID, а его лента появится только со
        // следующим сообщением — плагин потерял бы адрес агента (docs/PLAN-0.4.md §4.6).
        override fun reset() = ResetResult.Unsupported(
            "сброс контекста Codex-агента не поддерживается: закрой его (close_agent) и " +
                "заведи нового (spawn_agent)",
        )
    }

    /**
     * b24-агент. Канал — два файла рядом с его TUI (см. [B24]): команды пишем в input, ответы
     * читаем из ленты событий.
     *
     * Своя очередь исходящих — потому что b24 сообщение посреди хода не ставит в очередь, а
     * вливает в текущий ход (проверено, вопреки его документации): один ответ закрыл бы два
     * ожидания оркестратора. Поэтому пишем в input только в простое, остальное ждёт здесь.
     */
    private inner class B24Agent(
        override val sessionId: String,
        val channel: B24.Channel,
        hasTask: Boolean,
    ) : ExternalAgent {
        val reader = B24.EventsReader(channel.events, startsBusy = hasTask)
        private val outbox = ArrayDeque<String>()

        /** После `/clear` событий нет, поэтому следующую команду придерживаем на время опроса CLI. */
        private var holdUntil = 0L

        override val harness get() = Harness.B24
        override val busy get() = reader.busy || synchronized(outbox) { outbox.isNotEmpty() }

        fun hasOutgoing(): Boolean = synchronized(outbox) { outbox.isNotEmpty() }

        override fun status(): String {
            val asks = reader.pendingPermissions()
            return when {
                asks.isNotEmpty() -> "ждёт разрешения в своей вкладке: " + asks.joinToString()
                busy -> "busy"
                else -> "idle"
            }
        }

        override fun readCompletedTurns(): List<String> {
            val replies = reader.readCompletedTurns()
            flush()
            return replies
        }

        override fun deliver(text: String): DeliveryResult {
            synchronized(outbox) { outbox.addLast(text) }
            flush()
            val left = synchronized(outbox) { outbox.size }
            return if (left == 0) DeliveryResult.Sent else DeliveryResult.Queued(left)
        }

        /** `/clear` через тот же канал: проверено, контекст сбрасывается. Занят — встанет в очередь. */
        override fun reset(): ResetResult = when (val result = deliver(B24_CLEAR)) {
            is DeliveryResult.Failed -> ResetResult.Unsupported("не доставлено: ${result.reason}")
            else -> ResetResult.Done
        }

        fun flush() = synchronized(outbox) {
            while (outbox.isNotEmpty() && !reader.busy && System.currentTimeMillis() >= holdUntil) {
                val next = outbox.first()
                try {
                    channel.submit(next)
                } catch (e: Exception) {
                    log.warn("MetaJetCore: не удалось записать в канал b24 ${channel.input}", e)
                    return@synchronized
                }
                outbox.removeFirst()
                if (next == B24_CLEAR) holdUntil = System.currentTimeMillis() + B24_CLEAR_HOLD_MS
                else reader.markSubmitted()
            }
        }

        override fun dispose() = channel.delete()
    }

    /**
     * Фоновый дочитыватель лент: очередь b24 сбрасывается при чтении, а оркестратор может
     * долго не звать ни await_messages, ни list_agents — например ждёт Claude-агентов.
     * Работает только пока есть что отправлять.
     */
    @Volatile
    private var outboxPump: ScheduledFuture<*>? = null

    @Synchronized
    private fun ensureOutboxPump() {
        if (outboxPump != null) return
        outboxPump = com.intellij.util.concurrency.AppExecutorUtil.getAppScheduledExecutorService()
            .scheduleWithFixedDelay({
                try {
                    if (externalAgents.values.any { it is B24Agent && it.hasOutgoing() }) collectReplies()
                } catch (e: Throwable) {
                    log.warn("MetaJetCore: фоновое чтение лент упало", e)
                }
            }, OUTBOX_PUMP_MS, OUTBOX_PUMP_MS, TimeUnit.MILLISECONDS)
    }

    override fun dispose() {
        outboxPump?.cancel(false)
    }

    private val settings get() = MjcSettings.getInstance()

    /**
     * Сколько ждать смерти процесса вкладки перед её закрытием.
     *
     * `var` ради теста негативного пути: там процесс не умирает никогда, и с продовым
     * значением тест просто стоял бы полный таймаут.
     */
    internal var tabDeadTimeoutMs: Long = EXIT_TIMEOUT_MS

    /**
     * Каталог, в котором стартует агент.
     *
     * Каталог проекта IDE — не обязательно место работы. `bx clone` даёт рядом с основным
     * checkout клон со своим порталом, и оркестратор, запущенный в checkout, ведёт фичу в
     * клоне. Агент, запущенный в checkout, там и пишет: Codex с workspace-write в клон
     * писать не может вовсе, а скиллы и AGENTS.md видит не те (16.11, modu-impl-fe).
     * Угадать клон плагин не может — у оркестратора cwd тот же checkout, — поэтому
     * каталог передаёт оркестратор (`workdir`), а без него берётся каталог вызывающего.
     */
    internal fun workDirFor(requested: Path?, caller: SessionRecord?): Path =
        requested
            ?: caller?.cwd?.takeIf { it.isNotBlank() }?.let { Paths.get(it) }?.takeIf { Files.isDirectory(it) }
            ?: projectDirectory()

    fun projectDirectory(): Path =
        project.basePath?.let { Paths.get(it) } ?: Paths.get(System.getProperty("user.dir"))

    /**
     * Куда агенты кладут развёрнутые отчёты: `~/.claude/metajetcore/<проект>/reports`.
     *
     * Вне репозитория намеренно: иначе каждый новый проект требовал бы строки в .gitignore,
     * а следы работы агентов засоряли бы историю.
     */
    fun reportsDirectory(): Path {
        val home = System.getenv("CLAUDE_CONFIG_DIR")?.takeIf { it.isNotBlank() }
            ?.let { Paths.get(it) }
            ?: Paths.get(System.getProperty("user.home"), ".claude")
        val dir = home.resolve("metajetcore").resolve(sanitize(project.name)).resolve("reports")
        runCatching { Files.createDirectories(dir) }
            .onFailure { log.warn("MetaJetCore: не удалось создать $dir", it) }
        return dir
    }

    private fun sanitize(name: String): String =
        name.map { if (it.isLetterOrDigit() || it == '-' || it == '_') it else '-' }
            .joinToString("")
            .trim('-')
            .ifBlank { "project" }

    fun prefix(): String =
        settings.namePrefix.ifBlank { MjcSettings.derivePrefix(project.name) }

    // ------------------------------------------------------------------ spawn

    /**
     * Запустить агента в группе [caller].
     *
     * Вызывающий обязателен: агент без группы был бы ничьим — им не мог бы управлять ни один
     * оркестратор, а связь «наугад» по имени из `parent` и привела к тому, что задания
     * уходили чужим сессиям (docs/PLAN-TEAM.md). [parentName] теперь только для журнала.
     */
    fun spawn(
        role: Role,
        task: String,
        parentName: String?,
        requestedName: String?,
        requestedModel: String?,
        domain: String?,
        requestedHarness: Harness? = null,
        caller: SessionRecord,
        workdir: Path? = null,
    ): SpawnResult {
        val harness = requestedHarness ?: settings.harnessFor(role)
        val workDir = workDirFor(workdir, caller)
        if (role == Role.ORCHESTRATOR && harness != Harness.CLAUDE) {
            return SpawnResult.Failed("оркестратор работает только в Claude Code")
        }
        val owner = team.ownerKey(caller)
        // Вызывающая сессия, определённая по соединению, главнее имени из аргумента: имя модель
        // помнит старым после /rename, а процесс не врёт (docs/PLAN-CALLER.md). Имя наружу —
        // текущее, из реестра.
        val requestedParent = parentName?.takeIf { it.isNotBlank() }?.let { canonicalName(it) }
        if (requestedParent != null && caller.name != requestedParent) {
            log.info("MetaJetCore: parent='$requestedParent', но вызвала сессия '${caller.name}' (${caller.sessionId}) — берём её")
        }
        val parent = Parent(
            name = caller.name?.takeIf { it.isNotBlank() } ?: requestedParent,
            sessionId = caller.sessionId,
            address = caller.address,
        )

        // Кто этой роли уже работает в группе — снимаем ДО открытия вкладки, иначе в списке
        // окажется и сам новичок. Спавн этим не отменяется: несколько имплементеров по
        // непересекающимся доменам — штатная схема. Но в ответе список будет: живой прогон
        // дал четырёх имплементеров подряд, то есть сам оркестратор на живых не смотрит.
        val siblings = reusable(role, caller)

        val parentTab = resolveParent(caller)
        // Оркестратор может жить не в терминале, а во вкладке AIR (Agent Threads) — тогда рядом
        // с ним открываем по её файлу.
        val parentFile = if (parentTab?.handle == null) runOnEdt { Terminal.airThreadFile(project, caller.sessionId) } else null
        if (parentTab?.handle == null && parentFile == null) {
            // Не отказ: агент нужнее, чем его место на экране. Но в логе это должно быть
            // видно — иначе «вкладка снова упала вниз» разбирается вслепую.
            val air = runOnEdt { Terminal.airThreadFiles(project).map { "${it.presentableName}=${Terminal.airIds(it)}" } }
            log.info(
                "MetaJetCore: вкладка родителя '${parent.name}' (session ${caller.sessionId}, pid ${caller.pid}) " +
                    "не найдена ни среди терминалов, ни среди AIR $air — агент откроется в текущем окне",
            )
        }
        val place = ParentPlace(parentTab?.handle, parentFile)

        val name = requestedName?.takeIf { it.isNotBlank() } ?: generateName(role, domain)
        if (SessionRegistry.isNameTaken(name) || externalAgents.containsKey(name) || team.all().any { it.name == name }) {
            return SpawnResult.Failed(
                "имя '$name' уже занято живой сессией; передай другое или закрой ту сессию",
            )
        }

        val model = modelFor(role, harness, requestedModel)
        when (harness) {
            Harness.CODEX -> return spawnCodex(role, task, name, model, parent, owner, place, siblings, workDir)
            Harness.B24 -> return spawnB24(role, task, name, model, parent, owner, place, siblings, workDir)
            Harness.CLAUDE -> Unit
        }
        val manualCommand = manualCommand(role, name, model, parent)

        if (!runOnEdt { Terminal.isAvailable(project) }) {
            return SpawnResult.Manual(manualCommand, "терминальное API IDE недоступно")
        }

        // Агент — сам процесс вкладки, а не строка, напечатанная в шелл (см. Terminal.openTab).
        // Поэтому ни ожидания приглашения шелла, ни печати: argv уходит в API создания
        // процесса, вкладка закроется сама, когда агент завершится.
        val argv = runOnEdt { launchArgv(role) }
        val handle = runOnEdt {
            Terminal.openTab(
                project = project,
                name = name,
                workingDirectory = workDir,
                env = agentEnv(role, name, model, parent),
                command = argv,
            )?.also { child ->
                Terminal.setAgentIcon(child, CLAUDE_AGENT_KEY)
                TabPlacement.placeNear(project, place.handle, child, place.file)
            }
        } ?: return SpawnResult.Manual(manualCommand, "не удалось открыть вкладку терминала")

        tabs[name] = handle

        val record = when (val ready = awaitSession(handle)) {
            is Readiness.Ready -> ready.record
            Readiness.Exited -> {
                tabs.remove(name)
                return SpawnResult.Manual(
                    manualCommand,
                    "процесс агента завершился до регистрации сессии; проверь команду запуска " +
                        "в настройках плагина (запускалось: ${argv.joinToString(" ")})",
                )
            }
            Readiness.Timeout -> return SpawnResult.Manual(
                manualCommand,
                "сессия не появилась в реестре за ${settings.readyTimeoutSeconds} c; " +
                    "посмотри экран вкладки (read_tab) и команду запуска в настройках плагина",
            )
        }

        // Имя могло измениться: при коллизии Claude Code переименовывает сессию в вариант.
        val actualName = record.name ?: name
        if (actualName != name) {
            tabs.remove(name)
            tabs[actualName] = handle
        }

        // Задачу в терминал НЕ печатаем, хотя технически теперь можем.
        //
        // Содержательный канал в этой схеме ровно один — межсессионные сообщения: они
        // адресные, UTF-8-безопасные, доставляются в очередь агента и не зависят от того,
        // что сейчас на экране вкладки. Печать в TUI осталась только для управляющих команд
        // (/exit, /clear) и аварийного brief_agent.
        val info = AgentInfo(
            name = actualName,
            role = role,
            model = model,
            sessionId = record.sessionId,
            pid = record.pid,
            status = record.status,
            managed = true,
            address = record.address,
        )
        spawned[actualName] = info
        team.add(
            TeamMember(
                name = actualName,
                owner = owner,
                harness = Harness.CLAUDE,
                role = role,
                model = model,
                pid = record.pid.toLong(),
                procStart = record.procStart,
            ),
        )
        return SpawnResult.Started(info, pendingBriefing = task, siblings = siblings)
    }

    /** Оркестратор, запустивший агента, — как его видит окружение агента. */
    internal data class Parent(val name: String?, val sessionId: String?, val address: String?)

    /**
     * Модель агента: явная из вызова, затем из настроек роли, затем дефолт роли.
     *
     * Для Codex и b24 имена моделей Claude отбрасываются: tempo задаёт модель в терминах
     * Claude, и `-m opus` уронил бы их на старте. Пустая строка — модель из конфига самого CLI.
     *
     * Модель из настроек роли — только для харнеса роли из тех же настроек: в таблице они
     * выбираются одной строкой. Агент, запущенный на другом харнесе (`harness` в вызове),
     * получал её же — 16.11 b24-ревьювер ушёл с `-m gpt-6.1-sol` от Codex-ревьювера, а плагин
     * сообщил оркестратору модель, на которой агент не работал.
     */
    internal fun modelFor(role: Role, harness: Harness, requested: String?): String {
        val explicit = requested?.trim()?.takeIf { it.isNotEmpty() }
        val configured = settings.modelFor(role)?.takeIf { settings.harnessFor(role) == harness }
        return when (harness) {
            Harness.CLAUDE -> explicit ?: configured ?: role.defaultModel
            Harness.CODEX, Harness.B24 -> explicit?.takeUnless { Harness.isClaudeModel(it) }
                ?: configured?.takeUnless { Harness.isClaudeModel(it) }
                ?: ""
        }
    }

    /**
     * Спавн Codex-агента. Отличия от Claude — следствия того, как устроен Codex 0.166
     * (docs/PLAN-0.4.md §4.6):
     *
     *  * задача уходит аргументом при старте: без первого сообщения сессия не создаётся, и
     *    адреса для `codex queue` просто нет;
     *  * готовность — появление новой ленты rollout в каталоге проекта, а не запись в
     *    реестре Claude Code: туда Codex не пишет;
     *  * роль — профилем `-p mjc-<role>`, а не флагом `--agent`.
     */
    private fun spawnCodex(
        role: Role,
        task: String,
        name: String,
        model: String,
        parent: Parent,
        owner: String,
        place: ParentPlace,
        siblings: List<AgentInfo>,
        workDir: Path,
    ): SpawnResult = synchronized(codexSpawnLock) {
        // Пустую задачу не отправляем пустой: без первого сообщения сессии не будет.
        val firstMessage = task.ifBlank { CODEX_IDLE_TASK }
        val env = codexEnv(role, name, model, parent, firstMessage, workDir)
        val manual = codexManualCommand(role, model, env)
        if (!runOnEdt { Terminal.isAvailable(project) }) {
            return SpawnResult.Manual(manual, "терминальное API IDE недоступно")
        }
        val since = System.currentTimeMillis()
        val argv = runOnEdt { codexArgv(role, model) }
        val handle = runOnEdt {
            Terminal.openTab(
                project = project,
                name = name,
                workingDirectory = workDir,
                env = env,
                command = argv,
            )?.also { child ->
                Terminal.setAgentIcon(child, Harness.CODEX.key)
                TabPlacement.placeNear(project, place.handle, child, place.file)
            }
        } ?: return SpawnResult.Manual(manual, "не удалось открыть вкладку терминала")
        tabs[name] = handle

        val session = awaitCodexSession(handle, since, workDir)
            ?: run {
                val exited = runOnEdt { Terminal.isTerminated(handle) || !Terminal.isOpen(project, handle) }
                if (exited) tabs.remove(name)
                return SpawnResult.Manual(
                    manual,
                    if (exited) {
                        "процесс Codex завершился до начала сессии; проверь команду запуска " +
                            "Codex в настройках плагина (запускалось: ${argv.joinToString(" ")})"
                    } else {
                        "сессия Codex не появилась за ${settings.readyTimeoutSeconds} c; посмотри " +
                            "экран вкладки (read_tab) — скорее всего Codex задал вопрос на старте"
                    },
                )
            }
        externalAgents[name] = CodexAgent(session)
        val tabPid = runOnEdt { Terminal.process(handle) }?.pid
        team.add(
            TeamMember(
                name = name, owner = owner, harness = Harness.CODEX, role = role, model = model,
                pid = tabPid, sessionId = session.id, rollout = session.rollout.toString(),
            ),
        )
        val info = AgentInfo(
            name = name,
            role = role,
            model = model,
            sessionId = session.id,
            pid = tabPid?.toInt(),
            status = "busy",
            managed = true,
            harness = Harness.CODEX,
        )
        spawned[name] = info
        SpawnResult.Started(info, pendingBriefing = task, siblings = siblings, taskDelivered = true)
    }

    /**
     * Сессия Codex, которую ведёт процесс вкладки агента, — по открытому им файлу ленты
     * ([Codex.sessionOfProcess]). Не «самая свежая лента в каталоге»: так плагин однажды
     * привязал агента к личной сессии Codex разработчика, работавшего в том же каталоге, и
     * оркестратор слал задания ему.
     *
     * Только где открытые файлы узнать нечем (Windows без lsof) — по времени начала сессии,
     * и лишь если кандидат единственный.
     */
    private fun awaitCodexSession(handle: TabHandle, since: Long, workDir: Path): Codex.Session? {
        val claimed = externalAgents.values.map { it.sessionId }.toSet()
        val deadline = System.currentTimeMillis() + settings.readyTimeoutSeconds * 1000L
        while (System.currentTimeMillis() < deadline) {
            val pid = runOnEdt { Terminal.process(handle) }?.pid
            if (pid != null) {
                when (val lookup = Codex.sessionOfProcess(pid, claimed, since)) {
                    is Codex.Lookup.Found -> lookup.session?.let { return it }
                    Codex.Lookup.Unavailable -> Codex.findNewSession(workDir, since, claimed)?.let { return it }
                }
            }
            // Процесс умер — сессии у агента нет, чужую вместо неё не берём.
            if (runOnEdt { Terminal.isTerminated(handle) || !Terminal.isOpen(project, handle) }) return null
            Thread.sleep(POLL_INTERVAL_MS)
        }
        return null
    }

    /**
     * Спавн b24-агента (docs/PLAN-B24.md). Проще Codex:
     *
     *  * адрес задаём сами — `--session-id`, поэтому сессию не ищем и спавны не сериализуем;
     *  * готовность — `session_start` в ленте событий;
     *  * роль — `--append-system-prompt`, задача — `-i`; обе через переменные окружения.
     */
    private fun spawnB24(
        role: Role,
        task: String,
        name: String,
        model: String,
        parent: Parent,
        owner: String,
        place: ParentPlace,
        siblings: List<AgentInfo>,
        workDir: Path,
    ): SpawnResult {
        val sessionId = UUID.randomUUID().toString()
        val channel = B24.channel(sessionId)
        val env = b24Env(role, name, model, parent, task, channel)
        val manual = b24ManualCommand(sessionId, model, env, task.isNotBlank())
        if (!runOnEdt { Terminal.isAvailable(project) }) {
            return SpawnResult.Manual(manual, "терминальное API IDE недоступно")
        }
        try {
            channel.create()
        } catch (e: Exception) {
            return SpawnResult.Failed("не удалось создать канал b24 в ${channel.dir}: ${e.message}")
        }
        val argv = runOnEdt { b24Argv(sessionId, model, task.isNotBlank()) }
        val handle = runOnEdt {
            Terminal.openTab(
                project = project,
                name = name,
                workingDirectory = workDir,
                env = env,
                command = argv,
            )?.also { child -> TabPlacement.placeNear(project, place.handle, child, place.file) }
        } ?: run {
            channel.delete()
            return SpawnResult.Manual(manual, "не удалось открыть вкладку терминала")
        }
        tabs[name] = handle

        if (!awaitB24Start(channel, handle)) {
            val exited = runOnEdt { Terminal.isTerminated(handle) || !Terminal.isOpen(project, handle) }
            if (exited) {
                tabs.remove(name)
                channel.delete()
            }
            return SpawnResult.Manual(
                manual,
                if (exited) {
                    "процесс b24 завершился до начала сессии; проверь команду запуска b24 в " +
                        "настройках плагина (запускалось: ${argv.joinToString(" ")})"
                } else {
                    "сессия b24 не началась за ${settings.readyTimeoutSeconds} c; посмотри экран " +
                        "вкладки (read_tab) — скорее всего CLI задал вопрос на старте (вход в Vibecode?)"
                },
            )
        }
        externalAgents[name] = B24Agent(sessionId, channel, hasTask = task.isNotBlank())
        ensureOutboxPump()
        val tabPid = runOnEdt { Terminal.process(handle) }?.pid
        team.add(
            TeamMember(
                name = name, owner = owner, harness = Harness.B24, role = role, model = model,
                pid = tabPid, sessionId = sessionId, channel = channel.dir.toString(),
            ),
        )
        val info = AgentInfo(
            name = name,
            role = role,
            model = model,
            sessionId = sessionId,
            pid = tabPid?.toInt(),
            status = if (task.isNotBlank()) "busy" else "idle",
            managed = true,
            harness = Harness.B24,
        )
        spawned[name] = info
        return SpawnResult.Started(info, pendingBriefing = task, siblings = siblings, taskDelivered = task.isNotBlank())
    }

    /**
     * Ждём `session_start` в ленте — первое событие, которое CLI пишет, подняв TUI. Читаем
     * первую строку, не трогая читателя ленты: его смещение должно начаться с нуля, иначе
     * ответ на задачу из `-i` мог бы проскочить мимо ящика.
     */
    private fun awaitB24Start(channel: B24.Channel, handle: TabHandle): Boolean {
        val deadline = System.currentTimeMillis() + settings.readyTimeoutSeconds * 1000L
        fun started() = try {
            Files.newBufferedReader(channel.events).use { it.readLine() }?.contains("\"session_start\"") == true
        } catch (e: Exception) {
            false
        }
        while (System.currentTimeMillis() < deadline) {
            if (started()) return true
            if (runOnEdt { Terminal.isTerminated(handle) || !Terminal.isOpen(project, handle) }) return started()
            Thread.sleep(POLL_INTERVAL_MS)
        }
        return false
    }

    // ------------------------------------------------------------- lifecycle

    /**
     * Мягкое завершение: `/exit`, дождаться исчезновения из реестра и закрытия вкладки.
     *
     * Вкладка агента, запущенного плагином, закрывается сама: её процесс — сам агент, и
     * вкладка создана с `closeOnProcessTermination` (см. `Terminal.openTab`). Дальше только
     * страховка, и порядок в ней важен:
     *  1. процесс не умер за таймаут — добиваем дерево процессов. Сессия к этому моменту
     *     уже ушла из реестра, значит висит хвост, а не работа;
     *  2. вкладка ещё на экране — закрываем явно, и в editor area, и в тулвиндоу. Процесс
     *     мёртв, поэтому модального «в терминале что-то запущено» не будет: под
     *     `invokeAndWait` такой диалог заблокировал бы поток MCP-запроса.
     *
     * Вкладку, которую плагин не запускал (подхвачена по дереву процессов), не добиваем: там
     * процесс — шелл разработчика. Если он жив, отвечаем [CloseResult.TabLeftOpen].
     */
    fun close(caller: SessionRecord, rawName: String): CloseResult {
        // Только агент своей группы: закрыть чужого — значит оборвать чужую работу.
        val member = member(caller, rawName) ?: return CloseResult.UnknownTab
        val name = member.entry.name
        val handle = tabOf(member) ?: return CloseResult.UnknownTab
        val external = externalAgents[name]
        // Закрыл сам оркестратор — будить его вестью «агент пропал» незачем.
        if (external != null) closedOnRequest += external.sessionId
        if (external == null && runOnEdt { Terminal.isOpen(project, handle) }) {
            runOnEdt { Terminal.send(handle, "/exit", execute = true) }
        }
        if (external == null) member.entry.pid?.let { awaitSessionGone(it) }
        // Последний ответ мог прийти прямо перед выходом — собираем, пока агент ещё известен.
        collectReplies()
        externalAgents.remove(name)?.dispose()
        // Управлять больше нечем: сессии нет. Дальше речь только об уборке вкладки.
        spawned.remove(name)
        team.remove(member.entry)

        // Codex и b24 завершаем сигналом, а не командой в TUI. Живой прогон в IDE: `/quit` у
        // Codex не срабатывал ни слитно с Enter, ни с Enter отдельно после паузы — терминал IDE
        // доставляет ввод в его TUI иначе, чем голый pty. Сигнал — контракт ОС, а не экранной
        // формы: SIGTERM, время на корректный выход, затем принудительно. Ленты пишутся по
        // событию, поэтому ничего не теряется. b24 по SIGTERM выходит за доли секунды.
        if (external != null && handle.ownsProcess) Terminal.killProcessTree(handle, KILL_GRACE_MS)

        var dead = awaitTabDead(handle)
        if (!dead && handle.ownsProcess) {
            log.warn("MetaJetCore: процесс агента '$name' не завершился после /exit — завершаем дерево")
            dead = Terminal.killProcessTree(handle, KILL_GRACE_MS)
        }
        if (!dead) {
            // Вкладку намеренно оставляем под управлением: read_tab по ней ещё работает, а
            // именно её экран объясняет, почему процесс не завершился.
            return CloseResult.TabLeftOpen(
                "сессия '$name' завершена, но во вкладке остался живой процесс, поэтому " +
                    "вкладка не закрыта: IDE спросила бы подтверждение. Посмотри её экран " +
                    "(read_tab) и закрой вкладку руками",
            )
        }

        // Сама вкладка закрывается асинхронно, вслед за смертью процесса. Даём ей это
        // сделать, а если не успела — закрываем сами: процесса уже нет, спрашивать не о чем.
        if (!awaitTabClosed(handle)) runOnEdt { Terminal.closeTab(project, handle) }
        tabs.remove(name)
        return CloseResult.Closed
    }

    /** Сброс контекста между этапами: сессия и вкладка остаются живыми. */
    fun reset(caller: SessionRecord, rawName: String): ResetResult {
        val member = member(caller, rawName) ?: return ResetResult.UnknownTab
        externalAgents[member.entry.name]?.let { agent ->
            // Ответ хода, закончившегося до сброса, ещё должен попасть в ящик.
            collectReplies()
            return agent.reset()
        }
        // sessionId Claude-агента после /clear сменится, но агент узнаётся по процессу —
        // в группе он остаётся (см. members).
        val handle = tabOf(member) ?: return ResetResult.UnknownTab
        return if (runOnEdt { Terminal.send(handle, "/clear", execute = true) }) ResetResult.Done
        else ResetResult.UnknownTab
    }

    /**
     * Отправить сообщение агенту не-Claude.
     *
     * Codex — через `codex queue`: это его собственный способ доставить сообщение в живую
     * сессию, сообщение встаёт новым ходом (проверено: кириллица доезжает целой). b24 — через
     * input-файл, в простое (см. [B24Agent]). Печатать в TUI не годится по тем же причинам,
     * что и для Claude.
     *
     * Claude-агентам плагин сообщений не возит: у них есть SendMessage, и второй канал
     * означал бы две очереди без порядка между ними.
     */
    fun deliver(caller: SessionRecord, rawName: String, text: String): DeliveryResult {
        val member = member(caller, rawName) ?: return DeliveryResult.UnknownAgent
        val agent = externalAgents[member.entry.name]
            ?: return DeliveryResult.UseSendMessage(member.record?.address)
        // Сначала дочитать ленту: занятость агента должна быть свежей, а ответы, прочитанные
        // попутно, — оказаться в ящике, а не потеряться.
        collectReplies()
        return agent.deliver(text)
    }

    private fun deliverToCodex(threadId: String, text: String): DeliveryResult {
        val shellPath = runOnEdt { Terminal.configuredShellPath(project) } ?: ShellDialect.defaultShell()
        val dialect = ShellDialect.detect(shellPath)
        val command = settings.codexLaunchCommand + " queue --thread " + dialect.envRef(ENV_THREAD) +
            " --message " + dialect.envRef(ENV_MESSAGE)
        val argv = dialect.argv(shellPath, dialect.unsetNames(inheritedMarkers()), command, execable = false)
        return try {
            val process = ProcessBuilder(argv)
                .directory(projectDirectory().toFile())
                .redirectErrorStream(true)
                .also { it.environment()[ENV_THREAD] = threadId; it.environment()[ENV_MESSAGE] = text }
                .start()
            process.outputStream.close()
            val finished = process.waitFor(DELIVERY_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            val output = process.inputStream.bufferedReader().readText().trim()
            when {
                !finished -> {
                    process.destroyForcibly()
                    DeliveryResult.Failed("codex queue не завершился за ${DELIVERY_TIMEOUT_MS / 1000} c")
                }
                process.exitValue() != 0 ->
                    DeliveryResult.Failed("codex queue: код ${process.exitValue()}: ${output.takeLast(400)}")
                else -> DeliveryResult.Sent
            }
        } catch (e: Exception) {
            DeliveryResult.Failed("не удалось запустить codex queue: ${e.message}")
        }
    }

    /**
     * Дождаться ответов агентов не-Claude.
     *
     * Модель tempo — «запустил волну, дождался всех отчётов». Claude-агенты отвечают сами,
     * через SendMessage, а у Codex и b24 обратного канала в сессию Claude нет. Поэтому
     * оркестратор ждёт их здесь: плагин читает их ленты и отдаёт завершённые ходы.
     *
     * С [names] — ждём, пока ответит каждый из них (или таймаут); без — первый же ответ
     * любого. Возвращаем всё, что накопилось, — по таймауту тоже: частичный результат лучше
     * пустого, оркестратор позовёт снова за остальными.
     */
    fun awaitMessages(caller: SessionRecord, names: List<String>?, timeoutMs: Long): AwaitResult {
        // Ящик — только агентов своей группы: чужой ответ, забранный отсюда, до своего
        // оркестратора уже не дойдёт.
        val group = members(caller).filter { externalAgents.containsKey(it.entry.name) }
        val own = group.map { it.entry.name }.toSet()
        fun ownName(raw: String): String? {
            val bare = canonicalName(raw)
            return group.firstOrNull { it.entry.name == raw.trim() || it.name == raw.trim() }?.entry?.name
                ?: group.firstOrNull { it.entry.name == bare || it.name == bare }?.entry?.name
        }
        val requested = names?.map { it.trim() }?.filter { it.isNotEmpty() }?.distinct()
        val notInMailbox = requested.orEmpty().filter { ownName(it) == null }
        val wanted = requested?.mapNotNull { ownName(it) }?.distinct()
        val waitFor = wanted
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            collectReplies()
            val ready = when {
                waitFor == null -> own.any { pending[it]?.isNotEmpty() == true }
                waitFor.isEmpty() -> true
                else -> waitFor.all { name ->
                    pending[name]?.isNotEmpty() == true || !externalAgents.containsKey(name)
                }
            }
            if (ready || System.currentTimeMillis() >= deadline) break
            Thread.sleep(POLL_INTERVAL_MS)
        }
        val messages = mutableListOf<AgentMessage>()
        for (name in waitFor ?: own.toList()) {
            val queue = pending[name] ?: continue
            synchronized(queue) {
                queue.forEach { messages += AgentMessage(name, it) }
                queue.clear()
            }
        }
        val still = (waitFor ?: own.toList()).filter { name ->
            messages.none { it.from == name } && externalAgents[name]?.busy == true
        }
        return AwaitResult(messages, still, notInMailbox)
    }

    // ------------------------------------------------------------- будильник

    /** Ждущий будильник группы: жив ли процесс, который его ждёт. */
    private class Waker(val clientAlive: () -> Boolean)

    /** Будильники по процессу оркестратора: один на группу. */
    private val wakers = ConcurrentHashMap<String, Waker>()

    /**
     * Сессии агентов, закрытых через close_agent. По sessionId, не по имени: имя
     * освобождается и достаётся следующему агенту, и того пропажа уже должна будить.
     */
    private val closedOnRequest: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Сессии, о застревании которых будильник уже сказал (до выхода из застревания). */
    private val stuckReported: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * Ключ — процесс оркестратора, а не sessionId: тот меняется по `/clear`, и после сброса
     * второй будильник не заменил бы первый, а встал рядом.
     */
    private fun wakerKey(caller: SessionRecord): String = "${caller.pid}:${caller.procStart.orEmpty()}"

    /**
     * Ждать, пока агент Codex или b24 из группы [caller] ответит или пропадёт.
     *
     * Зачем это при живом [awaitMessages]. Реализацию ведёт Codex, его ход длится десятки
     * минут, а MCP-вызов держать дольше пары минут нельзя: оркестратор звал бы
     * `await_messages` по кругу, тратя ходы, и всё это время не слышал бы своих
     * Claude-агентов. Будильник ждёт в фоновой команде оркестратора (`curl` на
     * `/mjc/wait`), а её завершение Claude Code сам превращает в пробуждение сессии
     * (проверено живьём, docs/PLAN-WAKE.md).
     *
     * Ответы отсюда не забираются: соединение могло оборваться, и ответ ушёл бы в пустоту.
     * [clientAlive] — жив ли ждущий процесс: мёртвый не узнает о событии, поток освобождаем.
     */
    fun wake(caller: SessionRecord, clientAlive: () -> Boolean): WakeResult {
        val key = wakerKey(caller)
        val me = Waker(clientAlive)
        wakers.put(key, me)
        try {
            var known = externalMembers(caller)
            if (known.isEmpty()) return WakeResult.NoAgents
            // Имя → сессия: после закрытия агента в externalAgents его уже нет.
            val sessions = HashMap<String, String>()
            fun remember(names: List<String>) = names.forEach { n -> externalAgents[n]?.let { sessions[n] = it.sessionId } }
            remember(known)
            var tick = 0
            while (true) {
                if (wakers[key] !== me) return WakeResult.Replaced
                if (!clientAlive()) return WakeResult.ClientGone
                collectReplies()
                val ready = known.filter { pending[it]?.isNotEmpty() == true }
                if (ready.isNotEmpty()) return WakeResult.Replies(ready)
                // Застревание будит один раз: перевзведённый будильник иначе звенел бы сразу же,
                // по кругу, пока агента не разберут.
                val stuck = known.filter { name ->
                    val agent = externalAgents[name] ?: return@filter false
                    if (agent.stuck()) true else { stuckReported.remove(agent.sessionId); false }
                }.filter { name -> externalAgents[name]?.sessionId?.let { stuckReported.add(it) } == true }
                if (stuck.isNotEmpty()) return WakeResult.Stuck(stuck)
                // Состав — реже: проверка закрытых вкладок ходит в EDT.
                if (tick++ % WAKE_MEMBERS_EVERY == 0) {
                    val now = externalMembers(caller)
                    val gone = (known - now.toSet()).filterNot { sessions[it] in closedOnRequest }
                    if (gone.isNotEmpty()) return WakeResult.Gone(gone)
                    remember(now)
                    // Агент, заведённый после взвода, тоже будит.
                    known = now
                }
                Thread.sleep(WAKE_POLL_MS)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return WakeResult.Stopped
        } finally {
            wakers.remove(key, me)
        }
    }

    /** Взведён ли будильник группы [caller] — и жив ли процесс, который его ждёт. */
    fun wakerArmed(caller: SessionRecord): Boolean =
        wakers[wakerKey(caller)]?.let { runCatching { it.clientAlive() }.getOrDefault(false) } == true

    /**
     * Чего ждёт группа без будильника: работающие агенты Codex/b24 и непрочитанные ответы.
     * null — будильник взведён или ждать некого.
     */
    fun unattended(caller: SessionRecord): Unattended? {
        val external = externalMembers(caller)
        if (external.isEmpty() || wakerArmed(caller)) return null
        collectReplies()
        val unread = external.filter { pending[it]?.isNotEmpty() == true }
        val working = external.filter { externalAgents[it]?.busy == true && it !in unread }
        return if (unread.isEmpty() && working.isEmpty()) null else Unattended(working, unread)
    }

    data class Unattended(val working: List<String>, val unread: List<String>)

    /** Имена агентов Codex и b24 группы [caller]. */
    private fun externalMembers(caller: SessionRecord): List<String> =
        members(caller).map { it.entry.name }.filter { externalAgents.containsKey(it) }

    /**
     * Дочитать ленты агентов не-Claude и разложить завершённые ходы по ящикам.
     *
     * Копию пишем журналом в каталог отчётов: ящик живёт в памяти IDE, а оркестратор может
     * перезапуститься посреди волны — тогда ответ хотя бы найдётся глазами.
     *
     * Под замком: читают одновременно будильники нескольких групп и `await_messages`, а
     * смещение в ленте у агента одно — без замка ход мог бы попасть в ящик дважды.
     */
    private fun collectReplies() = synchronized(repliesLock) {
        for ((name, agent) in externalAgents) {
            val replies = agent.readCompletedTurns()
            if (replies.isEmpty()) continue
            val queue = pending.getOrPut(name) { mutableListOf() }
            synchronized(queue) { queue += replies }
            journal(name, replies)
        }
    }

    private fun journal(name: String, replies: List<String>) {
        try {
            val line = replies.joinToString("") { text ->
                Json.obj(
                    "at" to Json.of(System.currentTimeMillis()),
                    "from" to Json.of(name),
                    "text" to Json.of(text),
                ).render() + "\n"
            }
            Files.writeString(
                reportsDirectory().resolve(MAILBOX_JOURNAL),
                line,
                java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.APPEND,
            )
        } catch (e: Exception) {
            log.warn("MetaJetCore: журнал ящика не записан", e)
        }
    }

    /**
     * Впечатать текст во вкладку как ввод пользователя.
     *
     * Аварийный канал: обычная переписка идёт через SendMessage. Текст уходит вставкой
     * (bracketed paste), поэтому многострочный текст не разъезжается по строкам ввода TUI.
     *
     * Только ASCII, и это не перестраховка. Живой прогон на 2026.2: отправили
     * «Ответь ровно одним словом: ПРОБА-OK», в TUI приехало
     * «❯ ������ ����� ����� ������: �����-OK», и агент ответил на выдуманный текст.
     * Терминал пишет в pty не в UTF-8, а Claude Code читает stdin как UTF-8; ответ агента при
     * этом отрисовался кириллицей верно, то есть портится именно наш ввод. Молча искажать
     * текст хуже, чем отказаться: искажение выглядит как исполненная команда.
     */
    fun brief(caller: SessionRecord, rawName: String, text: String): BriefResult {
        val nonAscii = text.filter { it.code >= 128 }
        if (nonAscii.isNotEmpty()) return BriefResult.NotAscii(nonAscii.toSet().joinToString(""))
        val handle = member(caller, rawName)?.let { tabOf(it) } ?: return BriefResult.UnknownTab
        return if (runOnEdt { Terminal.send(handle, text, execute = true, paste = true) }) {
            BriefResult.Sent
        } else {
            BriefResult.UnknownTab
        }
    }

    /** Что сейчас на экране вкладки агента. Для разбора «запустился, но молчит». */
    fun readScreen(caller: SessionRecord, rawName: String): String? {
        val handle = member(caller, rawName)?.let { tabOf(it) } ?: return null
        return runOnEdt { Terminal.readScreen(handle) }
    }

    /**
     * Вкладка агента группы: сперва своя карта, затем по процессу агента — никогда по имени,
     * имя не уникально и могло достаться чужой сессии.
     *
     * Найденную вкладку помечаем как принадлежащую агенту: процесс в ней — агент, которого
     * запустил этот плагин (возможно, до своей перезагрузки), и при закрытии его можно добить.
     */
    private fun tabOf(member: Member): TabHandle? {
        tabs[member.entry.name]?.let { return it }
        val found = runOnEdt {
            member.record?.let { TabResolver.resolveRecord(project, it)?.handle }
                ?: member.entry.pid?.let { pid -> Terminal.handles(project).firstOrNull { Terminal.process(it)?.pid == pid } }
        } ?: return null
        found.ownsProcess = true
        tabs[member.entry.name] = found
        return found
    }

    /**
     * Вкладка оркестратора — по его процессу, без поиска по имени.
     *
     * В карту вкладок агентов не кладём: она по именам, и вкладка оркестратора под его именем
     * подменила бы вкладку агента-тёзки из другой группы — close_agent закрыл бы оркестратора.
     */
    private fun resolveParent(record: SessionRecord): SessionTab? =
        runOnEdt { TabResolver.resolveRecord(project, record) }

    /**
     * Имя сессии из строки, которую дал оркестратор.
     *
     * `ListAgents` печатает каждую сессию как `слитие мастера [815818]`, и его контракт велит
     * копировать имя ровно так, как напечатано, — оркестратор так и делает. Но хвост в
     * скобках это ref платформы, а не часть имени: в реестре сессия называется
     * «слитие мастера». Ref ниоткуда не выводится — ни из pid, ни из sessionId (замер:
     * сессия `metajetcore-df`, sessionId `6e65d7ec-…`, ref `ebe653`), — то есть опознать по
     * нему нечего, его можно только снять.
     *
     * Пока хвост не снимался, ломалось всё, что опирается на имя, и ломалось молча: вкладка
     * родителя не находилась, поэтому агент открывался в тулвиндоу вместо места рядом с
     * оркестратором, а `MJC_PARENT` уезжал наблюдателю в виде, который тот не сопоставит ни
     * с одной живой сессией — дерево команды не собиралось вовсе.
     *
     * Снимаем только тогда, когда имени с хвостом в реестре нет: сессия вправе называть себя
     * как угодно, включая скобки на конце.
     */
    internal fun canonicalName(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || SessionRegistry.isNameTaken(trimmed)) return trimmed
        val bare = REF_SUFFIX.replace(trimmed, "").trim()
        return bare.ifEmpty { trimmed }
    }

    /** Имена вкладок, которые ведёт плагин, — включая те, где спавн не доехал. */
    fun knownTabs(): Set<String> {
        forgetClosedTabs()
        return tabs.keys.toSet()
    }

    /**
     * Забыть вкладки агентов, которые закрылись сами — агент вышел по `/exit` изнутри или
     * упал. Вкладка в этом случае исчезает без нашего участия (`closeOnProcessTermination`),
     * и держать на неё ссылку значило бы показывать в `list_agents` «управляемого» агента,
     * которого нет. Вкладки с шеллом (оркестратор) не трогаем: их закрывает человек.
     */
    private fun forgetClosedTabs() {
        val owned = tabs.filterValues { it.ownsProcess }
        if (owned.isEmpty()) return
        val closed = runOnEdt { owned.filterValues { !Terminal.isOpen(project, it) }.keys }
        if (closed.any { externalAgents.containsKey(it) }) collectReplies()
        for (name in closed) {
            tabs.remove(name)
            spawned.remove(name)
            externalAgents.remove(name)?.dispose()
        }
    }

    /**
     * Состояние терминала для диагностики.
     *
     * Через runOnEdt, а не напрямую: MCP-запросы приходят на своих потоках, а перечисление
     * вкладок и выбранного редактора — это чтение UI. Мимо EDT оно в лучшем случае врёт
     * (`currentWindow` отдавал null, из-за чего диагностика показывала «активной вкладки
     * нет» при открытом терминале), в худшем — падает на проверке потока.
     */
    fun describeTerminal(): String = runOnEdt { Terminal.describe(project) }

    /** Запомнить вкладку, открытую действием плагина (оркестратор). */
    fun register(name: String, handle: TabHandle) {
        tabs[name] = handle
    }

    /**
     * Запустить обычную сессию Claude Code в уже открытой вкладке — без роли и без флагов.
     *
     * Агенты запускаются процессом вкладки (NON_SHELL), а оркестратор — строкой в обычном
     * шелле, и намеренно. Это вкладка оркестратора: её закрывает человек, а не
     * `close_agent`, и после выхода из claude он обычно остаётся в шелле — например чтобы
     * запустить сессию заново.
     *
     * Ждать шелл приходится в фоне: действие вызывается из EDT, а между созданием вкладки и
     * стартом процесса проходит заметное время, и напечатанная в этот промежуток строка
     * теряется молча. Диалект берём по фактическому процессу этой вкладки — до его старта он
     * неизвестен, а угадывать нельзя: во вкладку с PowerShell уезжал синтаксис cmd.
     */
    fun startPlainSession(handle: TabHandle) {
        ApplicationManager.getApplication().executeOnPooledThread {
            if (!awaitTabRunning(handle)) {
                log.warn("MetaJetCore: шелл во вкладке '${handle.name}' не поднялся, команда не напечатана")
                return@executeOnPooledThread
            }
            val shell = ShellDialect.detect(runOnEdt { Terminal.process(handle) }?.shellCommand?.firstOrNull())
            val line = shell.unsetNames(inheritedMarkers()) + settings.launchCommand
            runOnEdt { Terminal.send(handle, line, execute = true) }
        }
    }

    /** Агент не-Claude: сообщения ему — через send_to_agent, а не SendMessage. */
    /** Сообщения агента [rawName], ждущие в очереди харнеса; null — не Codex или узнать нечем. */
    fun undelivered(caller: SessionRecord, rawName: String): Int? =
        member(caller, rawName)?.let { externalAgents[it.entry.name] }?.undelivered()

    fun isExternal(caller: SessionRecord, rawName: String): Boolean =
        member(caller, rawName)?.let { externalAgents.containsKey(it.entry.name) } == true

    fun focus(caller: SessionRecord, rawName: String): Boolean {
        val handle = member(caller, rawName)?.let { tabOf(it) } ?: return false
        return runOnEdt { Terminal.focus(handle) }
    }

    /**
     * Живые агенты этой роли в группе — те, кому задачу можно отдать вместо нового спавна.
     *
     * Оркестратор в списке не участвует: он один и не заменяем. Занятость агента тоже не
     * смотрим — `busy` означает «сейчас думает», а не «занят другой задачей»: сообщение всё
     * равно встанет в его очередь.
     */
    fun reusable(role: Role, caller: SessionRecord): List<AgentInfo> =
        if (role == Role.ORCHESTRATOR) emptyList()
        else list(caller).filter { it.role == role }

    /**
     * Агенты группы [caller] — и только они.
     *
     * Раньше здесь были все сессии в каталоге проекта: личные сессии разработчика и агенты
     * других оркестраторов выглядели для оркестратора как его команда, и он писал им
     * (docs/PLAN-TEAM.md).
     */
    fun list(caller: SessionRecord): List<AgentInfo> {
        val group = members(caller)
        // Статус агента не-Claude — по его ленте: дочитываем, заодно ответы встают в ящик.
        collectReplies()
        return group.map { member ->
            val entry = member.entry
            val external = externalAgents[entry.name]
            AgentInfo(
                name = member.name,
                role = entry.role ?: member.record?.agent?.let { Role.fromId(it) },
                model = entry.model,
                sessionId = external?.sessionId ?: member.record?.sessionId,
                pid = member.record?.pid ?: entry.pid?.toInt(),
                status = external?.status() ?: member.record?.status,
                managed = tabs.containsKey(entry.name),
                harness = entry.harness,
                address = member.record?.address,
            )
        }
    }

    // ------------------------------------------------------------- group

    /** Агент группы как он виден сейчас: запись группы и, у Claude, его запись реестра. */
    private class Member(val entry: TeamMember, val record: SessionRecord?) {
        /** Текущее имя: Claude-агента могли переименовать (`/rename`). */
        val name: String get() = record?.name?.takeIf { it.isNotBlank() } ?: entry.name
    }

    /**
     * Живые агенты группы вызывающего. Умерших вычёркиваем из группы здесь же.
     *
     * Claude-агент узнаётся по процессу (pid и время старта), а не по sessionId и имени:
     * sessionId меняется по `/clear` (а его шлёт reset_agent), имя — по `/rename`.
     */
    private fun members(caller: SessionRecord): List<Member> {
        val owner = team.ownerKey(caller)
        restore()
        forgetClosedTabs()
        val registry = SessionRegistry.all()
        return team.members(owner).mapNotNull { entry ->
            when (entry.harness) {
                Harness.CLAUDE -> {
                    val byPid = registry.filter { it.pid.toLong() == entry.pid }
                    val record = byPid.firstOrNull { sameProcess(it, entry) }
                    when {
                        record != null -> Member(entry, record)
                        // pid занял другой процесс, или процесса нет — агента больше нет.
                        byPid.isNotEmpty() || !alive(entry) -> null.also { forget(entry) }
                        // Жив, но записи нет: реестр переписывается (например, по /clear).
                        else -> Member(entry, null)
                    }
                }
                Harness.CODEX, Harness.B24 ->
                    if (externalAgents.containsKey(entry.name)) Member(entry, null) else null.also { forget(entry) }
            }
        }
    }

    /** Агент группы по имени, которое дал оркестратор: текущему или данному при спавне. */
    private fun member(caller: SessionRecord, rawName: String): Member? {
        val wanted = rawName.trim()
        if (wanted.isEmpty()) return null
        val bare = canonicalName(wanted)
        val group = members(caller)
        return group.firstOrNull { it.name == wanted || it.entry.name == wanted }
            ?: group.firstOrNull { it.name == bare || it.entry.name == bare }
    }

    private fun sameProcess(record: SessionRecord, entry: TeamMember): Boolean =
        entry.procStart == null || record.procStart == null || record.procStart == entry.procStart

    private fun alive(entry: TeamMember): Boolean =
        entry.pid?.let { SessionRegistry.isProcessAlive(it.toInt()) } ?: false

    private fun forget(entry: TeamMember) {
        team.remove(entry)
        tabs.remove(entry.name)
        spawned.remove(entry.name)
        externalAgents.remove(entry.name)?.dispose()
    }

    /**
     * После перезагрузки плагина: поднять агентов не-Claude из записи группы. Claude-агентам
     * поднимать нечего — они в реестре. Живость — по pid процесса вкладки.
     *
     * Ленты дочитываем до конца и прочитанное отбрасываем: что из этого оркестратор уже
     * получил до перезагрузки, неизвестно, а повторный ответ хуже пропущенного — его
     * приняли бы за новый ход. Пропущенное остаётся в журнале ящика и в самой ленте.
     */
    private fun restore() {
        if (restored) return
        synchronized(this) {
            if (restored) return
            restored = true
            for (entry in team.all()) {
                if (entry.harness == Harness.CLAUDE || externalAgents.containsKey(entry.name)) continue
                if (!alive(entry)) {
                    team.remove(entry)
                    continue
                }
                val agent: ExternalAgent? = when (entry.harness) {
                    Harness.CODEX -> {
                        val id = entry.sessionId
                        val rollout = entry.rollout?.let { Paths.get(it) }
                        if (id != null && rollout != null && Files.isRegularFile(rollout)) CodexAgent(Codex.Session(id, rollout)) else null
                    }
                    Harness.B24 -> {
                        val id = entry.sessionId
                        val dir = entry.channel?.let { Paths.get(it) }
                        if (id != null && dir != null && Files.isDirectory(dir)) B24Agent(id, B24.Channel(dir), hasTask = false) else null
                    }
                    Harness.CLAUDE -> null
                }
                if (agent == null) {
                    team.remove(entry)
                    continue
                }
                agent.readCompletedTurns()
                externalAgents[entry.name] = agent
                if (agent is B24Agent) ensureOutboxPump()
                log.info("MetaJetCore: агент '${entry.name}' (${entry.harness.key}) восстановлен в группе ${entry.owner}")
            }
        }
    }

    // ------------------------------------------------------------- internals

    private fun generateName(role: Role, domain: String?): String {
        val base = buildString {
            append(prefix())
            append('-')
            append(role.shortName)
            if (!domain.isNullOrBlank()) {
                append('-')
                // 16 — чтобы влез слот состава ревью: `review-claude-2`.
                append(domain.lowercase().filter { it.isLetterOrDigit() || it == '-' }.take(16))
            }
        }
        if (!SessionRegistry.isNameTaken(base)) return base
        // Имена глобальны на машину, поэтому коллизия реальна при нескольких проектах.
        for (suffix in 2..99) {
            val candidate = "$base-$suffix"
            if (!SessionRegistry.isNameTaken(candidate)) return candidate
        }
        return "$base-${System.currentTimeMillis() % 10_000}"
    }

    /**
     * Окружение агента. Уезжает через API терминала, а не в командной строке: так не нужны
     * ни кавычки, ни диалекты шеллов, ни ASCII-ограничение на значения.
     */
    internal fun agentEnv(
        role: Role,
        name: String,
        model: String,
        parent: Parent? = null,
    ): Map<String, String> {
        val env = LinkedHashMap<String, String>()
        // Имя сессии — это адрес для SendMessage. Без него имя выводится платформой из имени
        // проекта, и агентов одного проекта не различить.
        env["CLAUDE_CODE_SESSION_NAME"] = name
        env["ANTHROPIC_MODEL"] = model
        // Метка для реестра: роль этим НЕ задаётся (проверено), но по ней list() узнаёт роль
        // сессий, которые плагин не создавал.
        env["CLAUDE_CODE_AGENT"] = role.id
        // Каталог для развёрнутых отчётов — ВНЕ репозитория, иначе в каждом проекте
        // пришлось бы добавлять строку в .gitignore, а артефакты агентов там не нужны.
        env["MJC_REPORTS_DIR"] = reportsDirectory().toString().replace(BACKSLASH, '/')
        putParent(env, parent)
        env.putAll(settings.extraEnv())
        return env
    }

    /**
     * Кто завёл этого агента. Связь знает только плагин и только здесь: в реестре Claude Code
     * поля «родитель» нет вовсе.
     *
     * Три переменные, и это не дубль. `MJC_PARENT_ADDRESS` — куда отвечать: `uds:<сокет>`
     * оркестратора, адрес ровно его процесса. `MJC_PARENT_SESSION` — ключ связи для
     * наблюдателей: sessionId уникален и переживает resume. `MJC_PARENT` — имя, оно для
     * человека; **ни адресом, ни ключом оно быть не может**: не уникально (замер: три живые
     * записи реестра с именем «слитие мастера») и меняется по `/rename`. По имени ответ агента
     * уходил первой совпавшей сессии — то есть, возможно, чужой (docs/PLAN-TEAM.md).
     */
    private fun putParent(env: MutableMap<String, String>, parent: Parent?) {
        parent?.name?.takeIf { it.isNotBlank() }?.let { env["MJC_PARENT"] = it.take(MAX_PARENT_NAME) }
        parent?.sessionId?.takeIf { it.isNotBlank() }?.let { env["MJC_PARENT_SESSION"] = it }
        parent?.address?.takeIf { it.isNotBlank() }?.let { env["MJC_PARENT_ADDRESS"] = it }
    }

    /**
     * Окружение Codex-агента. Здесь же едут переменные части его командной строки — задача,
     * доверие к каталогу, модель: в строке остаются только ссылки на них (см.
     * [ShellDialect.envRef]), и никакой пользовательский текст через синтаксис шелла не идёт.
     */
    internal fun codexEnv(
        role: Role,
        name: String,
        model: String,
        parent: Parent?,
        task: String,
        workDir: Path = projectDirectory(),
    ): Map<String, String> {
        val env = LinkedHashMap<String, String>()
        env["MJC_AGENT_NAME"] = name
        env["MJC_ROLE"] = role.id
        env["MJC_REPORTS_DIR"] = reportsDirectory().toString().replace(BACKSLASH, '/')
        putParent(env, parent)
        env[ENV_TASK] = task
        // Доверие — каталогу, где агент стартует: sandbox workspace-write пускает писать
        // только в него, и доверенным должен быть именно он, иначе Codex спросит на старте.
        env[ENV_TRUST] = Codex.trustOverride(workDir)
        if (model.isNotBlank()) env[ENV_MODEL] = model
        env.putAll(settings.extraEnv())
        return env
    }

    /**
     * argv Codex-агента. Порядок: профиль роли, модель, аргументы из настроек, доверие к
     * каталогу, задача последней — она позиционный аргумент `[PROMPT]`.
     *
     * `exec` решаем по команде без ссылок на переменные: сами ссылки (`"${'$'}MJC_TASK"`) делают
     * строку «составной» для [ShellDialect.isSimple], хотя программа в ней одна.
     */
    internal fun codexArgv(role: Role, model: String): List<String> {
        val shellPath = Terminal.configuredShellPath(project) ?: ShellDialect.defaultShell()
        val dialect = ShellDialect.detect(shellPath)
        val base = settings.codexLaunchCommand + " -p " + Codex.profileName(role) +
            " " + settings.codexArgs.trim()
        val command = buildString {
            append(base.trim())
            if (model.isNotBlank()) append(" -m ").append(dialect.envRef(ENV_MODEL))
            append(" -c ").append(dialect.envRef(ENV_TRUST))
            append(' ').append(dialect.envRef(ENV_TASK))
        }
        return dialect.argv(
            shellPath,
            dialect.unsetNames(inheritedMarkers()),
            command,
            execable = ShellDialect.isSimple(base),
        )
    }

    /** Ручной режим для Codex: значения вписаны в строку POSIX-кавычками. */
    private fun codexManualCommand(role: Role, model: String, env: Map<String, String>): String {
        val assignments = env.entries.joinToString(" ") { (key, value) -> "$key=${posixQuote(value)}" }
        val modelFlag = if (model.isNotBlank()) " -m \"${'$'}$ENV_MODEL\"" else ""
        return "$assignments ${settings.codexLaunchCommand} -p ${Codex.profileName(role)} " +
            "${settings.codexArgs.trim()}$modelFlag -c \"${'$'}$ENV_TRUST\" \"${'$'}$ENV_TASK\""
    }

    /**
     * Окружение b24-агента. Как у Codex, здесь же едут переменные части командной строки:
     * задача, промпт роли, модель, пути канала — в строке остаются только ссылки на них.
     */
    internal fun b24Env(
        role: Role,
        name: String,
        model: String,
        parent: Parent?,
        task: String,
        channel: B24.Channel,
    ): Map<String, String> {
        val env = LinkedHashMap<String, String>()
        env["MJC_AGENT_NAME"] = name
        env["MJC_ROLE"] = role.id
        env["MJC_REPORTS_DIR"] = reportsDirectory().toString().replace(BACKSLASH, '/')
        putParent(env, parent)
        if (task.isNotBlank()) env[ENV_TASK] = task
        env[ENV_ROLE_PROMPT] = dev.metajetcore.roles.Roles.promptFor(role, Harness.B24)
        env[ENV_B24_EVENTS] = channel.events.toString()
        env[ENV_B24_INPUT] = channel.input.toString()
        if (model.isNotBlank()) env[ENV_MODEL] = model
        env.putAll(settings.extraEnv())
        return env
    }

    /**
     * argv b24-агента. UUID сессии и режим прав — литералами: они из букв, цифр и дефисов.
     * Всё остальное — ссылками на окружение вкладки. Задача последней: `-i` — «выполнить и
     * остаться в интерактиве»; без задачи CLI стартует пустым и ждёт ввода.
     */
    internal fun b24Argv(sessionId: String, model: String, hasTask: Boolean): List<String> {
        val shellPath = Terminal.configuredShellPath(project) ?: ShellDialect.defaultShell()
        val dialect = ShellDialect.detect(shellPath)
        val base = settings.b24LaunchCommand.trim().ifEmpty { "b24-cowork-code-cli" }
        val command = buildString {
            append(base)
            append(" --session-id ").append(sessionId)
            B24.approvalMode(settings.b24ApprovalMode)?.let { append(" --approval-mode ").append(it) }
            if (model.isNotBlank()) append(" -m ").append(dialect.envRef(ENV_MODEL))
            settings.b24Args.trim().takeIf { it.isNotEmpty() }?.let { append(' ').append(it) }
            append(" --json-file ").append(dialect.envRef(ENV_B24_EVENTS))
            append(" --input-file ").append(dialect.envRef(ENV_B24_INPUT))
            append(" --append-system-prompt ").append(dialect.envRef(ENV_ROLE_PROMPT))
            if (hasTask) append(" -i ").append(dialect.envRef(ENV_TASK))
        }
        return dialect.argv(
            shellPath,
            dialect.unsetNames(inheritedMarkers()),
            command,
            execable = ShellDialect.isSimple(base),
        )
    }

    /** Ручной режим для b24: значения вписаны в строку POSIX-кавычками. */
    private fun b24ManualCommand(sessionId: String, model: String, env: Map<String, String>, hasTask: Boolean): String {
        val assignments = env.entries.joinToString(" ") { (key, value) -> "$key=${posixQuote(value)}" }
        val mode = B24.approvalMode(settings.b24ApprovalMode)?.let { " --approval-mode $it" }.orEmpty()
        val modelFlag = if (model.isNotBlank()) " -m \"${'$'}$ENV_MODEL\"" else ""
        val taskFlag = if (hasTask) " -i \"${'$'}$ENV_TASK\"" else ""
        return "$assignments ${settings.b24LaunchCommand} --session-id $sessionId$mode$modelFlag " +
            "${settings.b24Args.trim()} --json-file \"${'$'}$ENV_B24_EVENTS\" " +
            "--input-file \"${'$'}$ENV_B24_INPUT\" --append-system-prompt \"${'$'}$ENV_ROLE_PROMPT\"$taskFlag"
    }

    private fun posixQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    /**
     * Окружение вкладки оркестратора.
     *
     * Роль здесь только меткой: `CLAUDE_CODE_AGENT` её НЕ применяет (§2.2.1), оркестратором
     * сессия становится по вызову `/orchestrate`. Метка нужна, чтобы оркестратора было видно
     * снаружи — и нам в `list_agents`, и сторонним наблюдателям. Без неё его опознают только
     * по имени вида `<префикс>-orc`, а имя разработчик волен задать любое.
     */
    internal fun orchestratorEnv(name: String): Map<String, String> = linkedMapOf(
        "CLAUDE_CODE_SESSION_NAME" to name,
        "CLAUDE_CODE_AGENT" to Role.ORCHESTRATOR.id,
    )

    /**
     * argv процесса вкладки агента: шелл IDE, который снимет унаследованные маркеры и
     * запустит команду с флагами (см. [ShellDialect.argv]).
     *
     * Шелл — из настроек терминала IDE, а не из окружения процесса IDE: вкладку, в которой
     * разработчик набрал бы команду сам, IDE открыла бы именно им. Раньше диалект брали из
     * `ComSpec`, и в PowerShell уезжал синтаксис cmd.
     *
     * Роль — флагом `--agent`: через `CLAUDE_CODE_AGENT` она пишется в реестр, но не
     * применяется (проверено). Режим прав — флагом `--permission-mode`: `permissions.
     * defaultMode` из настроек проекта Claude Code игнорирует, а без режима агент встанет на
     * первом же запросе прав во вкладке, которую никто не читает.
     */
    internal fun launchArgv(role: Role): List<String> {
        val shellPath = Terminal.configuredShellPath(project) ?: ShellDialect.defaultShell()
        val dialect = ShellDialect.detect(shellPath)
        return dialect.argv(shellPath, dialect.unsetNames(inheritedMarkers()), commandWithFlags(role))
    }

    private fun commandWithFlags(role: Role): String {
        val roleFlag = " --agent ${RoleInstaller.agentName(role)}"
        val modeFlag = settings.permissionMode
            .trim()
            .takeIf { it.isNotEmpty() && it.all { ch -> ch.isLetter() } }
            ?.let { " --permission-mode $it" }
            .orEmpty()
        return settings.launchCommand + roleFlag + modeFlag
    }

    /**
     * Команда для ручного режима: разработчик выполняет её сам, поэтому окружение здесь
     * приходится вписывать в строку — API вкладки в этом сценарии не участвует.
     *
     * Порядок частей важен: сначала снять унаследованное, потом задать своё. Иначе
     * присваивания достанутся команде `unset`, а до `claude` не доедут.
     *
     * Форма присваиваний — POSIX: команда предназначена человеку, а он выполнит её в том
     * шелле, где ему удобно. Для полностью корректного ручного запуска есть
     * `scripts/spawn-agent.sh`.
     */
    internal fun manualCommand(
        role: Role,
        name: String,
        model: String,
        parent: Parent? = null,
    ): String {
        val shell = ShellDialect.detect(System.getenv("SHELL"))
        val env = agentEnv(role, name, model, parent)
            .entries.joinToString(" ") { (key, value) -> "$key='$value'" }
        return shell.unsetNames(inheritedMarkers()) + env + " " + commandWithFlags(role)
    }

    /**
     * Маркеры Claude Code, которые реально протекли в процесс IDE, — их и снимаем.
     *
     * Список имён здесь не зашит намеренно: он молча устарел бы, стоит Claude Code завести
     * новую переменную. Мы вместо этого смотрим на окружение самой IDE: агент наследует
     * именно его, значит вычистить надо ровно то, что там лежит.
     *
     * Зачем вообще: если IDE запущена из терминала, который сам живёт внутри сессии Claude
     * Code, маркеры доезжают до агента по цепочке процессов. `CLAUDE_CODE_CHILD_SESSION`
     * заставляет агента считать себя вложенным и не регистрироваться в реестре (снаружи это
     * выглядит как «процесс есть, а в ListAgents его нет»), а `CLAUDE_CODE_MESSAGING_SOCKET`
     * и `..._TOKEN` — это инбокс РОДИТЕЛЬСКОЙ сессии. `ANTHROPIC_API_KEY` молча уводит с
     * подписки на API-биллинг.
     */
    internal fun inheritedMarkers(): List<String> {
        val prefixes = buildList {
            if (settings.stripInheritedClaudeMarkers) add("CLAUDE")
            if (settings.stripApiKeys) add("ANTHROPIC_")
        }
        if (prefixes.isEmpty()) return emptyList()
        return System.getenv().keys
            .filter { key -> prefixes.any { key.startsWith(it) } }
            // Имя переменной, вставленное в командную строку, обязано быть безобидным.
            .filter { key -> key.all { it.isLetterOrDigit() || it == '_' } }
            .sorted()
    }

    /** Ждём, пока во вкладке поднимется шелл: до этого печатать бессмысленно. Для вкладки с шеллом. */
    private fun awaitTabRunning(handle: TabHandle): Boolean {
        val deadline = System.currentTimeMillis() + TAB_READY_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            if (runOnEdt { Terminal.isRunning(handle) }) return true
            Thread.sleep(POLL_INTERVAL_MS)
        }
        return false
    }

    private sealed interface Readiness {
        data class Ready(val record: SessionRecord) : Readiness
        data object Exited : Readiness
        data object Timeout : Readiness
    }

    /**
     * Ждём запись сессии в реестре — либо смерти процесса вкладки, что раньше.
     *
     * Появление записи означает, что claude поднялся и забиндил inbox-сокет, то есть готов
     * и к вводу, и к межсессионным сообщениям. Таймер вместо этого признака флакует: обёртка
     * может стартовать долго. Смерть процесса до регистрации — это ошибка запуска (команды
     * нет, обёртка упала), и ждать полный таймаут ради неё незачем.
     */
    private fun awaitSession(handle: TabHandle): Readiness {
        val deadline = System.currentTimeMillis() + settings.readyTimeoutSeconds * 1000L
        while (System.currentTimeMillis() < deadline) {
            sessionInTab(handle)?.let { return Readiness.Ready(it) }
            val exited = runOnEdt { Terminal.isTerminated(handle) || !Terminal.isOpen(project, handle) }
            if (exited) {
                // Запись могла появиться в последний момент: агент поднялся и сразу вышел.
                return sessionInTab(handle)?.let { Readiness.Ready(it) } ?: Readiness.Exited
            }
            Thread.sleep(POLL_INTERVAL_MS)
        }
        return Readiness.Timeout
    }

    /**
     * Запись реестра сессии, которая живёт в процессе вкладки (сама или потомком обёртки).
     *
     * По процессу, а не по имени: имя не уникально, и запись чужой сессии с тем же именем,
     * появившаяся во время спавна, стала бы «нашим агентом» — со всеми его сообщениями.
     */
    private fun sessionInTab(handle: TabHandle): SessionRecord? {
        val tabPid = runOnEdt { Terminal.process(handle) }?.pid ?: return null
        return SessionRegistry.all().firstOrNull { record -> tabPid in ancestorsOf(record.pid.toLong()) }
    }

    private fun ancestorsOf(pid: Long): Set<Long> {
        val result = LinkedHashSet<Long>()
        var handle = runCatching { ProcessHandle.of(pid).orElse(null) }.getOrNull()
        result.add(pid)
        var depth = 0
        while (handle != null && depth < MAX_ANCESTOR_DEPTH) {
            handle = runCatching { handle!!.parent().orElse(null) }.getOrNull()
            handle?.let { result.add(it.pid()) }
            depth++
        }
        return result
    }

    /**
     * Ждём, пока во вкладке не останется живого процесса: ни самой сессии, ни её потомков.
     *
     * Признак основной — состояние сессии вкладки. Дерево процессов по pid — второй:
     * агент мог оставить после себя живого потомка, и тогда платформа спросит подтверждение
     * даже при мёртвой сессии. Неизвестный pid (null) не считаем живым — решает тогда
     * состояние сессии.
     */
    private fun awaitTabDead(handle: TabHandle): Boolean {
        val deadline = System.currentTimeMillis() + tabDeadTimeoutMs
        while (System.currentTimeMillis() < deadline) {
            val dead = runOnEdt { Terminal.isTerminated(handle) } &&
                Terminal.isProcessTreeAlive(handle) != true
            if (dead) return true
            Thread.sleep(POLL_INTERVAL_MS)
        }
        log.warn("MetaJetCore: во вкладке '${handle.name}' остался живой процесс после /exit")
        return false
    }

    /** Вкладка агента закрывается сама вслед за процессом — но не мгновенно. */
    private fun awaitTabClosed(handle: TabHandle): Boolean {
        val deadline = System.currentTimeMillis() + TAB_CLOSE_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            if (!runOnEdt { Terminal.isOpen(project, handle) }) return true
            Thread.sleep(POLL_INTERVAL_MS)
        }
        return false
    }

    /** Ждём, пока запись процесса [pid] уйдёт из реестра. По pid: имя могло достаться чужому. */
    private fun awaitSessionGone(pid: Long) {
        val deadline = System.currentTimeMillis() + EXIT_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            if (SessionRegistry.all().none { it.pid.toLong() == pid }) return
            Thread.sleep(POLL_INTERVAL_MS)
        }
        log.warn("MetaJetCore: сессия процесса $pid осталась в реестре после /exit")
    }

    /**
     * Работа с терминалом обязана идти в EDT, а MCP-запросы приходят на своих потоках.
     * invokeAndWait, а не invokeLater: вызывающему нужен результат, чтобы решить, не пора
     * ли деградировать в ручной режим.
     */
    private fun <T> runOnEdt(block: () -> T): T {
        val app = ApplicationManager.getApplication()
        if (app.isDispatchThread) return block()
        var result: T? = null
        var failure: Throwable? = null
        app.invokeAndWait {
            try {
                result = block()
            } catch (e: Throwable) {
                failure = e
            }
        }
        failure?.let {
            log.warn("MetaJetCore: операция в EDT упала", it)
            throw it
        }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    private companion object {
        val BACKSLASH: Char = 92.toChar()

        /** Длина, по которой имя родителя режет приёмник; режем сами, чтобы совпадало. */
        const val MAX_PARENT_NAME = 64

        const val POLL_INTERVAL_MS = 250L

        /** Будильник ждёт десятки минут: опрос раз в секунду, состав группы — раз в 5 с. */
        const val WAKE_POLL_MS = 1_000L

        /** Сколько тишины в ленте при непустой очереди считать застреванием. */
        const val STUCK_AFTER_MS = 60_000L
        const val WAKE_MEMBERS_EVERY = 5

        /** Обёртка пользователя может стоять между шеллом вкладки и `claude` в несколько слоёв. */
        const val MAX_ANCESTOR_DEPTH = 6
        const val TEAM_FILE = "team.json"
        const val EXIT_TIMEOUT_MS = 15_000L
        const val TAB_READY_TIMEOUT_MS = 20_000L
        const val TAB_CLOSE_TIMEOUT_MS = 3_000L
        const val KILL_GRACE_MS = 3_000L

        /** Задача по умолчанию: без первого сообщения сессия Codex не создаётся. */
        const val CODEX_IDLE_TASK = "Задач пока нет. Ответь одной строкой: STATUS: DONE"

        const val ENV_TASK = "MJC_TASK"
        const val ENV_TRUST = "MJC_CODEX_TRUST"
        const val ENV_MODEL = "MJC_MODEL"
        const val ENV_THREAD = "MJC_THREAD"
        const val ENV_MESSAGE = "MJC_MESSAGE"
        const val ENV_ROLE_PROMPT = "MJC_ROLE_PROMPT"
        const val ENV_B24_EVENTS = "MJC_B24_EVENTS"
        const val ENV_B24_INPUT = "MJC_B24_INPUT"

        const val B24_CLEAR = "/clear"

        /** CLI опрашивает input раз в 500 мс; после `/clear` выжидаем с запасом. */
        const val B24_CLEAR_HOLD_MS = 1_500L
        const val OUTBOX_PUMP_MS = 1_000L

        const val DELIVERY_TIMEOUT_MS = 30_000L
        const val MAILBOX_JOURNAL = "mailbox.jsonl"

        /** `agentKey` Claude Code в списке агентов терминала IDE — для иконки вкладки. */
        const val CLAUDE_AGENT_KEY = "claude_code"

        /**
         * Хвост, которым `ListAgents` дописывает к имени сессии её ref: `имя [815818]`.
         *
         * Ref — шестнадцатеричный, длину не фиксируем: она может подрасти, когда одного
         * префикса перестанет хватать на различение.
         */
        val REF_SUFFIX = Regex("""\s*\[[0-9a-fA-F]{4,32}]${'$'}""")
    }
}
