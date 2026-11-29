package h.Hchat.hooks.items.guestmode

import android.content.Context
import android.content.SharedPreferences
import h.Hchat.preferences.HchatStorage

/**
 * 访客模式配置存储。
 *
 * 白名单以 "|" 分隔的 wxid 列表持久化在专用 SharedPreferences 中，
 * 与主设置页的全局开关解耦，避免和其它功能共享 Key。
 */
class GuestModeSettings(context: Context) {
    private val prefs: SharedPreferences = HchatStorage.preferences(context, PREFS_NAME)

    fun isEnabled(): Boolean = prefs.getBoolean(KEY_ENABLE, DEFAULT_ENABLE)

    fun lockEnabled(): Boolean = prefs.getBoolean(KEY_LOCK, DEFAULT_LOCK)

    fun hideHomeEnabled(): Boolean = prefs.getBoolean(KEY_HIDE_HOME, DEFAULT_HIDE_HOME)

    fun hideContactsEnabled(): Boolean = prefs.getBoolean(KEY_HIDE_CONTACTS, DEFAULT_HIDE_CONTACTS)

    fun blockMessagesEnabled(): Boolean = prefs.getBoolean(KEY_BLOCK_MESSAGES, DEFAULT_BLOCK_MESSAGES)

    fun whitelist(): Set<String> = parse(prefs.getString(KEY_WHITELIST, DEFAULT_WHITELIST))

    fun saveWhitelist(ids: Collection<String>) {
        val cleaned = ids.map { it.trim() }.filter { it.isNotBlank() }.toSortedSet()
        prefs.edit().putString(KEY_WHITELIST, cleaned.joinToString("|")).apply()
    }

    /**
     * 判断 wxid 是否命中白名单。
     *
     * 部分版本的群聊 wxid 以 "@im.chatroom" 结尾，而联系人选择器通常返回 "@chatroom"。
     * 这里做后缀归一化，避免同一群聊因后缀不同被漏判为非白名单。
     */
    fun isWhitelisted(wxId: String?): Boolean {
        if (wxId.isNullOrBlank()) return false
        val id = wxId.trim()
        val allowed = whitelist()
        if (allowed.isEmpty()) return false
        return id in allowed || alternateChatroomSuffix(id) in allowed
    }

    private fun alternateChatroomSuffix(wxId: String): String = when {
        wxId.endsWith("@im.chatroom") -> wxId.removeSuffix("@im.chatroom") + "@chatroom"
        wxId.endsWith("@chatroom") -> wxId.removeSuffix("@chatroom") + "@im.chatroom"
        else -> wxId
    }

    companion object {
        const val PREFS_NAME = "Hchat_guest_mode"

        const val KEY_ENABLE = "enable"
        const val KEY_LOCK = "lock"
        const val KEY_HIDE_HOME = "hide_home"
        const val KEY_HIDE_CONTACTS = "hide_contacts"
        const val KEY_BLOCK_MESSAGES = "block_messages"
        const val KEY_WHITELIST = "whitelist"

        const val DEFAULT_ENABLE = false
        const val DEFAULT_LOCK = true
        const val DEFAULT_HIDE_HOME = true
        const val DEFAULT_HIDE_CONTACTS = true
        const val DEFAULT_BLOCK_MESSAGES = true
        const val DEFAULT_WHITELIST = ""

        fun parse(raw: String?): Set<String> =
            raw.orEmpty().split('|').map { it.trim() }.filter { it.isNotBlank() }.toSet()
    }
}
