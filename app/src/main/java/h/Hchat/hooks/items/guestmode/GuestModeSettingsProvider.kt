package h.Hchat.hooks.items.guestmode

import h.Hchat.ui.FeatureSettingsProvider
import h.Hchat.ui.SimpleFeatureSettingsProvider

class GuestModeSettingsProvider : SimpleFeatureSettingsProvider(
    GuestModeFeature.ID,
    "访客模式",
    "只允许白名单联系人和群聊收发消息，其余会话隐藏并锁定",
    FeatureSettingsProvider.CATEGORY_PRACTICAL
)
