package dev.codebuddy.account.pet

import com.google.gson.JsonParser
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * hook 配置识别回归测试。
 *
 * 2026-12-01 出过一次真实事故：`containsMarker` 只在外层分组里找 marker，
 * 而真实配置里 `command` 在内层 `hooks` 数组里 → 一律判 false →
 * 界面把「已安装」显示成「未安装」，主人差点重复安装。
 */
class CodeBuddyHookInstallerTest {

    private fun group(json: String): com.google.gson.JsonObject =
        JsonParser.parseString(json).asJsonObject

    @Test
    fun `嵌套分组里的桌宠 hook 能认出来`() {
        val g = group(
            """
            {
              "matcher": "Bash|Write",
              "hooks": [
                {
                  "type": "command",
                  "command": "node \"C:/Users/qfang/.codebuddy/codebuddy-pet/approve-hook.mjs\" PreToolUse",
                  "description": "codebuddy-pet/approve-hook.mjs",
                  "timeout": 90
                }
              ]
            }
            """.trimIndent()
        )
        assertTrue(CodeBuddyHookInstaller.hasMarker(g))
    }

    @Test
    fun `扁平结构里的桌宠 hook 能认出来`() {
        val g = group(
            """
            {
              "type": "command",
              "command": "node \"C:/Users/qfang/.codebuddy/codebuddy-pet/approve-hook.mjs\" PreToolUse"
            }
            """.trimIndent()
        )
        assertTrue(CodeBuddyHookInstaller.hasMarker(g))
    }

    @Test
    fun `别人的 hook 不算桌宠装的`() {
        val g = group(
            """
            {
              "matcher": "Bash",
              "hooks": [
                { "type": "command", "command": "node \"C:/other/tool/guard.mjs\" PreToolUse" }
              ]
            }
            """.trimIndent()
        )
        assertFalse(CodeBuddyHookInstaller.hasMarker(g))
    }

    @Test
    fun `空分组不算`() {
        assertFalse(CodeBuddyHookInstaller.hasMarker(group("{}")))
    }
}
