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

@Composable
internal fun DailyBook(
    api: LedgerApi, user: AuthUser, requests: QuickRequests, book: LedgerInfo, invitationCount: Int,
    onBooks: () -> Unit, onFull: () -> Unit, onLost: () -> Unit, reload: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val identity = QuickScope(user.id, book.id)
    var pending by remember { mutableStateOf(requests[identity]) }
    var editing by remember { mutableStateOf(pending != null && book.writable) }
    var form by remember { mutableStateOf(pending?.input ?: TransactionInput()) }
    var receipt by remember { mutableStateOf<LedgerTransaction?>(null) }
    var board by remember { mutableStateOf<Dashboard?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    var month by remember { mutableStateOf("") }

    LaunchedEffect(book.version, refresh, editing, month) {
        if (editing) return@LaunchedEffect
        try {
            val data = api.dashboard(book.id, month, "", 1)
            check(data.ledgerId == book.id)
            board = data
            error = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            board = null
            when {
                e is LedgerException && e.accessLost -> onLost()
                e is LedgerException && e.code == "ledger_denied" -> { reload(); onBooks() }
                else -> error = "账本暂时无法加载，请重试。"
            }
        }
    }

    fun start(date: String) {
        form = pending?.input ?: TransactionInput(date = date)
        receipt = null
        error = null
        editing = true
    }

    fun save(amount: String) {
        if (!editing || saving || !book.writable) return
        val input = form.copy(amount = amount, merchant = form.merchant.trim().ifEmpty {
            form.category.ifBlank { if (form.type == "income") "日常收入" else "日常支出" }
        })
        val submission = requests.prepare(identity, input)
        pending = submission
        saving = true
        error = null
        scope.launch {
            try {
                val saved = api.create(book.id, submission.input, submission.key)
                requests.finish(identity, submission)
                pending = null
                receipt = saved
                month = saved.date.take(7)
                board = null
                editing = false
                refresh++
                reload()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is LedgerException && e.code in setOf("invalid", "ledger_denied", "ledger_readonly")) {
                    requests.finish(identity, submission)
                    pending = null
                    error = e.message
                    if (e.code != "invalid") { reload(); onBooks() }
                } else if (e is LedgerException && e.accessLost) {
                    onLost()
                } else {
                    error = "结果待确认。重试会沿用原请求，尚未入账时会补记。"
                }
            } finally {
                saving = false
            }
        }
    }

    val result = receipt
    if (editing) {
        QuickForm(book, user, form, saving, pending != null, error, onChange = { form = it; error = null },
            save = ::save, back = { editing = false; error = null })
        return
    }

    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBooks, contentPadding = PaddingValues(0.dp)) {
                Text(if (invitationCount > 0) "‹  全部账本 · $invitationCount 条邀请" else "‹  全部账本")
            }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onFull) { Text("更多功能") }
        }
        if (result != null) {
            Surface(shape = RoundedCornerShape(24.dp), color = Color.White) {
                Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Text("✓  已记入${book.name}", color = Pine, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                    Text(formatTransactionMoney(result.amountMinor.toLong()), fontSize = 32.sp, color = Ink, fontWeight = FontWeight.Bold)
                    Text(listOf(result.merchant, result.category).distinct().joinToString(" · "), color = Ink)
                    Text("${result.date} · ${result.account}", color = Muted, fontSize = 14.sp)
                    Text(book.visibility, color = Muted, fontSize = 14.sp)
                    Button(onClick = { receipt = null; refresh++ }, modifier = Modifier.fillMaxWidth().height(48.dp),
                        shape = RoundedCornerShape(14.dp)) { Text("查看流水") }
                    if (book.writable) TextButton(onClick = { start(result.date) }) { Text("再记一笔") }
                }
            }
            return@Column
        }
        val data = board
        if (error != null) {
            Text(error!!, color = MaterialTheme.colors.error)
            TextButton(onClick = { refresh++; reload() }) { Text("重试") }
            return@Column
        }
        if (data == null) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            return@Column
        }

        Surface(color = Pine, shape = RoundedCornerShape(24.dp)) {
            Column(Modifier.fillMaxWidth().padding(22.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(book.name, color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                Text("${book.role.ledgerRole()} · ${book.visibility}", color = Color(0xFFD5EADD), fontSize = 13.sp)
                Spacer(Modifier.height(10.dp))
                Text("${data.month.replace("-", " 年 ")} 月支出", color = Color(0xFFD5EADD), fontSize = 14.sp)
                Text(formatMoney(data.expenseMinor.toLong()), color = Color.White,
                    fontSize = 32.sp, fontWeight = FontWeight.Bold)
                Text("收入 ${formatMoney(data.incomeMinor.toLong())}", color = Color.White, fontSize = 14.sp)
                if (book.writable) {
                    Spacer(Modifier.height(8.dp))
                    Button(onClick = { start(data.today) }, modifier = Modifier.fillMaxWidth().height(48.dp),
                        colors = ButtonDefaults.buttonColors(backgroundColor = Color(0xFFE1F2B7), contentColor = Ink),
                        shape = RoundedCornerShape(14.dp), elevation = null) {
                        Text(if (pending == null) "＋  记一笔" else "核对上次记账", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    }
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("最近流水", color = Ink, fontWeight = FontWeight.Bold, fontSize = 20.sp)
            Spacer(Modifier.weight(1f))
            if (data.month != data.today.take(7)) TextButton(onClick = { month = "" }) { Text("回到本月") }
            TextButton(onClick = { refresh++; reload() }) { Text("刷新") }
        }
        Surface(color = Color.White, shape = RoundedCornerShape(20.dp)) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp)) {
                if (data.transactions.isEmpty()) Text("这个月还没有流水", Modifier.padding(vertical = 26.dp), color = Muted)
                data.transactions.take(10).forEachIndexed { i, item ->
                    if (i > 0) Divider(color = Line)
                    Row(Modifier.fillMaxWidth().padding(vertical = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(item.merchant, fontWeight = FontWeight.SemiBold, color = Ink,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(listOf(item.date.takeLast(5), item.category.takeUnless { it == item.merchant }, item.account)
                                .filterNotNull().joinToString(" · "),
                                fontSize = 12.sp, color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        val minor = item.amountMinor.toLong()
                        Text(formatTransactionMoney(minor), fontSize = 17.sp,
                            color = if (minor > 0) Pine else Ink, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}
