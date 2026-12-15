package com.letrahoo.monee

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.letrahoo.monee.data.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal expect fun preferFamilyView(): Boolean

internal val LedgerInfo.visibility: String get() = when (memberCount) {
    1 -> "目前仅自己可见"
    null -> "账本成员可见"
    else -> "${memberCount} 位成员可见"
}

@OptIn(ExperimentalMaterialApi::class)
@Composable
internal fun FamilyWorkspace(
    api: LedgerApi, user: AuthUser, requests: QuickRequests, authBusy: Boolean, authError: String?,
    logout: () -> Unit, accessLost: () -> Unit, fullWorkspace: @Composable () -> Unit,
) {
    var full by remember { mutableStateOf(false) }
    if (full) {
        Column(Modifier.fillMaxSize()) {
            TextButton(onClick = { full = false }, enabled = !authBusy) { Text("‹  返回日常账本") }
            Box(Modifier.weight(1f)) { fullWorkspace() }
        }
        return
    }

    val scope = rememberCoroutineScope()
    var books by remember { mutableStateOf(emptyList<LedgerInfo>()) }
    var invitations by remember { mutableStateOf(emptyList<LedgerInvitation>()) }
    var selected by remember { mutableStateOf<String?>(null) }
    var initialized by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var notice by remember { mutableStateOf<String?>(null) }

    suspend fun load(accepted: LedgerInvitation? = null) {
        val latest = api.ledgers().ledgers
        val incoming = api.invitations().invitations
        books = latest
        invitations = incoming
        when {
            accepted != null -> {
                selected = acceptedBook(accepted, latest)?.id
                if (selected == null) notice = "邀请已处理，请重新核对账本权限。"
            }
            !initialized -> selected = initialBook(latest, incoming)
            selected != null && latest.none { it.id == selected } -> {
                selected = null
                notice = "已无法访问原账本，请重新选择。"
            }
        }
        initialized = true
        problem = null
    }

    LaunchedEffect(refresh, working) {
        if (working) return@LaunchedEffect
        while (true) {
            try {
                load()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is LedgerException && e.accessLost) { accessLost(); return@LaunchedEffect }
                problem = "无法核对账本权限，请检查连接。"
            }
            delay(5000)
        }
    }

    fun respond(invite: LedgerInvitation, accept: Boolean) {
        if (working || authBusy) return
        working = true
        notice = null
        scope.launch {
            try {
                api.respond(invite.id, accept)
                load(if (accept) invite else null)
                if (!accept) notice = "已拒绝邀请"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is LedgerException && e.accessLost) accessLost()
                else notice = e.message ?: "无法确认邀请状态，请刷新。"
            } finally {
                working = false
            }
        }
    }

    val active = books.singleOrNull { it.id == selected }
    Box(Modifier.fillMaxSize().background(Color(0xFFF5F7F2)), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 540.dp).fillMaxSize().padding(horizontal = 20.dp)) {
            Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                BrandHeader()
                Spacer(Modifier.weight(1f))
                Text(user.displayName.ifBlank { user.label }, Modifier.widthIn(max = 108.dp),
                    fontSize = 14.sp, color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                TextButton(onClick = logout, enabled = !working && !authBusy) { Text("退出") }
            }
            authError?.let { Text(it, color = MaterialTheme.colors.error) }
            if (problem != null) {
                Text(problem!!, color = Ink)
                TextButton(onClick = { refresh++ }) { Text("重新连接") }
            } else if (!initialized || authBusy) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            } else if (active != null) {
                key(active.id, active.role) {
                    DailyBook(api, user, requests, active, invitations.size, onBooks = {
                        selected = null
                        notice = null
                    }, onFull = { full = true }, onLost = accessLost, reload = { refresh++ })
                }
            } else {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Text("我的账本", color = Ink, fontSize = 26.sp, fontWeight = FontWeight.Bold)
                    if (working) LinearProgressIndicator(Modifier.fillMaxWidth())
                    notice?.let { Text(it, color = Pine) }
                    for (invite in invitations) {
                        Surface(shape = RoundedCornerShape(22.dp), color = Color(0xFFE2F0E7)) {
                            Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Text("${invite.invitedBy} 邀请你加入", color = Pine, fontSize = 14.sp)
                                Text(invite.ledgerName, fontSize = 23.sp, color = Ink, fontWeight = FontWeight.Bold)
                                Text("${invite.role.ledgerRole()} · 接受后可查看这本账的全部历史流水。你的其他账本仍独立保存。",
                                    color = Ink, fontSize = 14.sp, lineHeight = 22.sp)
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Button(onClick = { respond(invite, true) }, enabled = !working,
                                        shape = RoundedCornerShape(12.dp)) { Text("接受并进入") }
                                    TextButton(onClick = { respond(invite, false) }, enabled = !working) { Text("拒绝") }
                                }
                            }
                        }
                    }
                    if (books.isEmpty() && invitations.isEmpty()) Text("还没有账本，可以创建一本或等待邀请。", color = Muted)
                    for (book in books) {
                        Surface(onClick = { selected = book.id }, enabled = !working,
                            color = Color.White, shape = RoundedCornerShape(18.dp)) {
                            Row(Modifier.fillMaxWidth().padding(20.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(book.name, fontSize = 19.sp, fontWeight = FontWeight.SemiBold, color = Ink)
                                    Text("${book.role.ledgerRole()} · ${book.visibility}", color = Muted, fontSize = 13.sp)
                                }
                                Text("›", fontSize = 24.sp, color = Pine)
                            }
                        }
                    }
                    TextButton(onClick = { full = true }, enabled = !working) { Text("新建账本与成员管理") }
                    Spacer(Modifier.height(16.dp))
                }
            }
        }
    }
}
