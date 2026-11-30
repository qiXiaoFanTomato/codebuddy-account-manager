package dev.codebuddy.account.pet

import com.intellij.openapi.project.Project
import dev.codebuddy.account.hotswap.CodeBuddyBridge

/**
 * 触发 CodeBuddy 自己的动作（只动 CodeBuddy，不重启 IDE）。
 *
 * CodeBuddy 有一个「重置插件状态」（`reset_plugin_status`）动作，反编译确认它的实现是
 * `NodeProjectService.reset()`：`setAllowAutoRestart(false)` → 释放旧 `NodeRunner` →
 * 新建并拉起 Node 侧进程 → `WebviewBrowser.resetWebview()`。
 * 也就是 CodeBuddy 在 IDE 里"自己重启"了一下，IDE 进程和别的插件都不受影响。
 */
object CodeBuddyActions {

    /**
     * 重置 CodeBuddy 状态：Node 服务重启 + 聊天面板重载，**不含任何重启 IDE 的路径**。
     *
     * 只走平台公开的动作执行入口 [CodeBuddyBridge.restartAgent]（`ActionUtil.invokeAction`）。
     * 此前还有一条 `createFromAnAction + update + actionPerformed` 的后备分支：
     * 它直接调用 `AnAction.update` / `actionPerformed`，两者都是 OverrideOnly（客户端不应调用），
     * 且在 CodeBuddy 4.12.43685444 上会被 update 判成 disabled 后静默失败，已删除。
     *
     * 返回 false 表示没能把动作跑起来（id 变了 / 插件没装 / 动作不可用），
     * 调用方只做提示，不再退回重启 IDE。
     */
    fun resetNodeService(project: Project): Boolean {
        if (project.isDisposed) return false
        return CodeBuddyBridge.restartAgent(project)
    }
}
