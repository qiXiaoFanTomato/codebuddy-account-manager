package dev.codebuddy.account.hotswap

import com.intellij.ide.plugins.IdeaPluginDescriptor
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.extensions.PluginId
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindowManager
import java.util.Hashtable



/**
 * 与 CodeBuddy 主插件（id=com.tencent.cloud.codingcopilot）的热切换桥。
 *
 * 实测依据（4.12.41911495）：
 *  - CodeBuddy 用自定义 PersistentStateComponent
 *    `com.tencent.code.intel.apibridge.extension.mainthread.secretstate.SecretStorage`
 *    保存账号凭据，内存表是 `SecretTable extends Hashtable<String,String>`；
 *    Node 侧通过 `MainThreadSecretState`（GET/SET/DELETE_PASSWORD）访问该表。
 *  - `secret-storage.xml` 是该 component 的持久化文件（key = 凭据条目名）。
 *  - `com.tencent.code.intel.action.ResetPluginStatusAction` → `NodeProjectService.reset()`：
 *    释放旧 NodeRunner 并重建，即重启 CodeBuddy 的 Node 侧进程，不影响 IDEA 本身。
 *
 * 因此「不重启 IDE 切号」= 改内存表 + 触发 ResetPluginStatusAction。
 * 全部走反射，CodeBuddy 未安装或版本变更时安全降级为 false。
 */
object CodeBuddyBridge {

    private val log = logger<CodeBuddyBridge>()

    private const val PLUGIN_ID = "com.tencent.cloud.codingcopilot"

    private const val SECRET_STORAGE_CLASS =
        "com.tencent.code.intel.apibridge.extension.mainthread.secretstate.SecretStorage"

    private const val RESET_ACTION_ID = "com.tencent.code.intel.action.ResetPluginStatusAction"

    /** CodeBuddy 侧边栏（对话 webview）的 ToolWindow id */
    private const val CHAT_TOOL_WINDOW_ID = "com.tencent.code.intel.extension.WebviewBrowser"

    /** 动作触发来源标识 */
    private const val ACTION_PLACE = "CodeBuddyAccountManager"

    /**
     * 取插件描述符的反射入口。
     *
     * 拿别的插件的类加载器没有公开 API：`PluginManagerCore.getPlugin(PluginId)`
     * 与 2024.3 之后的新入口 `PluginManager.getPlugin(PluginId)` 都被标为 `@ApiStatus.Internal`。
     * 这里改用反射调用（签名多年未变），拿不到就返回 null，热切换自动降级为重启生效。
     */
    private val pluginDescriptorGetter: java.lang.reflect.Method? by lazy {
        try {
            Class.forName("com.intellij.ide.plugins.PluginManagerCore")
                .getMethod("getPlugin", PluginId::class.java)
        } catch (e: Exception) {
            log.warn("找不到 PluginManagerCore.getPlugin，热切换不可用", e)
            null
        }
    }

    /** CodeBuddy 插件类加载器；未安装返回 null */
    fun pluginClassLoader(): ClassLoader? = try {
        val getter = pluginDescriptorGetter ?: return null
        val descriptor = getter.invoke(null, PluginId.getId(PLUGIN_ID)) as? IdeaPluginDescriptor
        descriptor?.pluginClassLoader
    } catch (e: Exception) {
        log.warn("获取 CodeBuddy 插件类加载器失败", e)
        null
    }

    /** 是否可用热切换（CodeBuddy 已安装且类可解析） */
    fun isAvailable(): Boolean {
        val cl = pluginClassLoader() ?: return false
        return try {
            Class.forName(SECRET_STORAGE_CLASS, false, cl)
            true
        } catch (_: Exception) {
            false
        }
    }

    /** 写入 CodeBuddy 内存凭据表 */
    fun setInMemorySecret(key: String, value: String): Boolean {
        val cl = pluginClassLoader() ?: return false
        return try {
            val cls = Class.forName(SECRET_STORAGE_CLASS, true, cl)
            val instance = cls.getMethod("getInstance").invoke(null) ?: return false
            val scores = cls.getMethod("getScores").invoke(instance) ?: return false
            @Suppress("UNCHECKED_CAST")
            val table = scores as Hashtable<String, String>
            table[key] = value
            true
        } catch (e: Exception) {
            log.warn("写入 CodeBuddy 内存凭据失败", e)
            false
        }
    }

    /** 读回 CodeBuddy 内存凭据（校验用） */
    fun getInMemorySecret(key: String): String? {
        val cl = pluginClassLoader() ?: return null
        return try {
            val cls = Class.forName(SECRET_STORAGE_CLASS, true, cl)
            val instance = cls.getMethod("getInstance").invoke(null) ?: return null
            val scores = cls.getMethod("getScores").invoke(instance) as? Hashtable<*, *> ?: return null
            scores[key] as? String
        } catch (e: Exception) {
            log.warn("读取 CodeBuddy 内存凭据失败", e)
            null
        }
    }

    /**
     * 打开 CodeBuddy 对话侧边栏。
     *
     * CodeBuddy 未注册可携带提示词的 action，只能把用户带到对话窗口，
     * 提示词由调用方复制到剪贴板后由用户粘贴发送。
     */
    fun openChatWindow(project: Project): Boolean {
        return try {
            val window = ToolWindowManager.getInstance(project).getToolWindow(CHAT_TOOL_WINDOW_ID)
                ?: run {
                    log.warn("未找到 CodeBuddy 对话窗口: $CHAT_TOOL_WINDOW_ID")
                    return false
                }
            window.show()
            window.activate(null)
            true
        } catch (e: Exception) {
            log.warn("打开 CodeBuddy 对话窗口失败", e)
            false
        }
    }

    /**
     * 重启 CodeBuddy 的 Node 侧进程（等价于其 Settings 里的「Reset Plugin Status」）。
     * 调用后 CodeBuddy 会重新初始化并重新读取凭据。
     *
     * 动作触发会经过平台 `beforeActionPerformed` 回调（内部访问 FocusManager），
     * 必须在 EDT 上执行；本方法可被任意线程调用，内部自行切到 EDT 同步等待。
     */
    fun restartAgent(project: Project): Boolean {
        return try {
            val action = ActionManager.getInstance().getAction(RESET_ACTION_ID)
            if (action == null) {
                log.warn("未找到 CodeBuddy 重置动作: $RESET_ACTION_ID")
                return false
            }
            // 走平台公开的 action 执行入口：直接调 action.actionPerformed 属于 OverrideOnly，
            // createFromAnAction / getSimpleContext 在 2024.3 起被标记为待移除
            val context = SimpleDataContext.builder()
                .add(CommonDataKeys.PROJECT, project)
                .build()
            val app = ApplicationManager.getApplication()
            if (app.isDispatchThread) {
                ActionUtil.invokeAction(action, context, ACTION_PLACE, null, null)
            } else {
                app.invokeAndWait {
                    ActionUtil.invokeAction(action, context, ACTION_PLACE, null, null)
                }
            }
            true
        } catch (e: Exception) {
            log.warn("重启 CodeBuddy 内核失败", e)
            false
        }
    }
}
