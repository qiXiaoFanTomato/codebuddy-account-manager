package dev.codebuddy.account.pet

import com.intellij.openapi.diagnostic.logger
import java.awt.Component
import java.awt.Container
import java.awt.Dialog
import java.awt.Frame
import java.awt.Window
import javax.swing.AbstractButton
import javax.swing.JLabel
import javax.swing.Timer
import javax.swing.text.JTextComponent

/**
 * 宿主原生确认框探测器（同进程兜底 + 代点）。
 *
 * 宿主的 `[SafetyRule]` 在 `TerminalExecutor` 内部独立判定，hook 根本没被调用
 * （日志原文 `Safety rule triggered despite hook presence` / `fromHook: undefined`），
 * 所以 hook 气泡不会弹；这条命令既进不了 hook 通道，也进不了 hookFallback。
 *
 * 那个框是本进程的 Swing 组件（聊天面板走 JCEF，确认框走 Swing），形态可能是 `Dialog`，
 * 也可能是 popup 用的 `JWindow`，所以扫的是「除 `Frame` 外的全部显示中窗口」：
 * 认出来先提醒，危险档位不是「一直问」时再自己点一次「运行」。
 * 必须在**每个 IDE 进程**各跑一份——框弹在哪个进程，只有那个进程点得到。
 */
object HostConfirmWatcher {

    private val log = logger<HostConfirmWatcher>()

    /** 命中特征：宿主原生框的标题或正文 */
    private val HINTS = listOf("包含危险命令", "是否仍要运行")

    /** 代点白名单：只点同意这一侧；跳过 / 拒绝 / 取消永不点 */
    private val APPROVE =
        Regex("^(运行|允许|允许一次|同意|确认|继续|执行|Run|Allow|Yes|Continue)\$", RegexOption.IGNORE_CASE)

    /** 反向词：文本里带这些的按钮一律不点（防止白名单误命中「取消运行」之类） */
    private val REJECT = Regex("跳过|拒绝|取消|Skip|Deny|Cancel", RegexOption.IGNORE_CASE)

    /** 结构化识别：同意侧按钮文案（不依赖整句匹配） */
    private val APPROVE_HINT = Regex("运行|允许|同意|继续|执行|Run|Allow|Yes|Continue", RegexOption.IGNORE_CASE)

    /** 结构化识别：拒绝侧按钮文案 */
    private val REJECT_HINT = Regex("跳过|拒绝|取消|Skip|Deny|Cancel", RegexOption.IGNORE_CASE)

    /** 轮询间隔：只在 EDT 里扫对话框，1 秒足够且开销可忽略 */
    private const val INTERVAL_MS = 1_000

    /** 组件树扫描深度与文本长度上限：只认对话框，不碰 IDE 主窗口的巨型内容树 */
    private const val MAX_DEPTH = 5
    private const val MAX_TEXT = 400

    private var timer: Timer? = null

    /** 当前这一张框是否已经提醒过（框消失后复位） */
    private var notified = false

    /** 这张框第一次被认出的时刻：超时放行以它为起点 */
    private var seenAt = 0L

    /** 这张框是否已经代点过，避免每秒重复点 */
    private var approved = false

    fun start() {
        if (timer != null) return
        val t = Timer(INTERVAL_MS) { scan() }
        t.isRepeats = true
        t.start()
        timer = t
        reset()
    }

    fun stop() {
        timer?.stop()
        timer = null
        reset()
    }

    /** 探测是否在跑（自检用） */
    fun isRunning(): Boolean = timer != null

    /**
     * 自检报告：当前进程里所有可见的非主窗口（类型 / 标题 / 按钮）。
     *
     * 用来确认宿主那个「运行 / 跳过 / 拒绝」到底是不是 Swing 窗口——
     * 账本里 `source=dialog` 一条都没有，就是因为不知道它长什么样、住在哪棵窗口树里。
     */
    fun scanReport(): String {
        val lines = ArrayList<String>()
        for (w in Window.getWindows()) {
            if (!w.isShowing) continue
            if (w is Frame) continue
            val buttons = buttonTexts(w)
            lines.add("${w.javaClass.simpleName}｜${titleOf(w).take(40)}｜${buttons.joinToString("/")}")
        }
        return if (lines.isEmpty()) "（本进程没有可见的弹出窗口）" else lines.joinToString("\n")
    }

    private fun reset() {
        notified = false
        seenAt = 0L
        approved = false
    }

    private fun scan() {
        val hit = try {
            findDialog()
        } catch (e: Exception) {
            log.warn("扫描宿主确认框失败", e)
            null
        }
        if (hit == null) {
            // 框没了：收起提醒卡（只收自己弹的那张，别的卡由各自通道收）
            if (notified) {
                reset()
                PetService.getInstance().dismissManualNotice()
            }
            return
        }
        val now = System.currentTimeMillis()
        if (seenAt == 0L) seenAt = now
        if (!notified) {
            notified = true
            // 命中时把真实层类型写进日志：容忍「扫描范围放宽后到底认到了什么」这件事可查
            log.info(
                "命中宿主确认控件: class=${hit.window.javaClass.name} " +
                    "title=${titleOf(hit.window)} size=${hit.window.width}x${hit.window.height}",
            )
            try {
                CbEventCenter.onHostDialogConfirm(hit.text)
            } catch (e: Exception) {
                log.warn("宿主确认框提醒失败", e)
            }
        }
        tryApprove(hit, now)
    }

    /**
     * 按危险档位代点：ASK 一直等主人；ASK_THEN_ALLOW 到 [PetSettings.cbApprovalTimeoutSeconds] 后点；
     * AUTO 立即点。找到按钮才点——JCEF 内联卡没有 Swing 按钮，只能继续提醒。
     */
    private fun tryApprove(hit: DialogHit, now: Long) {
        if (approved) return
        val settings = PetSettings.getInstance()
        // 动作统一问 [ConfirmBroker]：多条通道对同一条确认必须是一个口径，
        // 免得这个框说「不点」、页面那边又到点替主人点了
        val decision = ConfirmBroker.latestPending()
        val clickAt: Long = if (decision != null) {
            when (decision.action) {
                ConfirmBroker.Action.NONE -> return
                ConfirmBroker.Action.CLICK_NOW -> now
                ConfirmBroker.Action.CLICK_AT_DEADLINE -> decision.deadline
            }
        } else {
            // 没有任何通道上报过这条（探测先于上报）：按危险档位兜底
            when (settings.cbApprovalDanger) {
                CbDangerPolicy.ASK -> return
                CbDangerPolicy.AUTO -> now
                CbDangerPolicy.ASK_THEN_ALLOW -> seenAt + settings.cbApprovalTimeoutSeconds * 1000L
            }
        }
        if (now < clickAt) return
        val button = try {
            findApproveButton(hit.window)
        } catch (e: Exception) {
            log.warn("查找宿主确认框按钮失败", e)
            null
        } ?: return
        approved = true
        try {
            CbEventCenter.onHostDialogAutoApprove(hit.text)
            button.doClick()
        } catch (e: Exception) {
            log.warn("代点宿主确认框失败", e)
        }
    }

    private class DialogHit(val window: Window, val text: String)

    /** 只有 `Frame` / `Dialog` 带标题，其它 `Window`（popup 用的 `JWindow`）没有，统一走这里 */
    private fun titleOf(w: Window): String = when (w) {
        is Frame -> w.title.orEmpty()
        is Dialog -> w.title.orEmpty()
        else -> ""
    }

    /**
     * 找宿主确认控件。
     *
     * 只认 `Dialog` 会漏：IDE 的三选一列表是 popup（`JWindow` / `HeavyWeightWindow`），
     * 不是 `Dialog` 子类，实测账本里 `source=dialog` 长期为 0 就是这个原因。
     * 这里改成「除 `Frame` 外的所有显示中窗口」——`Frame` 是 IDE 主窗口与编辑器窗口，
     * 内容树极大且不可能是确认框，扫它只会拖慢 EDT。
     */
    private fun findDialog(): DialogHit? {
        for (w in Window.getWindows()) {
            if (!w.isShowing) continue
            if (w is Frame) continue
            val title = titleOf(w)
            if (HINTS.any { title.contains(it) }) return DialogHit(w, title)
            val body = StringBuilder()
            collect(w, body, 0)
            val text = body.toString()
            if (HINTS.any { text.contains(it) }) return DialogHit(w, text.take(200))
            // 文案没命中就按结构认：同一层里同时有「同意侧」与「拒绝侧」按钮，
            // 就是宿主的三选一框。宿主改文案时这条兜底仍然有效
            val buttons = buttonTexts(w)
            if (buttons.any { APPROVE_HINT.containsMatchIn(it) } &&
                buttons.any { REJECT_HINT.containsMatchIn(it) }
            ) {
                return DialogHit(w, buttons.joinToString(" / ").take(200))
            }
            diagnose(w, text)
        }
        return null
    }

    /** 收集窗口里的按钮文案（最多 8 个，够判断三选一即可） */
    private fun buttonTexts(root: Container): List<String> {
        val buttons = ArrayList<AbstractButton>(8)
        collectButtons(root, buttons, 0)
        return buttons.map { it.text.orEmpty().trim().replace("&", "") }.filter { it.isNotEmpty() }
    }

    /** 取证：已经记录过的「窗口类名 + 标题」不再重复记 */
    private val diagSeen = HashSet<String>()
    private var diagCount = 0
    private var diagResetAt = 0L

    /**
     * 没命中 [HINTS]、但内容看着就是宿主三选一（同时出现「跳过」与「拒绝」）时记一条诊断。
     *
     * 目的是拿到宿主真实层类型（`JBPopup` 的 `HeavyWeightWindow` / `JDialog` / JCEF 内联卡）
     * 与按钮文本，避免凭猜测改匹配条件。只看不点，同一窗口最多记一次，每分钟上限 5 条。
     */
    private fun diagnose(w: Window, text: String) {
        if (!(text.contains("跳过") && text.contains("拒绝"))) return
        val key = w.javaClass.name + '|' + titleOf(w)
        if (!diagSeen.add(key)) return
        val now = System.currentTimeMillis()
        if (now - diagResetAt > 60_000) {
            diagResetAt = now
            diagCount = 0
        }
        if (diagCount >= 5) return
        diagCount++
        val buttons = StringBuilder()
        val list = ArrayList<AbstractButton>(8)
        collectButtons(w, list, 0)
        for (b in list) buttons.append('[').append(b.text.orEmpty().trim()).append(']')
        log.info(
            "宿主疑似确认控件未命中 HINTS: class=${w.javaClass.name} title=${titleOf(w)} " +
                "size=${w.width}x${w.height} buttons=$buttons text=${text.take(160)}",
        )
    }

    /** 只在命中的那个框里找「运行 / 允许」按钮，找到第一个可用即返回 */
    private fun findApproveButton(root: Container): AbstractButton? {
        val buttons = ArrayList<AbstractButton>(4)
        collectButtons(root, buttons, 0)
        return buttons.firstOrNull { b ->
            val text = b.text.orEmpty().trim().replace("&", "")
            b.isShowing && b.isEnabled && APPROVE.matches(text) && !REJECT.containsMatchIn(text)
        }
    }

    private fun collectButtons(c: Component?, out: MutableList<AbstractButton>, depth: Int) {
        if (c == null || depth > MAX_DEPTH || out.size >= 8) return
        if (c is AbstractButton) out.add(c)
        if (c is Container) {
            val children = c.components ?: return
            for (child in children) collectButtons(child, out, depth + 1)
        }
    }

    private fun collect(c: Component?, out: StringBuilder, depth: Int) {
        if (c == null || depth > MAX_DEPTH || out.length > MAX_TEXT) return
        when (c) {
            is JLabel -> out.append(c.text.orEmpty()).append('\n')
            is AbstractButton -> out.append(c.text.orEmpty()).append('\n')
            is JTextComponent -> out.append(c.text.orEmpty()).append('\n')
            else -> Unit
        }
        if (c is Container) {
            val children = c.components ?: return
            for (child in children) collect(child, out, depth + 1)
        }
    }
}
