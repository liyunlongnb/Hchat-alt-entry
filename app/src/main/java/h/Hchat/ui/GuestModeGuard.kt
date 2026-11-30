package h.Hchat.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.ContextWrapper
import android.text.InputType
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import h.Hchat.hooks.items.guestmode.GuestModeSettings

/**
 * 访客模式进入密码守卫。
 *
 * 访客模式开启且设置了密码时，进入 Hchat 设置页前必须先输入正确密码，
 * 防止访客把访客模式关掉或修改白名单。
 */
object GuestModeGuard {
    /** 进入 Hchat 设置页前的校验：未设密码直接放行，设了密码先弹框验证。 */
    @JvmStatic
    fun requireUnlock(context: Context, onUnlocked: () -> Unit) {
        val settings = GuestModeSettings(context)
        if (!settings.requiresPassword()) {
            onUnlocked()
            return
        }
        val activity = resolveActivity(context)
        if (activity == null || activity.isFinishing) {
            return
        }
        showPasswordDialog(activity, settings, onUnlocked)
    }

    /** 在访客模式设置页里设置 / 修改 / 清除进入密码。 */
    @JvmStatic
    fun showSetPasswordDialog(context: Context, hasPassword: Boolean, onSave: (String) -> Unit) {
        val activity = resolveActivity(context) ?: return
        if (activity.isFinishing) return
        val input = buildInput(
            activity,
            if (hasPassword) "输入新密码（留空清除）" else "设置进入密码"
        )
        AlertDialog.Builder(activity)
            .setTitle("进入密码")
            .setMessage("访客模式下进入 Hchat 设置页需要输入此密码；留空表示清除密码。")
            .setView(wrapInput(activity, input))
            .setPositiveButton("保存") { _, _ -> onSave(input.text.toString()) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun resolveActivity(context: Context): Activity? {
        var ctx: Context? = context
        var depth = 0
        while (ctx is ContextWrapper && depth < 16) {
            if (ctx is Activity) return ctx
            ctx = ctx.baseContext
            depth++
        }
        return ctx as? Activity
    }

    private fun buildInput(activity: Activity, hintText: String): EditText =
        EditText(activity).apply {
            hint = hintText
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine()
        }

    private fun wrapInput(activity: Activity, input: EditText): FrameLayout {
        val density = activity.resources.displayMetrics.density
        val pad = (24 * density).toInt()
        return FrameLayout(activity).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(
                input,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }
    }

    private fun showPasswordDialog(
        activity: Activity,
        settings: GuestModeSettings,
        onUnlocked: () -> Unit
    ) {
        val input = buildInput(activity, "请输入进入密码")
        AlertDialog.Builder(activity)
            .setTitle("访客模式")
            .setMessage("请输入进入密码")
            .setView(wrapInput(activity, input))
            .setPositiveButton("确定") { _, _ ->
                if (settings.verifyPassword(input.text.toString())) {
                    onUnlocked()
                } else {
                    Toast.makeText(activity, "密码错误", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("取消", null)
            .setCancelable(true)
            .show()
    }
}
