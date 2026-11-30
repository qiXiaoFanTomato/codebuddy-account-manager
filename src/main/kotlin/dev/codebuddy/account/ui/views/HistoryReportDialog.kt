package dev.codebuddy.account.ui.views

import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.SearchTextField
import com.intellij.util.ui.JBUI
import dev.codebuddy.account.git.GitReportPrompt
import dev.codebuddy.account.history.HistoryActivity
import dev.codebuddy.account.history.HistoryReport
import dev.codebuddy.account.history.HistoryReportBuilder
import dev.codebuddy.account.history.ReportBucket
import dev.codebuddy.account.history.ReportDimension
import dev.codebuddy.account.history.ReportEntry
import dev.codebuddy.account.hotswap.CodeBuddyBridge
import dev.codebuddy.account.ui.components.AccountUiKit
import dev.codebuddy.account.ui.components.DialogTopBar
import dev.codebuddy.account.ui.components.FullWidthColumn
import dev.codebuddy.account.ui.components.FullWidthRow
import dev.codebuddy.account.ui.components.JellyButton
import dev.codebuddy.account.ui.components.JellyButtonVariant
import dev.codebuddy.account.ui.components.RoundedCard
import dev.codebuddy.account.ui.components.SegmentedTabs
import dev.codebuddy.account.ui.foundation.AccountTable
import dev.codebuddy.account.ui.foundation.AccountTableStyle
import dev.codebuddy.account.ui.tokens.AccountUiColors
import dev.codebuddy.account.ui.tokens.AccountUiRadius
import dev.codebuddy.account.ui.tokens.AccountUiType
import java.awt.*
import java.awt.datatransfer.StringSelection
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.RoundRectangle2D
import java.nio.file.Files
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.TemporalAdjusters
import javax.swing.*
import javax.swing.table.AbstractTableModel

/**
 * 对话日报 / 周报（按项目统计）。
 *
 * 数据只来自本机各账号的历史会话索引（Data/<uid>/.../history/<workspace>/index.json），
 * 报告区间按「会话最后一条消息时间」划分：
 *  - 今日日报：今天
 *  - 本周周报：本周一 ~ 今天
 *
 * 维度可切换（项目 / 账号 / 日期 / 时段 / 会话类型）；
 * 「用 CodeBuddy 生成」只把区间与 git 命令写成短提示词复制到剪贴板并打开对话窗口，
 * 提交记录与本人身份都由 CodeBuddy 从 git log 输出自行判定，无需填写身份或路径，
 * 不搬运提交数据，避免大量变更文件把粘贴内容撑到截断。
 */
class HistoryReportDialog(
    private val project: Project,
    private val accountLabels: Map<String, String>,
) : DialogWrapper(project) {

    private val rangeTabs = AccountUiKit.segmented(listOf("今日日报", "本周周报"), 0) { onRangeChanged() }
    private val dimCombo = JComboBox<ReportDimension>()
    private val refreshBtn: JComponent =
        AccountUiKit.button("重新统计", JellyButtonVariant.SECONDARY, null, "重新扫描本机历史会话") { reload(forceScan = true) }
    private val genBtn: JComponent = AccountUiKit.button(
        "用 CodeBuddy 生成", JellyButtonVariant.PRIMARY, null,
        "复制短指令到剪贴板，由 CodeBuddy 自行读取 git 提交记录并区分本人 / 他人提交",
    ) { generateInCodeBuddy() }
    private val copyBtn: JComponent =
        AccountUiKit.button("复制 Markdown", JellyButtonVariant.SECONDARY, null, "复制当前报告") { copyMarkdown() }
    private val statusLabel = JBLabel("准备中…")
    private val titleLabel = JBLabel("")
    private val searchField = SearchTextField(false)
    private val kpiPanel = JPanel(GridLayout(1, 5, JBUI.scale(6), 0)).apply { isOpaque = false }
    private val bucketPanel = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        // 左侧维度分布是纸面卡片，必须自己铺底：透明会透出深色主题的 viewport
        isOpaque = true
        background = AccountUiColors.cardBg
        border = JBUI.Borders.empty(8, 10)
    }
    private val tableModel = DetailTableModel()
    private val table = AccountTable(tableModel)
    private lateinit var topBar: DialogTopBar

    private var report: HistoryReport? = null

    /** 左侧维度条当前选中的分组（再次点击同项取消），用于筛选右侧明细 */
    private var selectedBucket: String? = null

    /** 左侧时间快捷筛选：today / yesterday / week，null 表示不限 */
    private var quickRange: String? = null

    /** 时间快捷筛选按钮（今天 / 昨天 / 本周） */
    private val quickBtns = LinkedHashMap<String, JToggleButton>()

    /** 每次统计递增，丢弃过期结果 */
    private var buildSeq = 0

    init {
        title = "CodeBuddy 对话日报 / 周报"
        setSize(1060, 720)

        titleLabel.font = titleLabel.font.deriveFont(Font.BOLD, AccountUiType.scaled(15))
        titleLabel.foreground = AccountUiColors.textPrimary
        titleLabel.toolTipText = "会话按最后一条消息的时间归入当天；周报为本周一至今天"
        statusLabel.foreground = AccountUiColors.textMuted
        statusLabel.font = statusLabel.font.deriveFont(Font.PLAIN, AccountUiType.label)

        // 维度下拉：标签走 ReportDimension.label，配色统一浅色纸面
        AccountUiKit.styleCombo(dimCombo) { (it as? ReportDimension)?.label ?: "" }
        dimCombo.addActionListener {
            // 换维度后旧的分组键失效，清掉筛选
            selectedBucket = null
            render(report)
        }

        // 左侧时间快捷筛选
        for ((key, label) in listOf("today" to "今天", "yesterday" to "昨天", "week" to "本周")) {
            val btn = JToggleButton(label, false)
            btn.isFocusPainted = false
            btn.toolTipText = "按「$label」筛选右侧明细"
            btn.addActionListener {
                quickRange = if (quickRange == key) null else key
                render(report)
            }
            quickBtns[key] = btn
        }

        // 明细搜索：会话名 / 项目 / 账号 / 类型
        searchField.textEditor.document.addDocumentListener(object : javax.swing.event.DocumentListener {
            override fun insertUpdate(e: javax.swing.event.DocumentEvent?) = render(report)
            override fun removeUpdate(e: javax.swing.event.DocumentEvent?) = render(report)
            override fun changedUpdate(e: javax.swing.event.DocumentEvent?) = render(report)
        })


        init()
        onRangeChanged()
    }

    override fun createCenterPanel(): JComponent {
        val root = JPanel(BorderLayout())
        root.background = AccountUiColors.panelBg

        // ---------- 顶部：区间 / 维度 / 概览 ----------
        val controlRow = JPanel(BorderLayout(JBUI.scale(8), 0))
        controlRow.isOpaque = false
        val left = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply { isOpaque = false }
        left.add(rangeTabs)
        left.add(Box.createHorizontalStrut(JBUI.scale(6)))
        left.add(JBLabel("维度").apply { foreground = AccountUiColors.textSecondary })
        left.add(dimCombo)
        left.add(refreshBtn)
        controlRow.add(left, BorderLayout.WEST)
        val right = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(6), 0)).apply { isOpaque = false }
        right.add(genBtn)
        right.add(copyBtn)
        controlRow.add(right, BorderLayout.EAST)

        val top = AccountUiKit.dialogTopBar("CodeBuddy 对话日报 / 周报", "", controlRow)
        topBar = top

        val kpiWrap = JPanel(BorderLayout()).apply {
            isOpaque = false
            border = JBUI.Borders.empty(8, 12)
            add(kpiPanel, BorderLayout.CENTER)
        }

        val topBox = JPanel()
        topBox.layout = BoxLayout(topBox, BoxLayout.Y_AXIS)
        topBox.background = AccountUiColors.panelBg
        topBox.add(top)
        topBox.add(kpiWrap)

        // ---------- 中部：维度分布 + 明细表 ----------
        table.fillsViewportHeight = true
        table.autoResizeMode = JTable.AUTO_RESIZE_LAST_COLUMN
        table.tableHeader.reorderingAllowed = false
        AccountTableStyle.apply(table, intArrayOf(300, 150, 120, 90, 70))
        table.toolTipText = "双击「项目」列可在资源管理器中打开项目目录"
        // 双击「项目」列打开对应项目目录
        table.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount != 2 || !SwingUtilities.isLeftMouseButton(e)) return
                if (table.columnAtPoint(e.point) != PROJECT_COLUMN) return
                val row = table.rowAtPoint(e.point)
                if (row < 0) return
                val path = tableModel.rowAt(row)?.projectPath ?: return
                openProjectDir(path)
            }
        })

        val bucketScroll = AccountUiKit.styleScroll(JBScrollPane(bucketPanel), AccountUiColors.cardBg).apply {
            horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
            preferredSize = Dimension(JBUI.scale(360), 0)
        }
        // 左侧：时间快捷筛选 + 维度分布（条目可点击筛选明细）
        val leftPanel = JPanel(BorderLayout()).apply {
            isOpaque = false
            preferredSize = Dimension(JBUI.scale(360), 0)
        }
        val quickRow = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), 0)).apply {
            isOpaque = false
            border = JBUI.Borders.empty(6, 8)
        }
        quickRow.add(JBLabel("时间").apply {
            font = font.deriveFont(Font.PLAIN, AccountUiType.caption)
            foreground = AccountUiColors.textMuted
        })
        quickBtns.values.forEach { quickRow.add(it) }
        leftPanel.add(quickRow, BorderLayout.NORTH)
        leftPanel.add(bucketScroll, BorderLayout.CENTER)

        val body = JPanel(BorderLayout(JBUI.scale(10), 0))
        body.background = AccountUiColors.panelBg
        body.border = JBUI.Borders.empty(8, 10)
        body.add(leftPanel, BorderLayout.WEST)
        val searchRow = JPanel(BorderLayout()).apply {
            isOpaque = false
            border = JBUI.Borders.emptyBottom(6)
            add(searchField, BorderLayout.CENTER)
        }
        val rightPane = JPanel(BorderLayout()).apply { isOpaque = false }
        rightPane.add(searchRow, BorderLayout.NORTH)
        rightPane.add(
            AccountUiKit.styleScroll(JBScrollPane(table), AccountUiColors.cardBg),
            BorderLayout.CENTER,
        )
        body.add(rightPane, BorderLayout.CENTER)

        root.add(topBox, BorderLayout.NORTH)
        root.add(body, BorderLayout.CENTER)
        return root
    }

    override fun createActions(): Array<Action> = arrayOf(cancelAction)

    override fun getPreferredFocusedComponent(): JComponent = table

    // ---------------------------------------------------------------
    // 数据
    // ---------------------------------------------------------------

    /** 是否日报（否则为周报） */
    private fun isDaily(): Boolean = rangeTabs.selectedIndex() == 0

    /** 维度筛选用的天数：日报 1 天，周报按本周一到今天实际跨度 */
    private fun days(): Int = range().let { (s, e) -> (s.until(e).days + 1).coerceAtLeast(1) }

    /** 日报：今天；周报：本周一 ~ 今天 */
    private fun range(): Pair<LocalDate, LocalDate> {
        val end = LocalDate.now()
        if (isDaily()) return end to end
        val monday = end.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        return monday to end
    }

    private fun onRangeChanged() {
        val dims = ReportDimension.forRange(days())
        dimCombo.removeAllItems()
        dims.forEach { dimCombo.addItem(it) }
        dimCombo.selectedItem = ReportDimension.PROJECT
        // 区间变了，之前的筛选不再适用
        selectedBucket = null
        quickRange = null
        reload(forceScan = false)
    }

    private fun reload(forceScan: Boolean) {
        if (!forceScan && HistoryActivity.hasData()) {
            buildAsync()
            return
        }
        statusLabel.text = "正在扫描历史对话…"
        HistoryActivity.ensureFresh(force = forceScan) {
            if (project.isDisposed) return@ensureFresh
            buildAsync()
        }
    }

    /** 在后台统计消息条数并生成报告 */
    private fun buildAsync() {
        val (start, end) = range()
        val reportTitle = if (isDaily()) "今日日报" else "本周周报"
        val conversations = HistoryActivity.state().conversations
        val seq = ++buildSeq

        statusLabel.text = "正在统计消息条数…"
        refreshBtn.isEnabled = false

        ApplicationManager.getApplication().executeOnPooledThread {
            var failure: String? = null
            val built = try {
                HistoryReportBuilder.build(conversations, accountLabels, start, end, reportTitle)
            } catch (t: Throwable) {
                failure = t.message ?: t.javaClass.simpleName
                null
            }
            post {
                if (seq != buildSeq) return@post
                refreshBtn.isEnabled = true
                if (built == null) {
                    statusLabel.text = "统计失败：${failure ?: "未知错误"}"
                    return@post
                }
                report = built
                selectedBucket = null
                quickRange = null
                render(built)
            }
        }
    }

    // ---------------------------------------------------------------
    // 渲染
    // ---------------------------------------------------------------

    private fun render(r: HistoryReport?) {
        if (r == null) return
        val dim = dimCombo.selectedItem as? ReportDimension ?: ReportDimension.ACCOUNT

        titleLabel.text = "${r.title} · ${r.rangeLabel}"
        if (::topBar.isInitialized) {
            topBar.update(titleLabel.text, statusLabel.text)
        }
        kpiPanel.removeAll()
        kpiPanel.add(miniKpi("会话", "${r.conversationCount} 个", AccountUiColors.accent))
        kpiPanel.add(miniKpi("消息", "${r.totalMessages} 条", AccountUiColors.success))
        kpiPanel.add(miniKpi("活跃项目", "${r.projectCount} 个", AccountUiColors.warning))
        kpiPanel.add(miniKpi("活跃账号", "${r.accountCount} 个", AccountUiColors.textPrimary))
        kpiPanel.add(miniKpi("活跃天数", "${r.activeDays} 天", AccountUiColors.textMuted))
        kpiPanel.revalidate()
        kpiPanel.repaint()

        bucketPanel.removeAll()
        val buckets = r.buckets(dim)
        // 时间快捷筛选按钮的选中态
        quickBtns.forEach { (key, btn) -> btn.isSelected = quickRange == key }
        val activeFilters = buildList {
            quickRange?.let { add(quickRangeLabel(it)) }
            selectedBucket?.let { add(it) }
        }
        if (activeFilters.isNotEmpty()) {
            bucketPanel.add(ActionLink("清除筛选（${activeFilters.joinToString(" / ")}）") {
                selectedBucket = null
                quickRange = null
                render(report)
            })
            bucketPanel.add(Box.createVerticalStrut(JBUI.scale(4)))
        }
        if (buckets.isEmpty()) {
            bucketPanel.add(JBLabel("该区间没有历史对话").apply {
                font = font.deriveFont(Font.PLAIN, AccountUiType.label)
                foreground = AccountUiColors.textFaint
                alignmentX = Component.LEFT_ALIGNMENT
                border = JBUI.Borders.empty(12, 2)
            })
        } else {
            val max = buckets.maxOf { it.conversations }.coerceAtLeast(1)
            // 按项目维度时项目名可点击：在资源管理器中打开该项目目录
            val projectPaths = if (dim == ReportDimension.PROJECT) {
                r.projectGroups.associate { it.project to it.path }
            } else {
                emptyMap()
            }
            for (b in buckets) {
                bucketPanel.add(bucketRow(b, max, b.label == selectedBucket, projectPaths[b.label]))
                bucketPanel.add(Box.createVerticalStrut(JBUI.scale(6)))
            }
        }
        bucketPanel.add(Box.createVerticalGlue())
        bucketPanel.revalidate()
        bucketPanel.repaint()

        val rows = filteredEntries(r, dim)
        tableModel.setRows(rows)
        val scanError = HistoryActivity.state().error
        val kw = searchField.text.trim()
        statusLabel.text = buildString {
            append("共扫描 ${HistoryActivity.state().conversations.size} 个会话")
            if (scanError != null) append("　|　$scanError")
            if (kw.isNotEmpty()) append("　|　搜索「$kw」命中 ${rows.size} 个")
            if (activeFilters.isNotEmpty()) {
                append("　|　筛选 ${activeFilters.joinToString(" / ")}，明细 ${rows.size} 个")
            }
        }
    }

    private fun quickRangeLabel(key: String): String = when (key) {
        "today" -> "今天"
        "yesterday" -> "昨天"
        "week" -> "本周"
        else -> key
    }

    /** 按搜索关键字 + 维度条目 + 时间快捷筛选过滤明细 */
    private fun filteredEntries(r: HistoryReport, dim: ReportDimension): List<ReportEntry> {
        var rows = r.entries
        val sel = selectedBucket
        if (sel != null) {
            rows = rows.filter { r.groupKeyOf(it, dim) == sel }
        }
        val quick = quickRange
        if (quick != null) {
            val today = LocalDate.now()
            val monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
            rows = rows.filter { e ->
                val d = e.anchor?.toLocalDate() ?: return@filter false
                when (quick) {
                    "today" -> d == today
                    "yesterday" -> d == today.minusDays(1)
                    "week" -> !d.isBefore(monday) && !d.isAfter(today)
                    else -> true
                }
            }
        }
        val kw = searchField.text.trim()
        if (kw.isNotEmpty()) {
            rows = rows.filter { e ->
                e.name.contains(kw, true) || e.project.contains(kw, true) ||
                    e.account.contains(kw, true) || e.type.contains(kw, true)
            }
        }
        return rows
    }

    /** 当前生效的报告（应用了左侧筛选），用于导出与生成提示词 */
    private fun currentReport(): HistoryReport? {
        val r = report ?: return null
        val dim = dimCombo.selectedItem as? ReportDimension ?: return r
        val rows = filteredEntries(r, dim)
        return if (rows.size == r.entries.size) r else r.copy(entries = rows)
    }

    private fun miniKpi(title: String, value: String, color: Color): JComponent =
        object : RoundedCard(
            AccountUiColors.cardBg, AccountUiColors.border, AccountUiRadius.inner, elevated = true
        ) {
            init {
                border = JBUI.Borders.empty(8, 10)
                add(JLabel(title).apply {
                    font = font.deriveFont(Font.PLAIN, AccountUiType.caption)
                    foreground = AccountUiColors.textMuted
                    alignmentX = Component.LEFT_ALIGNMENT
                })
                add(Box.createVerticalStrut(JBUI.scale(2)))
                add(JLabel(value).apply {
                    font = font.deriveFont(Font.BOLD, AccountUiType.number)
                    foreground = color
                    alignmentX = Component.LEFT_ALIGNMENT
                })
            }
        }

    private fun bucketRow(b: ReportBucket, max: Int, selected: Boolean, projectPath: String?): JComponent {
        val row = FullWidthColumn()
        if (selected) {
            row.isOpaque = true
            row.background = AccountUiColors.accentSoft
        }
        val head = FullWidthRow(BorderLayout(JBUI.scale(8), 0))
        // 有项目目录时项目名是链接：点名字开目录，点行的其它区域仍是筛选
        val nameLabel: JComponent = if (projectPath != null) {
            ActionLink(b.label) { openProjectDir(projectPath) }.apply {
                toolTipText = "点击在资源管理器中打开项目目录：$projectPath"
            }
        } else {
            JLabel(b.label).apply {
                font = font.deriveFont(Font.PLAIN, AccountUiType.label)
                foreground = if (selected) AccountUiColors.accent else AccountUiColors.textPrimary
            }
        }
        head.add(nameLabel, BorderLayout.WEST)
        head.add(JLabel(b.detail()).apply {
            font = font.deriveFont(Font.PLAIN, AccountUiType.caption)
            foreground = AccountUiColors.textMuted
            horizontalAlignment = SwingConstants.RIGHT
        }, BorderLayout.EAST)

        val barWrap = JPanel(BorderLayout()).apply {
            isOpaque = false
            border = JBUI.Borders.emptyTop(3)
            add(RatioBar(b.conversations.toDouble() / max), BorderLayout.CENTER)
        }

        row.add(head)
        row.add(barWrap)

        // 整行可点：点击即按该分组筛选右侧明细，再次点击同项取消
        row.cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        row.toolTipText = if (selected) "已按「${b.label}」筛选，点击取消" else "点击筛选「${b.label}」的会话明细"
        row.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (!SwingUtilities.isLeftMouseButton(e)) return
                selectedBucket = if (selectedBucket == b.label) null else b.label
                render(report)
            }
        })
        return row
    }

    // ---------------------------------------------------------------
    // 操作
    // ---------------------------------------------------------------

    /** 在系统文件管理器中打开项目目录 */
    private fun openProjectDir(path: String) {
        val dir = try {
            java.nio.file.Path.of(path)
        } catch (_: Exception) {
            null
        }
        if (dir == null || !Files.isDirectory(dir)) {
            statusLabel.text = "项目目录不存在：$path"
            return
        }
        try {
            Desktop.getDesktop().open(dir.toFile())
        } catch (e: Exception) {
            statusLabel.text = "无法打开项目目录：${e.message}"
        }
    }

    /**
     * 把「让 CodeBuddy 自行读取 git 提交记录」的指令复制到剪贴板并打开对话窗口。
     *
     * 提示词只含区间与 git 命令，提交数据与本人身份都由 CodeBuddy 执行 git log 后自行判定，
     * 避免大量变更文件撑爆剪贴板内容。
     * CodeBuddy 未对外提供「携带提示词发起会话」的 action，也没有可注入输入框的接口，
     * 因此只能把用户带到对话窗口由用户粘贴发送。
     * 本窗口是模态的，会挡住 IDE 操作，所以先关窗再开窗。
     */
    private fun generateInCodeBuddy() {
        val r = currentReport() ?: run {
            statusLabel.text = "还没有可生成的报告"
            return
        }
        val (start, end) = range()
        val kind = if (isDaily()) "今日工作日报" else "本周工作周报"
        // 当前项目交给 CodeBuddy 会话的工作目录，只有报告里的其它项目目录才写进提示词
        val dirs = r.projectGroups.mapNotNull { it.path }
        val prompt = GitReportPrompt.build(kind, start, end, project.basePath, dirs)
        Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(prompt), null)

        close(CANCEL_EXIT_CODE)
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            val opened = CodeBuddyBridge.openChatWindow(project)
            val message = if (opened) {
                "已复制生成指令并打开 CodeBuddy 对话窗口，粘贴（Ctrl+V）发送后由 CodeBuddy 自行读取 git 提交记录生成${r.title}"
            } else {
                "已复制生成指令，请打开 CodeBuddy 对话窗口粘贴发送（未找到 CodeBuddy 侧边栏）"
            }
            dev.codebuddy.account.pet.PetNotifier.success("CodeBuddy 日报 / 周报", message, project)
        }
    }

    private fun copyMarkdown() {
        val r = currentReport() ?: run {
            statusLabel.text = "还没有可复制的报告"
            return
        }
        val dim = dimCombo.selectedItem as? ReportDimension ?: ReportDimension.ACCOUNT
        val text = r.toMarkdown(dim)
        Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)
        statusLabel.text = "已复制 ${r.title}（${dim.label}）到剪贴板" +
            if (selectedBucket != null) "，含筛选「$selectedBucket」" else ""
    }

    private fun post(action: () -> Unit) {
        ApplicationManager.getApplication().invokeLater({ action() }, ModalityState.any())
    }

    // ---------------------------------------------------------------
    // 组件
    // ---------------------------------------------------------------

    /** 维度分布用的细进度条（与额度进度条语义色无关，固定用品牌色） */
    private class RatioBar(private val ratio: Double) : JComponent() {

        init {
            isOpaque = false
            preferredSize = Dimension(0, JBUI.scale(6))
            minimumSize = Dimension(0, JBUI.scale(6))
        }

        override fun getMaximumSize(): Dimension = Dimension(Int.MAX_VALUE, JBUI.scale(6))

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                val h = height.toFloat()
                val w = width.toFloat()
                if (h <= 0f || w <= 0f) return
                val r = h.toInt()
                g2.color = AccountUiColors.barTrack
                g2.fillRoundRect(0, 0, w.toInt(), h.toInt(), r, r)
                val clamped = ratio.coerceIn(0.0, 1.0)
                if (clamped <= 0.0) return
                val fw = (w * clamped).toInt().coerceIn(1, w.toInt())
                g2.color = AccountUiColors.accent
                g2.fill(RoundRectangle2D.Float(0f, 0f, fw.toFloat(), h, h, h))
            } finally {
                g2.dispose()
            }
        }
    }

    private class DetailTableModel : AbstractTableModel() {

        private var rows: List<ReportEntry> = emptyList()

        fun setRows(list: List<ReportEntry>) {
            rows = list
            fireTableDataChanged()
        }

        fun rowAt(index: Int): ReportEntry? = rows.getOrNull(index)

        override fun getRowCount(): Int = rows.size

        override fun getColumnCount(): Int = COLUMNS.size

        override fun getColumnName(column: Int): String = COLUMNS[column]

        override fun getValueAt(row: Int, column: Int): Any {
            val e = rows[row]
            return when (column) {
                0 -> e.name.ifBlank { "(未命名)" }
                1 -> e.project
                2 -> e.account
                3 -> e.type.ifBlank { "-" }
                4 -> e.messages.toString()
                else -> e.anchor?.format(HistoryReport.MINUTE_FMT) ?: "-"
            }
        }
    }

    companion object {
        private val COLUMNS = arrayOf("会话", "项目", "账号", "类型", "消息", "最近活跃")

        /** 「项目」列下标 */
        private const val PROJECT_COLUMN = 1

        /** 与 AccountPanel 共用的通知组（plugin.xml 中注册） */
        private const val NOTIFICATION_GROUP = "CodeBuddy Account Manager"

        fun show(project: Project, accountLabels: Map<String, String>) {
            HistoryReportDialog(project, accountLabels).show()
        }
    }
}
