package h.Hchat.ui.miuix

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.dp
import h.Hchat.hooks.items.guestmode.GuestModeSettings
import h.Hchat.preferences.HchatStorage
import h.Hchat.ui.FeatureSettingsProvider
import h.Hchat.ui.GuestModeGuard
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.SmallTitle

private sealed class GuestModeRoute {
    data object Main : GuestModeRoute()
    data class Picker(val request: ContactPickerRequest) : GuestModeRoute()
}

@Composable
internal fun GuestModeMiuixPage(context: Context, provider: FeatureSettingsProvider, onBack: () -> Unit) {
    val settings = remember { GuestModeSettings(context) }
    var route by remember { mutableStateOf<GuestModeRoute>(GuestModeRoute.Main) }
    var whitelist by remember { mutableStateOf(settings.whitelist()) }
    var hasPassword by remember { mutableStateOf(settings.hasPassword()) }

    SettingsRouteTransition(
        targetState = route,
        label = "GuestModeRoute",
        depthOf = { if (it is GuestModeRoute.Main) 0 else 1 }
    ) { currentRoute ->
        when (currentRoute) {
            GuestModeRoute.Main -> GuestModeMainPage(
                context = context,
                provider = provider,
                whitelist = whitelist,
                hasPassword = hasPassword,
                onBack = onBack,
                onPickWhitelist = {
                    route = GuestModeRoute.Picker(
                        ContactPickerRequest(
                            title = "选择访客模式白名单",
                            mode = ContactPickerMode.BOTH,
                            multiSelect = true,
                            existingValue = whitelist.joinToString("|"),
                            onValue = {},
                            enableLabels = true
                        )
                    )
                },
                onSetPassword = { newPassword ->
                    settings.setPassword(newPassword)
                    hasPassword = settings.hasPassword()
                    Toast.makeText(
                        context,
                        if (newPassword.isBlank()) "已清除进入密码" else "进入密码已设置",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            )
            is GuestModeRoute.Picker -> ContactPickerPage(
                context = context,
                request = currentRoute.request,
                onBack = { route = GuestModeRoute.Main },
                onConfirm = { picked ->
                    whitelist = picked.map { it.id }.filter { it.isNotBlank() }.toSet()
                    settings.saveWhitelist(whitelist)
                    Toast.makeText(context, "访客模式白名单已保存", Toast.LENGTH_SHORT).show()
                    route = GuestModeRoute.Main
                }
            )
        }
    }
}

@Composable
private fun GuestModeMainPage(
    context: Context,
    provider: FeatureSettingsProvider,
    whitelist: Set<String>,
    hasPassword: Boolean,
    onBack: () -> Unit,
    onPickWhitelist: () -> Unit,
    onSetPassword: (String) -> Unit
) {
    val prefs = remember { HchatStorage.preferences(context, GuestModeSettings.PREFS_NAME) }
    val scroll = MiuixScrollBehavior()
    PageScaffold(
        title = provider.title(),
        largeTitle = provider.title(),
        scrollBehavior = scroll,
        bottomBar = { BottomActionBar("返回", onBack) }
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().nestedScroll(scroll.nestedScrollConnection),
            state = rememberLazyListState(),
            contentPadding = PaddingValues(
                top = padding.calculateTopPadding() + 8.dp,
                bottom = padding.calculateBottomPadding() + 84.dp
            )
        ) {
            item { SmallTitle(text = "访客模式") }
            item {
                SettingsCard {
                    SwitchRow(
                        prefs,
                        GuestModeSettings.KEY_ENABLE,
                        "启用访客模式",
                        "开启后仅白名单内的联系人与群聊可见、可收发",
                        GuestModeSettings.DEFAULT_ENABLE
                    )
                    InsetDivider()
                    SwitchRow(
                        prefs,
                        GuestModeSettings.KEY_LOCK,
                        "锁定非白名单聊天",
                        "禁止打开非白名单会话，防止查看内容与历史记录",
                        GuestModeSettings.DEFAULT_LOCK
                    )
                    InsetDivider()
                    SwitchRow(
                        prefs,
                        GuestModeSettings.KEY_HIDE_HOME,
                        "首页隐藏非白名单会话",
                        "从首页会话列表隐藏非白名单会话",
                        GuestModeSettings.DEFAULT_HIDE_HOME
                    )
                    InsetDivider()
                    SwitchRow(
                        prefs,
                        GuestModeSettings.KEY_BLOCK_MESSAGES,
                        "拦截非白名单消息",
                        "非白名单入站消息不落库、不产生未读与提示",
                        GuestModeSettings.DEFAULT_BLOCK_MESSAGES
                    )
                    InsetDivider()
                    ActionRow(
                        "白名单（联系人 / 群聊）",
                        if (whitelist.isEmpty()) "未选择，启用后不显示任何会话" else "已选 ${whitelist.size} 个",
                        onPickWhitelist
                    )
                    InsetDivider()
                    ActionRow(
                        "进入密码",
                        if (hasPassword) "已设置（访客模式下进 Hchat 需输入）" else "未设置（访客模式下可直接进 Hchat）",
                        { GuestModeGuard.showSetPasswordDialog(context, hasPassword, onSetPassword) }
                    )
                }
            }
        }
    }
}
