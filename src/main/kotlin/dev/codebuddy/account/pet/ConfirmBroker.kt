package dev.codebuddy.account.pet

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.diagnostic.logger
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.time.LocalDate

/**
 * 确认待办的**唯一裁决点**（Broker）。
 *
 * ## 为什么需要它
 *
 * 一条命令要过四道门才轮得到桌宠说话：
 *  - [PetService] 的 hook 回调（能拿到命令原文，但改不了宿主的 `needConfirm`）；
 *  - [CbWebObserver] 的页面注入（能点聊天面板里的卡，看不到命令原文）；
 *  - [HostConfirmWatcher] 的原生框探测（能点 Swing 框，得框在同一个进程里）；
 *  - [CodeBuddyWatcher] 的日志通道（能认出危险命令，但宿主日志会整段断写）。
 *
 * 四道门过去各判各的、各自计时，于是出现 2026-11-30 那次实测：hook 判「宿主安全规则必拦」就让位，
 * 页面通道 45 秒后才补点，宿主日志正好断写——主人只看到「桌宠不代点」，命令一直挂着。
 *
 * ## 它做什么
 *
 * 1. **单一裁决**：任何通道发现「有一条确认在等」都上报 [report]，由 [decideAction] 按统一口径
 *    算出动作（立即点 / 到点再点 / 不点）。提示文案也只从这里出，避免各通道说法互相矛盾。
 * 2. **统一截止时刻**：裁决里带一个**绝对**截止时刻（毫秒），写进共享文件
 *    `~/.codebuddy/codebuddy-pet/confirm-state.json`。这样「在另一个 IDE 进程里渲染的那张卡」
 *    读到的是同一个时刻，计时不再各算各的（多开时每个进程都有一套本地计时，差几十秒很正常）。
 * 3. **闭环与可观测**：谁真的点了由执行通道回执（[markClicked]）；到点仍没人点，
 *    [sweep] 记成「漏掉」（[missedToday]），看板能看出今天有多少条确认没被处理。
 *
 * ## 边界
 *
 * - 扣费确认永远不代点（红线）。
 * - 静默模式下红线是否放过看主人自己的开关。
 * - Broker 只做裁决与记账，**不弹提示**；提示统一走 [CbEventCenter] / [PetService]。
 */
object ConfirmBroker {

    private val log = logger<ConfirmBroker>()

    private val gson = GsonBuilder().disableHtmlEscaping().create()

    /** 裁决出的动作 */
    enum class Action {
        /** 不代点：等主人自己点 */
        NONE,

        /** 立即代点 */
        CLICK_NOW,

        /** 到截止时刻代点一次 */
        CLICK_AT_DEADLINE,
    }

    /** 通道：既是上报来源，也是最后动手的那一方 */
    enum class Channel(val id: String, val label: String) {
        HOOK("hook", "桌宠弹窗"),
        PAGE("page", "页面代点"),
        DIALOG("dialog", "原生框"),
        LOG("log", "日志"),
        STATE("state", "状态对账"),
    }

    /** 一条「疑似确认」的上报 */
    data class Signal(
        val channel: Channel,
        val project: String = "",
        val workspace: String = "",
        val sessionId: String = "",
        val tool: String = "",
        val detail: String = "",
        val danger: Boolean = false,
        val credit: Boolean = false,
        /** 宿主 [SafetyRule] 必拦：hook 返回 allow 也豁免不了，只能由页面 / 原生框接手 */
        val hostSafety: Boolean = false,
        /** 风险类别名，写进账本便于排查 */
        val risk: String = "",
    )

    /** 裁决结果 */
    data class Decision(
        val id: String,
        val action: Action,
        val deadline: Long,
        val danger: Boolean,
        val credit: Boolean,
        /** 宿主 [SafetyRule] 必拦：hook 的 allow 豁免不了，只能由页面 / 原生框接手 */
        val hostSafety: Boolean,
        val project: String,
        val workspace: String,
        val what: String,
        val detectedAt: Long,
        /** 本次上报是否并入了已有条目（同一确认被多个通道认出来） */
        val merged: Boolean,
        /** 是否由本进程负责弹提示（跨进程上报时不弹，避免两个进程各弹一次） */
        val notify: Boolean,
    ) {
        /** 距离截止还有多少秒（<=0 表示已到点） */
        fun secondsLeft(now: Long = System.currentTimeMillis()): Long =
            ((deadline - now) / 1000L).coerceAtLeast(0L)

        /** 这次会不会有人替主人点 */
        val willClick: Boolean get() = action != Action.NONE
    }

    /** 今日统计 */
    data class Stats(val detected: Int, val clicked: Int, val missed: Int)

    // ------------------------------------------------------------------
    // 共享状态文件
    // ------------------------------------------------------------------

    private const val FILE_NAME = "confirm-state.json"
    private const val LOCK_NAME = "confirm-state.lock"

    /**
     * 合并窗口：同一个项目里、这么短时间内出现的确认视为同一条。
     *
     * hook 侧给的是命令原文（几百字），页面侧给的是卡片摘要（几十字），
     * 两边指纹必然不同，只能靠「同一项目 + 时间窗 + 摘要级文本」来认。
     */
    private const val MERGE_WINDOW_MS = 90_000L

    /** 摘要级文本长度上限：短于它的多半是卡片标题，不是命令原文 */
    private const val SUMMARY_MAX_CHARS = 40

    /** 条目最长保留时间：过了就当这条确认早就结束了 */
    private const val ENTRY_TTL_MS = 30 * 60_000L

    /** 到点后多久还没有回执，算「漏掉」 */
    private const val MISS_AFTER_DEADLINE_MS = 30_000L

    private data class Entry(
        val id: String,
        val action: String,
        val deadline: Long,
        val detectedAt: Long,
        val project: String,
        val workspace: String,
        val what: String,
        val danger: Boolean,
        val hostSafety: Boolean,
        val channel: String,
        val clicked: Boolean,
        val missed: Boolean,
    )

    private data class State(
        var day: String = LocalDate.now().toString(),
        var detected: Int = 0,
        var clicked: Int = 0,
        var missed: Int = 0,
        val entries: MutableList<Entry> = ArrayList(),
    )

    /** 内存副本：读多写少，读不到锁时用它兜底 */
    @Volatile
    private var cached: State = State()

    /** 内存副本的读取时刻：跨进程共享文件，缓存放太久会看不到别的进程写的截止时刻 */
    @Volatile
    private var cacheAt: Long = 0L

    /** 缓存有效期：够短能跟上别的进程写入，又不至于每次读都碰磁盘 */
    private const val CACHE_TTL_MS = 300L

    /**
     * 读当前状态：缓存过期就重新读盘。
     *
     * 共享文件是**跨进程**的（hook 回调在持宠进程，页面注入在弹框的那个进程），
     * 只读内存副本会看不到别的进程刚写下的截止时刻。
     */
    private fun currentState(): State {
        val now = System.currentTimeMillis()
        if (now - cacheAt <= CACHE_TTL_MS) return cached
        val fresh = loadState()
        cached = fresh
        cacheAt = now
        return fresh
    }

    private fun stateFile(): Path = CodeBuddyHookInstaller.dataDir().resolve(FILE_NAME)

    private fun lockFile(): Path = CodeBuddyHookInstaller.dataDir().resolve(LOCK_NAME)

    /**
     * 拿文件锁改共享状态。
     *
     * 多开 IDE 时两个进程会同时写，用 tryLock 抢不到就让调用方跳过这一轮
     * （宁可少记一次，也不能把状态写坏）。
     */
    private fun <T> withLock(block: (State) -> T): T? {
        val lock = lockFile()
        return try {
            Files.createDirectories(lock.parent)
            FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { ch ->
                val handle = ch.tryLock() ?: return null
                try {
                    val state = loadState()
                    val result = block(state)
                    saveState(state)
                    cached = state
                    cacheAt = System.currentTimeMillis()
                    result
                } finally {
                    handle.release()
                }
            }
        } catch (e: Exception) {
            log.info("确认状态文件读写失败: ${e.message}")
            null
        }
    }

    private fun loadState(): State {
        val file = stateFile()
        if (!Files.exists(file)) return State()
        return try {
            val text = String(Files.readAllBytes(file), StandardCharsets.UTF_8)
            val obj = JsonParser.parseString(text).takeIf { it.isJsonObject }?.asJsonObject ?: return State()
            val state = State()
            state.day = obj.str("day").ifBlank { LocalDate.now().toString() }
            state.detected = obj.int("detected") ?: 0
            state.clicked = obj.int("clicked") ?: 0
            state.missed = obj.int("missed") ?: 0
            val array = obj.get("entries")?.takeIf { it.isJsonArray }?.asJsonArray
            if (array != null) {
                for (el in array) {
                    if (!el.isJsonObject) continue
                    val o = el.asJsonObject
                    state.entries.add(
                        Entry(
                            id = o.str("id"),
                            action = o.str("action"),
                            deadline = o.long("deadline") ?: 0L,
                            detectedAt = o.long("detectedAt") ?: 0L,
                            project = o.str("project"),
                            workspace = o.str("workspace"),
                            what = o.str("what"),
                            danger = o.bool("danger"),
                            hostSafety = o.bool("hostSafety"),
                            channel = o.str("channel"),
                            clicked = o.bool("clicked"),
                            missed = o.bool("missed"),
                        )
                    )
                }
            }
            state
        } catch (e: Exception) {
            log.info("确认状态文件读取失败: ${e.message}")
            State()
        }
    }

    private fun saveState(state: State) {
        val file = stateFile()
        try {
            Files.createDirectories(file.parent)
            val obj = JsonObject().apply {
                addProperty("day", state.day)
                addProperty("detected", state.detected)
                addProperty("clicked", state.clicked)
                addProperty("missed", state.missed)
                val array = com.google.gson.JsonArray()
                for (e in state.entries) {
                    array.add(JsonObject().apply {
                        addProperty("id", e.id)
                        addProperty("action", e.action)
                        addProperty("deadline", e.deadline)
                        addProperty("detectedAt", e.detectedAt)
                        addProperty("project", e.project)
                        addProperty("workspace", e.workspace)
                        addProperty("what", e.what)
                        addProperty("danger", e.danger)
                        addProperty("hostSafety", e.hostSafety)
                        addProperty("channel", e.channel)
                        addProperty("clicked", e.clicked)
                        addProperty("missed", e.missed)
                    })
                }
                add("entries", array)
            }
            // 先写临时文件再替换：另一个进程读到半截 JSON 会把状态读坏
            val tmp = file.resolveSibling("$FILE_NAME.tmp")
            Files.write(tmp, gson.toJson(obj).toByteArray(StandardCharsets.UTF_8))
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: Exception) {
            log.info("确认状态文件写入失败: ${e.message}")
        }
    }

    // ------------------------------------------------------------------
    // 裁决
    // ------------------------------------------------------------------

    /**
     * 统一口径的动作判定。
     *
     * 与 [PetSettings] 的三组策略一一对应，危险档位只管危险类，普通档位只管普通类；
     * 扣费与静默红线另算。**不判断通道能不能点到**——那是执行通道的事，
     * 判不出来时宁可到点再点一次，也别让主人的命令一直挂着。
     */
    fun decideAction(danger: Boolean, credit: Boolean, settings: PetSettings): Action {
        if (credit) return Action.NONE
        if (settings.cbApprovalMode == CbApprovalMode.NONE) return Action.NONE
        if (SilentMode.isActive(settings)) {
            // 静默：红线（凭证 / 扣费）看主人是否勾了「放开红线」
            return if (!danger || settings.cbSilentAllowRedline) Action.CLICK_NOW else Action.NONE
        }
        return if (danger) {
            when (settings.cbApprovalDanger) {
                CbDangerPolicy.ASK -> Action.NONE
                CbDangerPolicy.AUTO -> Action.CLICK_NOW
                CbDangerPolicy.ASK_THEN_ALLOW -> Action.CLICK_AT_DEADLINE
            }
        } else {
            when (settings.cbApprovalNormal) {
                CbNormalPolicy.ASK -> Action.NONE
                CbNormalPolicy.ALLOW -> Action.CLICK_NOW
                CbNormalPolicy.ASK_THEN_ALLOW -> Action.CLICK_AT_DEADLINE
            }
        }
    }

    /**
     * 上报一条「疑似确认」，返回统一裁决。
     *
     * 同一确认被多个通道认出来时（例如 hook 认到命令原文、页面认到卡片摘要），
     * 会并入同一条目，保留最早的时刻作为计时起点。
     */
    fun report(signal: Signal): Decision {
        val settings = PetSettings.getInstance()
        val now = System.currentTimeMillis()
        val action = decideAction(signal.danger, signal.credit, settings)
        val owner = ownerKey(signal)
        var decision: Decision? = null
        withLock { state ->
            rollDay(state)
            state.entries.removeIf { now - it.detectedAt > ENTRY_TTL_MS }
            val target = findMergeTarget(state, signal, owner, now)
            if (target == null) {
                val id = fingerprint(signal, now)
                state.detected += 1
                state.entries.add(
                    Entry(
                        id = id,
                        action = action.name,
                        deadline = deadlineOf(action, now, settings),
                        detectedAt = now,
                        project = signal.project.take(60),
                        workspace = signal.workspace.take(80),
                        what = signal.detail.take(200),
                        danger = signal.danger,
                        hostSafety = signal.hostSafety,
                        channel = signal.channel.id,
                        clicked = false,
                        missed = false,
                    )
                )
                decision = toDecision(
                    id = id,
                    action = action,
                    deadline = deadlineOf(action, now, settings),
                    signal = signal,
                    detectedAt = now,
                    merged = false,
                )
            } else {
                // 并入已有条目：保留最早的计时起点，动作按当前设置重算一次
                val merged = target.copy(
                    action = action.name,
                    deadline = if (target.detectedAt > 0) deadlineOf(action, target.detectedAt, settings) else 0L,
                    danger = target.danger || signal.danger,
                    hostSafety = target.hostSafety || signal.hostSafety,
                    what = if (target.what.length >= signal.detail.length) target.what else signal.detail.take(200),
                    project = target.project.ifBlank { signal.project.take(60) },
                    workspace = target.workspace.ifBlank { signal.workspace.take(80) },
                )
                state.entries[state.entries.indexOf(target)] = merged
                decision = toDecision(
                    id = merged.id,
                    action = action,
                    deadline = merged.deadline,
                    signal = signal,
                    detectedAt = merged.detectedAt,
                    merged = true,
                )
            }
        }
        return decision ?: Decision(
            id = "",
            action = Action.NONE,
            deadline = 0L,
            danger = signal.danger,
            credit = signal.credit,
            hostSafety = signal.hostSafety,
            project = signal.project,
            workspace = signal.workspace,
            what = signal.detail,
            detectedAt = now,
            merged = false,
            notify = false,
        )
    }

    /** 到点再点时的绝对截止时刻：以「确认被认出的时刻」为起点，而不是「执行通道看到它的时刻」 */
    private fun deadlineOf(action: Action, since: Long, settings: PetSettings): Long =
        if (action == Action.CLICK_AT_DEADLINE) {
            since + settings.cbApprovalTimeoutSeconds * 1000L
        } else {
            0L
        }

    private fun ownerKey(signal: Signal): String =
        signal.workspace.trim().ifBlank { signal.project.trim() }

    /**
     * 找可以并入的条目。
     *
     * 只有「弱信号」（卡片摘要级）或「同一条命令原文」才并入：
     * 两条不同的并行命令原文都带着，谁先到谁是新条目，不会互相吞掉。
     */
    private fun findMergeTarget(
        state: State,
        signal: Signal,
        owner: String,
        now: Long,
    ): Entry? {
        if (owner.isEmpty()) return null
        val candidates = state.entries.filter {
            !it.clicked && !it.missed &&
                now - it.detectedAt <= MERGE_WINDOW_MS &&
                (it.workspace.takeIf { w -> w.isNotEmpty() } ?: it.project) == owner
        }
        if (candidates.isEmpty()) return null
        val summary = signal.detail.trim().length <= SUMMARY_MAX_CHARS
        return candidates.firstOrNull { entry ->
            if (summary) true
            else entry.what.isNotEmpty() && signal.detail.startsWith(entry.what.take(40))
        }
    }

    private fun fingerprint(signal: Signal, now: Long): String {
        val raw = "${signal.workspace}|${signal.project}|${signal.tool}|${signal.detail}|$now"
        return try {
            val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(StandardCharsets.UTF_8))
            digest.take(8).joinToString("") { "%02x".format(it) }
        } catch (_: Exception) {
            now.toString(16)
        }
    }

    private fun toDecision(
        id: String,
        action: Action,
        deadline: Long,
        signal: Signal,
        detectedAt: Long,
        merged: Boolean,
    ): Decision = Decision(
        id = id,
        action = action,
        deadline = deadline,
        danger = signal.danger,
        credit = signal.credit,
        hostSafety = signal.hostSafety,
        project = signal.project,
        workspace = signal.workspace,
        what = signal.detail,
        detectedAt = detectedAt,
        merged = merged,
        // 只有本进程负责弹提示：日志通道在持宠进程，页面 / 原生框通道在各自进程，
        // 同一件事只让一个进程出声，否则多开时桌宠会连着弹好几张卡
        notify = signal.channel == Channel.HOOK || signal.channel == Channel.LOG,
    )

    // ------------------------------------------------------------------
    // 查询与回执
    // ------------------------------------------------------------------

    /**
     * 当前还挂着的一条确认（按项目取；项目为空时取最近一条）。
     *
     * 执行通道（页面 / 原生框）靠它拿到统一的截止时刻，不再自己算 45 秒。
     */
    fun pendingFor(project: String = "", workspace: String = ""): Decision? {
        val now = System.currentTimeMillis()
        val key = workspace.trim().ifBlank { project.trim() }
        val state = currentState()
        val hit = state.entries
            .filter { !it.clicked && !it.missed && now - it.detectedAt <= ENTRY_TTL_MS }
            .filter { key.isEmpty() || (it.workspace.takeIf { w -> w.isNotEmpty() } ?: it.project) == key }
            .maxByOrNull { it.detectedAt }
            ?: return null
        return Decision(
            id = hit.id,
            action = runCatching { Action.valueOf(hit.action) }.getOrDefault(Action.NONE),
            deadline = hit.deadline,
            danger = hit.danger,
            credit = false,
            hostSafety = hit.hostSafety,
            project = hit.project,
            workspace = hit.workspace,
            what = hit.what,
            detectedAt = hit.detectedAt,
            merged = true,
            notify = false,
        )
    }

    /** 宿主原生框通道用：取最近一条还挂着的确认（它拿不到项目归属） */
    fun latestPending(): Decision? = pendingFor()

    /** 某条确认是否已经有人在处理（避免多个通道重复代点） */
    fun isHandled(id: String): Boolean {
        if (id.isEmpty()) return false
        val hit = currentState().entries.firstOrNull { it.id == id } ?: return false
        return hit.clicked || hit.missed
    }

    /** 执行通道真的点了：回执并计数 */
    fun markClicked(id: String) {
        if (id.isEmpty()) return
        withLock { state ->
            rollDay(state)
            val index = state.entries.indexOfFirst { it.id == id }
            if (index < 0) return@withLock
            val entry = state.entries[index]
            if (entry.clicked) return@withLock
            state.entries[index] = entry.copy(clicked = true)
            state.clicked += 1
        }
    }

    /**
     * 记一条「漏掉」：有确认在等，但没有任何通道把它点掉。
     *
     * 这是主人最该看到的数字——它直接回答「桌宠今天漏了几次」。
     */
    fun markMissed(id: String, reason: String): Boolean {
        if (id.isEmpty()) return false
        var marked = false
        withLock { state ->
            rollDay(state)
            val index = state.entries.indexOfFirst { it.id == id }
            if (index < 0) {
                state.missed += 1
                marked = true
                return@withLock
            }
            val entry = state.entries[index]
            if (entry.missed || entry.clicked) return@withLock
            state.entries[index] = entry.copy(missed = true)
            state.missed += 1
            marked = true
        }
        if (marked) log.info("确认漏掉：$reason")
        return marked
    }

    /**
     * 巡检：到点仍没人回执的确认算「漏掉」。
     *
     * 由页面通道的定时任务调用（每个进程都会跑），因此不依赖宿主日志。
     */
    fun sweep(): List<Decision> {
        val now = System.currentTimeMillis()
        val due = currentState().entries.filter {
            !it.clicked && !it.missed &&
                it.deadline in 1..now &&
                now - it.deadline > MISS_AFTER_DEADLINE_MS
        }
        if (due.isEmpty()) return emptyList()
        val out = ArrayList<Decision>()
        for (entry in due) {
            // 只认领到的那一条才提示：多个进程都会跑巡检，只有抢到的那一个出声
            if (!markMissed(entry.id, "到点后没有通道点掉：${entry.what.take(60)}")) continue
            out.add(
                Decision(
                    id = entry.id,
                    action = Action.NONE,
                    deadline = entry.deadline,
                    danger = entry.danger,
                    credit = false,
                    hostSafety = entry.hostSafety,
                    project = entry.project,
                    workspace = entry.workspace,
                    what = entry.what,
                    detectedAt = entry.detectedAt,
                    merged = true,
                    notify = false,
                )
            )
        }
        return out
    }

    /** 今日统计（跨进程共享同一份文件） */
    fun todayStats(): Stats {
        val state = currentState()
        return Stats(state.detected, state.clicked, state.missed)
    }

    /** 今日漏掉次数（看板用） */
    fun missedToday(): Int = todayStats().missed

    /** 今日被认出的确认次数（看板用） */
    fun detectedToday(): Int = todayStats().detected

    // ------------------------------------------------------------------

    private fun rollDay(state: State) {
        val today = LocalDate.now().toString()
        if (state.day == today) return
        state.day = today
        state.detected = 0
        state.clicked = 0
        state.missed = 0
        state.entries.clear()
    }

    private fun JsonObject.str(key: String): String =
        get(key)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()

    private fun JsonObject.int(key: String): Int? = try {
        get(key)?.takeIf { it.isJsonPrimitive }?.asInt
    } catch (_: Throwable) {
        null
    }

    private fun JsonObject.long(key: String): Long? = try {
        get(key)?.takeIf { it.isJsonPrimitive }?.asLong
    } catch (_: Throwable) {
        null
    }

    private fun JsonObject.bool(key: String): Boolean = try {
        get(key)?.takeIf { it.isJsonPrimitive }?.asBoolean == true
    } catch (_: Throwable) {
        false
    }
}
