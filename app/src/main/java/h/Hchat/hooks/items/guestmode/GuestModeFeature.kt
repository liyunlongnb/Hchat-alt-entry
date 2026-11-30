package h.Hchat.hooks.items.guestmode

import h.Hchat.hooks.core.BaseFeature
import h.Hchat.hooks.core.FeatureContext

/**
 * 访客模式功能入口。
 *
 * 开启后仅白名单内的联系人与群聊可见、可收发消息；其余会话从首页隐藏，
 * 打开时被锁定，入站消息被拦截。适用于把手机临时交给他人使用的场景。
 */
class GuestModeFeature : BaseFeature() {
    override fun featureId(): String = ID

    override fun name(): String = "访客模式"

    override fun onFeatureInit(context: FeatureContext) {
        registerSettingsProvider(GuestModeSettingsProvider())
    }

    override fun onFeatureInstall(context: FeatureContext) {
        GuestModeRuntime.install(context)
    }

    override fun onConfigChanged(context: FeatureContext, key: String?) {
        // 开关 / 首页隐藏 / 白名单变化时，强制首页重新查询，让过滤立即生效。
        if (key == null ||
            key == GuestModeSettings.KEY_ENABLE ||
            key == GuestModeSettings.KEY_HIDE_HOME ||
            key == GuestModeSettings.KEY_WHITELIST
        ) {
            GuestModeRuntime.refreshHome()
        }
    }

    override fun onFeatureDestroy(context: FeatureContext) {
        GuestModeRuntime.destroy()
    }

    companion object {
        const val ID = "guest_mode"
    }
}
