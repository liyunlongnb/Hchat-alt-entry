package h.Hchat.hooks.items.guestmode

import android.app.Activity
import android.content.ContentValues
import android.content.SharedPreferences
import android.database.Cursor
import android.database.MatrixCursor
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.callbacks.XCallback
import h.Hchat.dexkit.DexMethodCache
import h.Hchat.hooks.api.core.WeChatApis
import h.Hchat.hooks.core.DexInstallScheduler
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.preferences.HchatStorage
import h.Hchat.utils.HLog
import h.Hchat.utils.KavaReflector
import org.luckypray.dexkit.query.FindMethod
import org.luckypray.dexkit.query.matchers.MethodMatcher
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 访客模式运行时。
 *
 * 保护层：
 * 1. 锁 —— 非白名单会话的 ChattingUI 被直接关闭，无法查看聊天内容与历史记录，也无法在 UI 内发送。
 * 2. 断入站 —— 非白名单的入站消息在进入数据库前被拦截，不产生未读、不置顶会话。
 * 3. 断出站 —— 非白名单的发信构造函数被置空 talker，发信静默失败。
 * 4. 藏首页 —— 首页会话查询追加白名单过滤，非白名单会话从首页列表隐藏。
 * 5. 藏通讯录 —— 通讯录好友 WHERE 追加白名单过滤，非白名单联系人从通讯录隐藏。
 */
object GuestModeRuntime {
    private const val TAG = "[Hchat:GuestMode]"
    private const val ID = "guest_mode"
    private const val ID_MESSAGE_BLOCK = "guest_mode_message_block"
    private const val ID_OUTGOING_BLOCK = "guest_mode_outgoing_block"
    private const val ID_HOME_FILTER = "guest_mode_home_filter"
    private const val ID_CONTACT_FILTER = "guest_mode_contact_filter"

    private const val CHATTING_UI = "com.tencent.mm.ui.chatting.ChattingUI"
    private const val CHAT_USER_EXTRA = "Chat_User"

    private val main = Handler(Looper.getMainLooper())
    private val installed = AtomicBoolean(false)
    private var prefsListener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    private var prefsForListener: SharedPreferences? = null

    fun install(context: FeatureContext) {
        if (!installed.compareAndSet(false, true)) return
        installChatLock(context)
        installHomeRefresh(context)
        registerPrefsListener(context)
        DexInstallScheduler.schedule(
            ID_MESSAGE_BLOCK,
            "访客模式消息拦截",
            stage = DexInstallScheduler.Stage.WARMUP
        ) {
            installMessageBlock(context)
        }
        DexInstallScheduler.schedule(
            ID_OUTGOING_BLOCK,
            "访客模式出站拦截",
            stage = DexInstallScheduler.Stage.WARMUP
        ) {
            installOutgoingBlock(context)
        }
        DexInstallScheduler.schedule(
            ID_HOME_FILTER,
            "访客模式首页隐藏",
            stage = DexInstallScheduler.Stage.WARMUP
        ) {
            GuestModeHomeFilter.install(context) {
                val settings = GuestModeSettings(context.hostContext())
                if (settings.isEnabled() && settings.hideHomeEnabled()) settings.whitelist() else null
            }
        }
        DexInstallScheduler.schedule(
            ID_CONTACT_FILTER,
            "访客模式通讯录隐藏",
            stage = DexInstallScheduler.Stage.WARMUP
        ) {
            GuestModeContactFilter.install(context) {
                val settings = GuestModeSettings(context.hostContext())
                if (settings.isEnabled() && settings.hideContactsEnabled()) settings.whitelist() else null
            }
        }
    }

    fun destroy() {
        installed.set(false)
        GuestModeHomeFilter.reset()
        GuestModeContactFilter.reset()
        runCatching {
            prefsForListener?.unregisterOnSharedPreferenceChangeListener(prefsListener)
        }
        prefsListener = null
        prefsForListener = null
    }

    // 开关 / 首页隐藏 / 白名单变化时立即刷新首页（notifyConfigChanged 无调用方，用 SharedPreferences 监听兜底）
    private fun registerPrefsListener(context: FeatureContext) {
        runCatching {
            val prefs = HchatStorage.preferences(context.hostContext(), GuestModeSettings.PREFS_NAME)
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == GuestModeSettings.KEY_ENABLE ||
                    key == GuestModeSettings.KEY_HIDE_HOME ||
                    key == GuestModeSettings.KEY_WHITELIST
                ) {
                    main.postDelayed({ GuestModeHomeFilter.refreshHome() }, 60L)
                }
            }
            prefs.registerOnSharedPreferenceChangeListener(listener)
            prefsForListener = prefs
            prefsListener = listener
        }.onFailure { HLog.e("$TAG 注册访客模式配置监听失败", it) }
    }

    // ============ 锁：关闭非白名单聊天页 ============

    private fun installChatLock(context: FeatureContext) {
        val chattingClass = KavaReflector.loadClass(CHATTING_UI, context.hostClassLoader())
        if (chattingClass == null) {
            HLog.e("$TAG 未找到 $CHATTING_UI，聊天锁定不可用")
            return
        }
        val onCreate = KavaReflector.findDeclaredMethod(chattingClass, "onCreate", Bundle::class.java)
        if (onCreate == null) {
            HLog.e("$TAG 未找到 $CHATTING_UI.onCreate，聊天锁定不可用")
            return
        }
        runCatching {
            HookRegistry.get().hook(onCreate, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val activity = param.thisObject as? Activity ?: return
                    val settings = GuestModeSettings(context.hostContext())
                    if (!settings.isEnabled() || !settings.lockEnabled()) return
                    val talker = activity.intent?.getStringExtra(CHAT_USER_EXTRA)?.trim().orEmpty()
                    if (talker.isEmpty() || settings.isWhitelisted(talker)) return
                    HLog.e("$TAG 锁定非白名单会话: $talker")
                    main.post {
                        if (activity.isFinishing || activity.isDestroyed) return@post
                        Toast.makeText(context.hostContext(), "访客模式已锁定该聊天", Toast.LENGTH_SHORT).show()
                        activity.finish()
                    }
                }
            })
        }.onFailure {
            HLog.e("$TAG 安装聊天锁定 Hook 失败", it)
        }
    }

    // ============ 首页刷新：进入首页 / 开关变化时强制刷新会话列表 ============

    private fun installHomeRefresh(context: FeatureContext) {
        val launcherClass = KavaReflector.loadClass("com.tencent.mm.ui.LauncherUI", context.hostClassLoader())
        if (launcherClass == null) {
            HLog.e("$TAG 未找到 LauncherUI，首页自动刷新不可用")
            return
        }
        val onResume = KavaReflector.findDeclaredMethod(launcherClass, "onResume")
        if (onResume == null) {
            HLog.e("$TAG 未找到 LauncherUI.onResume，首页自动刷新不可用")
            return
        }
        runCatching {
            HookRegistry.get().hook(onResume, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val settings = GuestModeSettings(context.hostContext())
                    if (!settings.isEnabled()) return
                    main.postDelayed({ GuestModeHomeFilter.refreshHome() }, 80L)
                }
            })
        }.onFailure { HLog.e("$TAG 安装首页刷新 Hook 失败", it) }
    }

    fun refreshHome() {
        GuestModeHomeFilter.refreshHome()
    }

    // ============ 断：拦截非白名单入站消息 ============

    private fun installMessageBlock(context: FeatureContext): Boolean {
        val parser = WeChatApis.messageParser() ?: return false
        val classes = context.dexFinder().addMsgClasses
        if (classes.isNullOrEmpty()) return false

        var count = 0
        for (clazz in classes) {
            for (method in KavaReflector.declaredMethods(clazz)) {
                if (method.returnType != Void.TYPE) continue
                val addMsgArgIndexes = addMsgArgIndexes(method, parser)
                if (addMsgArgIndexes.isEmpty()) continue
                HookRegistry.get().hook(method, object : XC_MethodHook(XCallback.PRIORITY_HIGHEST) {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val args = param.args ?: return
                        val settings = GuestModeSettings(context.hostContext())
                        if (!settings.isEnabled() || !settings.blockMessagesEnabled()) return
                        val selfWxId = WeChatApis.account()?.selfWxId().orEmpty()
                        for (index in addMsgArgIndexes) {
                            val addMsg = args.getOrNull(index) ?: continue
                            val parsed = runCatching { parser.parseAddMsg(addMsg, selfWxId) }.getOrNull()
                                ?: continue
                            if (parsed.talker.isBlank()) continue
                            // 出站消息回写不拦截；只拦他人发来的非白名单会话。
                            if (selfWxId.isNotBlank() && parsed.sender == selfWxId) continue
                            if (settings.isWhitelisted(parsed.talker)) continue
                            HLog.e("$TAG 拦截非白名单入站消息 talker=${parsed.talker} sender=${parsed.sender}")
                            param.result = null
                            return
                        }
                    }
                })
                count++
            }
        }
        if (count == 0) logError("AddMsg 拦截入口未找到")
        return count > 0
    }

    // ============ 断：拦截非白名单出站消息 ============

    private fun installOutgoingBlock(context: FeatureContext): Boolean {
        val finder = context.dexFinder()
        runCatching { finder.resolveSendTextMsg() }.onFailure {
            HLog.e("$TAG 解析发信类失败", it)
        }
        val constructors = listOfNotNull(
            finder.sendTextMsgCtorLong,
            finder.sendTextMsgCtorObject
        ).distinct()
        if (constructors.isEmpty()) {
            logError("文本发送类构造函数未找到，出站拦截不可用")
            return false
        }
        var count = 0
        for (ctor in constructors) {
            runCatching {
                HookRegistry.get().hook(ctor, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val settings = GuestModeSettings(context.hostContext())
                        if (!settings.isEnabled() || !settings.blockMessagesEnabled()) return
                        val talker = param.args?.getOrNull(0) as? String ?: return
                        if (talker.isBlank() || settings.isWhitelisted(talker)) return
                        HLog.e("$TAG 拦截非白名单出站消息 talker=$talker")
                        // 将 talker 置空，构造函数内 a8.F0(str) 提前 return，发信对象不初始化，后续发包静默失败
                        param.args[0] = ""
                    }
                })
                count++
            }.onFailure {
                HLog.e("$TAG 安装出站拦截 Hook 失败: ${ctor.toGenericString()}", it)
            }
        }
        return count > 0
    }

    private fun addMsgArgIndexes(
        method: Method,
        parser: h.Hchat.hooks.api.message.WeChatMessageParseApi
    ): List<Int> {
        val types = method.parameterTypes ?: return emptyList()
        val result = ArrayList<Int>()
        for (i in types.indices) {
            if (parser.isLikelyAddMsgClass(types[i])) result += i
        }
        return result
    }

    private fun logError(message: String) {
        HLog.e("$TAG $message")
    }
}

/**
 * 首页会话隐藏。
 *
 * 沿用会话分组功能已验证的 DexKit 锚点：
 * - legacy 路径：定位首页会话查询与 SQL 根 WHERE，追加白名单过滤。
 * - modern 路径：定位分页返回的会话列表并就地过滤白名单。
 *
 * 返回 null 的 whitelist 表示访客模式未启用，不做任何过滤。
 */
private object GuestModeHomeFilter {
    private const val TAG = "[Hchat:GuestModeHome]"
    private const val CACHE_PREFS = "Hchat_guest_mode_home_cache"
    private const val CACHE_LEGACY = "guest_mode_home_legacy_v1"
    private const val CACHE_MODERN = "guest_mode_home_modern_v1"

    // 8.0.49 首页顶级会话列表入口 q3.d()：SQL 前缀为 `select ... username, content ... from rconversation where` + P()
    private const val QUERY_ANCHOR =
        "select unReadCount, status, isSend, conversationTime, username, content"
    private const val ROOT_ANCHOR = "((parentRef is null)"
    private const val MODERN_ANCHOR_1 = "all flag is same, count:"
    private const val MODERN_ANCHOR_2 = "message_fold_config2"

    private val hooked = Collections.newSetFromMap(ConcurrentHashMap<Method, Boolean>())
    private val legacyDepth = ThreadLocal<Int>()
    @Volatile private var whitelistProvider: () -> Set<String>? = { null }
    // 缓存首页会话列表 adapter（q3.d() 的 thisObject），用于开关变化 / 进入首页时强制刷新
    private val homeAdapters = Collections.newSetFromMap(WeakHashMap<Any, Boolean>())
    // q3.d() 返回 Cursor 时改用 Cursor 层过滤，避免和聊天分组标签栏的 SQL 改写冲突
    @Volatile private var cursorFilterAvailable = false

    fun install(context: FeatureContext, whitelist: () -> Set<String>?): Boolean {
        whitelistProvider = whitelist
        val legacyOk = installLegacy(context)
        val modernOk = installModern(context)
        if (!legacyOk && !modernOk) {
            HLog.e("$TAG 未定位到首页会话入口，首页隐藏不可用")
        }
        return legacyOk || modernOk
    }

    fun reset() {
        hooked.clear()
        legacyDepth.remove()
        whitelistProvider = { null }
        synchronized(homeAdapters) { homeAdapters.clear() }
    }

    /** 强制首页会话列表重新查询，让白名单过滤立即生效。 */
    fun refreshHome() {
        val adapters = synchronized(homeAdapters) { homeAdapters.toList() }
        adapters.forEach { adapter ->
            runCatching { KavaReflector.invokeMethod(adapter, "notifyDataSetChanged") }
        }
    }

    private fun find(context: FeatureContext, vararg anchors: String): List<Method> =
        context.dexKitBridge().findMethod(FindMethod().apply {
            matcher(MethodMatcher().apply { usingStrings(anchors.toList()) })
        }).mapNotNull { runCatching { it.getMethodInstance(context.hostClassLoader()) }.getOrNull() }
            .filter { !Modifier.isAbstract(it.modifiers) && !Modifier.isStatic(it.modifiers) }

    // 首页顶级会话列表入口 q3.d()：无参，返回会话列表封装；排除 String（P() 是 WHERE 根，不能进 queries）
    private fun isHomeQuery(m: Method): Boolean =
        m.parameterTypes.isEmpty() &&
            m.returnType != String::class.java &&
            !m.returnType.isPrimitive &&
            m.returnType != Void.TYPE

    private fun installLegacy(context: FeatureContext): Boolean {
        val prefs = DexMethodCache.prefs(context.hostContext(), CACHE_PREFS)
        val runtime = DexMethodCache.runtimeKey(context.hostContext(), context.hostClassLoader())
        var methods = DexMethodCache.loadList(prefs, runtime, context.hostClassLoader(), CACHE_LEGACY)

        fun cachedComplete(cached: List<Method>): Boolean {
            val queries = cached.filter(::isHomeQuery)
            val roots = cached.filter { it.parameterTypes.isEmpty() && it.returnType == String::class.java }
            return queries.isNotEmpty() && roots.isNotEmpty()
        }

        if (!cachedComplete(methods)) {
            DexMethodCache.clear(prefs, runtime, CACHE_LEGACY)
            val queries = find(context, QUERY_ANCHOR)
                .filter(::isHomeQuery)
            val roots = find(context, ROOT_ANCHOR)
                .filter {
                    it.parameterTypes.isEmpty() &&
                        it.returnType == String::class.java &&
                        it.declaringClass.name.startsWith("com.tencent.mm.storage.")
                }
            if (queries.isEmpty() || roots.isEmpty()) {
                HLog.e("$TAG legacy 入口不完整 queries=${queries.size} roots=${roots.size}")
                return false
            }
            methods = (queries + roots).distinct()
            DexMethodCache.saveList(prefs, runtime, CACHE_LEGACY, methods)
        }

        val queries = methods.filter(::isHomeQuery)
        val roots = methods.filter { it.parameterTypes.isEmpty() && it.returnType == String::class.java }

        queries.forEach { query ->
            hookOnce(query, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    param.thisObject?.let { synchronized(homeAdapters) { homeAdapters.add(it) } }
                    legacyDepth.set((legacyDepth.get() ?: 0) + 1)
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    try {
                        if (!param.hasThrowable()) {
                            val whitelist = whitelistProvider()
                            val result = param.result
                            if (whitelist != null && result is Cursor) {
                                cursorFilterAvailable = true
                                param.result = filterCursor(result, whitelist)
                            }
                        }
                    } finally {
                        val depth = (legacyDepth.get() ?: 1) - 1
                        if (depth <= 0) legacyDepth.remove() else legacyDepth.set(depth)
                    }
                }
            })
        }
        roots.forEach { root ->
            hookOnce(root, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    // Cursor 层过滤已生效时不再改写 SQL，避免和聊天分组标签栏的 WHERE 改写冲突
                    if (cursorFilterAvailable) return
                    if ((legacyDepth.get() ?: 0) <= 0 || param.hasThrowable()) return
                    val original = param.result as? String ?: return
                    val whitelist = whitelistProvider() ?: return
                    param.result = filterRoot(original, whitelist)
                }
            })
        }
        return true
    }

    private fun installModern(context: FeatureContext): Boolean {
        val prefs = DexMethodCache.prefs(context.hostContext(), CACHE_PREFS)
        val runtime = DexMethodCache.runtimeKey(context.hostContext(), context.hostClassLoader())
        var pages = DexMethodCache.loadList(prefs, runtime, context.hostClassLoader(), CACHE_MODERN)
        if (pages.isEmpty()) {
            DexMethodCache.clear(prefs, runtime, CACHE_MODERN)
            pages = find(context, MODERN_ANCHOR_1, MODERN_ANCHOR_2)
                .filter { it.parameterTypes.size == 1 && !it.returnType.isPrimitive }
            if (pages.isEmpty()) {
                HLog.e("$TAG modern 入口未定位到")
                return false
            }
            DexMethodCache.saveList(prefs, runtime, CACHE_MODERN, pages)
        }

        var installedCount = 0
        pages.forEach { page ->
            if (hookModernPage(page)) installedCount++
        }
        return installedCount > 0
    }

    private fun hookModernPage(page: Method): Boolean {
        val conversion = KavaReflector.declaredMethods(page.declaringClass).firstOrNull { method ->
            method.parameterTypes.size == 2 &&
                method.parameterTypes.all { it.name.startsWith("com.tencent.mm.storage.") } &&
                method.returnType != Void.TYPE && !method.returnType.isPrimitive
        } ?: return false
        val rowType = conversion.returnType
        val conversationField = KavaReflector.declaredFields(rowType).firstOrNull {
            !Modifier.isStatic(it.modifiers) && it.type == conversion.parameterTypes[0]
        } ?: return false
        val listField = KavaReflector.declaredFields(page.returnType).firstOrNull {
            !Modifier.isStatic(it.modifiers) && List::class.java.isAssignableFrom(it.type)
        } ?: return false

        fun username(row: Any?): String? {
            val native = KavaReflector.readField(conversationField, row) ?: return null
            val values = KavaReflector.invokeMethod(native, "convertTo") as? ContentValues ?: return null
            return values.getAsString("username")
        }

        return runCatching {
            hookOnce(page, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.hasThrowable()) return
                    val whitelist = whitelistProvider() ?: return
                    val result = param.result ?: return
                    runCatching {
                        val rows = KavaReflector.readField(listField, result) as? List<*> ?: return
                        val filtered = rows.filter { username(it) in whitelist }
                        if (filtered.size == rows.size) return
                        if (rows is MutableList<*>) {
                            @Suppress("UNCHECKED_CAST")
                            val mutable = rows as MutableList<Any?>
                            mutable.clear()
                            mutable.addAll(filtered)
                        } else {
                            KavaReflector.writeField(listField, result, ArrayList(filtered))
                        }
                    }.onFailure {
                        HLog.e("$TAG 过滤首页分页失败", it)
                    }
                }
            })
            true
        }.getOrElse {
            HLog.e("$TAG 安装 modern 首页隐藏失败: ${page.toGenericString()}", it)
            false
        }
    }

    private fun filterRoot(original: String, whitelist: Set<String>): String {
        if (whitelist.isEmpty()) return "($original) AND 1=0"
        val ids = whitelist.sorted().joinToString(",") { "'${it.replace("'", "''")}'" }
        return "($original) AND rconversation.username IN ($ids)"
    }

    // Cursor 层过滤：只保留白名单 username 的行，避免改写 SQL 与聊天分组标签栏冲突
    private fun filterCursor(cursor: Cursor, whitelist: Set<String>): Cursor {
        val usernameIdx = cursor.getColumnIndex("username")
        if (usernameIdx < 0) return cursor
        val columns = cursor.columnNames ?: return cursor
        if (columns.isEmpty()) return cursor
        val matrix = MatrixCursor(columns)
        val row = arrayOfNulls<Any>(columns.size)
        cursor.moveToPosition(-1)
        while (cursor.moveToNext()) {
            val username = cursor.getString(usernameIdx)
            if (whitelistMatches(username, whitelist)) {
                for (i in columns.indices) {
                    row[i] = when (cursor.getType(i)) {
                        Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(i)
                        Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(i)
                        Cursor.FIELD_TYPE_NULL -> null
                        else -> cursor.getString(i)
                    }
                }
                matrix.addRow(row)
            }
        }
        return matrix
    }

    private fun whitelistMatches(username: String?, whitelist: Set<String>): Boolean {
        if (username.isNullOrBlank()) return false
        if (username in whitelist) return true
        val alt = when {
            username.endsWith("@im.chatroom") -> username.removeSuffix("@im.chatroom") + "@chatroom"
            username.endsWith("@chatroom") -> username.removeSuffix("@chatroom") + "@im.chatroom"
            else -> username
        }
        return alt in whitelist
    }

    private fun hookOnce(method: Method, hook: XC_MethodHook) {
        if (!hooked.add(method)) return
        runCatching { HookRegistry.get().hook(method, hook) }
            .onFailure {
                hooked.remove(method)
                HLog.e("$TAG 安装首页隐藏 Hook 失败: ${method.toGenericString()}", it)
            }
    }
}

/**
 * 通讯录隐藏。
 *
 * 8.0.49 两层：
 * 1. 好友 WHERE 根 t4.N()：返回 ((type & 1!=0) and type & 8=0 ... 排除 chatroom)，hook 追加白名单过滤。
 * 2. 通讯录完整查询 t4.A/F/G(List, boolean)：按 username 列表查完整联系人，hook 过滤 username 列表，
 *    覆盖好友与群聊列表的第二步查询，兜底隐藏非白名单群聊。
 */
private object GuestModeContactFilter {
    private const val TAG = "[Hchat:GuestModeContact]"
    private const val CACHE_PREFS = "Hchat_guest_mode_contact_cache"
    private const val CACHE_FRIEND = "guest_mode_contact_friend_v1"
    private const val CACHE_LIST = "guest_mode_contact_list_v1"

    // 好友 WHERE 根 t4.N()（排除 @chatroom/@im.chatroom）
    private const val FRIEND_WHERE_ANCHOR_1 = "type & 1!=0"
    private const val FRIEND_WHERE_ANCHOR_2 = "@im.chatroom"
    // 通讯录完整联系人查询字段列表
    private const val CONTACT_LIST_ANCHOR = "conRemark, domainList, nickname, pyInitial"

    @Volatile private var whitelistProvider: () -> Set<String>? = { null }

    fun install(context: FeatureContext, whitelist: () -> Set<String>?): Boolean {
        whitelistProvider = whitelist
        val friendOk = installFriendWhere(context)
        val listOk = installContactListQuery(context)
        if (!friendOk && !listOk) {
            HLog.e("$TAG 通讯录入口均未定位到")
        }
        return friendOk || listOk
    }

    private fun find(context: FeatureContext, vararg anchors: String): List<Method> =
        context.dexKitBridge().findMethod(FindMethod().apply {
            matcher(MethodMatcher().apply { usingStrings(anchors.toList()) })
        }).mapNotNull { runCatching { it.getMethodInstance(context.hostClassLoader()) }.getOrNull() }

    // 好友 WHERE：hook t4.N() 追加白名单过滤
    private fun installFriendWhere(context: FeatureContext): Boolean {
        val prefs = DexMethodCache.prefs(context.hostContext(), CACHE_PREFS)
        val runtime = DexMethodCache.runtimeKey(context.hostContext(), context.hostClassLoader())
        var methods = DexMethodCache.loadList(prefs, runtime, context.hostClassLoader(), CACHE_FRIEND)
        if (methods.isEmpty()) {
            DexMethodCache.clear(prefs, runtime, CACHE_FRIEND)
            methods = find(context, FRIEND_WHERE_ANCHOR_1, FRIEND_WHERE_ANCHOR_2)
                .filter {
                    Modifier.isStatic(it.modifiers) &&
                        it.parameterTypes.isEmpty() &&
                        it.returnType == String::class.java
                }
            if (methods.isEmpty()) return false
            DexMethodCache.saveList(prefs, runtime, CACHE_FRIEND, methods)
        }
        var count = 0
        methods.forEach { method ->
            runCatching {
                HookRegistry.get().hook(method, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (param.hasThrowable()) return
                        val original = param.result as? String ?: return
                        val whitelist = whitelistProvider() ?: return
                        param.result = filterWhere(original, whitelist)
                    }
                })
                count++
            }.onFailure {
                HLog.e("$TAG 安装好友 WHERE Hook 失败: ${method.toGenericString()}", it)
            }
        }
        return count > 0
    }

    // 通讯录完整查询：hook t4.A/F/G(List, boolean) 过滤 username 列表
    private fun installContactListQuery(context: FeatureContext): Boolean {
        val prefs = DexMethodCache.prefs(context.hostContext(), CACHE_PREFS)
        val runtime = DexMethodCache.runtimeKey(context.hostContext(), context.hostClassLoader())
        var methods = DexMethodCache.loadList(prefs, runtime, context.hostClassLoader(), CACHE_LIST)
        if (methods.isEmpty()) {
            DexMethodCache.clear(prefs, runtime, CACHE_LIST)
            methods = find(context, CONTACT_LIST_ANCHOR)
                .filter {
                    it.returnType == Cursor::class.java &&
                        it.parameterTypes.size == 2 &&
                        List::class.java.isAssignableFrom(it.parameterTypes[0]) &&
                        it.parameterTypes[1] == Boolean::class.javaPrimitiveType
                }
            if (methods.isEmpty()) return false
            DexMethodCache.saveList(prefs, runtime, CACHE_LIST, methods)
        }
        var count = 0
        methods.forEach { method ->
            runCatching {
                HookRegistry.get().hook(method, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val whitelist = whitelistProvider() ?: return
                        val list = param.args?.getOrNull(0) as? List<*> ?: return
                        if (list.isEmpty()) return
                        val filtered = list.filter { it is String && it in whitelist }
                        if (filtered.size == list.size) return
                        param.args[0] = if (filtered.isEmpty()) {
                            listOf("__hchat_guest_hidden__")
                        } else {
                            ArrayList(filtered)
                        }
                    }
                })
                count++
            }.onFailure {
                HLog.e("$TAG 安装通讯录列表 Hook 失败: ${method.toGenericString()}", it)
            }
        }
        return count > 0
    }

    private fun filterWhere(original: String, whitelist: Set<String>): String {
        if (whitelist.isEmpty()) return "($original) AND 1=0"
        val ids = whitelist.sorted().joinToString(",") { "'${it.replace("'", "''")}'" }
        return "($original) AND username IN ($ids)"
    }

    fun reset() {
        whitelistProvider = { null }
    }
}
