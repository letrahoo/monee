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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.KeyboardType

@Composable
private fun Choice(text: String, selected: Boolean, enabled: Boolean, choose: () -> Unit) {
    TextButton(onClick = choose, enabled = enabled,
        colors = ButtonDefaults.textButtonColors(
            backgroundColor = if (selected) Pine else Color(0xFFF0F3EE),
            contentColor = if (selected) Color.White else Ink,
            disabledContentColor = if (selected) Color.White else Muted,
        ),
        shape = RoundedCornerShape(12.dp), contentPadding = PaddingValues(horizontal = 12.dp)) {
        Text(text, fontSize = 14.sp)
    }
}

@Composable
internal fun QuickForm(
    book: LedgerInfo, user: AuthUser, input: TransactionInput,
    saving: Boolean, pending: Boolean, error: String?,
    onChange: (TransactionInput) -> Unit, save: (String) -> Unit, back: () -> Unit,
) {
    val focus = remember { FocusRequester() }
    val enabled = !pending && !saving
    // Read the editor's current value directly when submitting. Recomposition of
    // the surrounding form must not overwrite keystrokes still being composed.
    val amount = remember { TextFieldState(input.amount) }
    val minor = quickMinor(amount.text.toString())
    val out = input.type == "expense"
    var expanded by remember { mutableStateOf(pending) }
    LaunchedEffect(Unit) { if (enabled) focus.requestFocus() }

    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        TextButton(onClick = back, enabled = !saving, contentPadding = PaddingValues(0.dp)) {
            Text("‹  ${book.name}", maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Surface(color = Color.White, shape = RoundedCornerShape(22.dp)) {
            Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Choice("支出", out, enabled) { onChange(input.copy(type = "expense", category = "")) }
                    Choice("收入", !out, enabled) { onChange(input.copy(type = "income", category = "")) }
                }
                OutlinedTextField(state = amount,
                    modifier = Modifier.fillMaxWidth().focusRequester(focus), readOnly = !enabled,
                    lineLimits = TextFieldLineLimits.SingleLine,
                    textStyle = LocalTextStyle.current.copy(fontSize = 28.sp, fontWeight = FontWeight.SemiBold),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    label = { Text("金额（元）") }, shape = RoundedCornerShape(14.dp))
                if (amount.text.isNotBlank() && minor == null && !amount.text.endsWith(".")) {
                    Text("请输入正数，最多两位小数，最高 100 亿元。", color = MaterialTheme.colors.error, fontSize = 12.sp)
                }
                Text(if (out) "付款账户" else "收款账户", color = Ink, fontWeight = FontWeight.SemiBold)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (name in listOf("微信支付", "支付宝", "银行卡", "现金")) {
                        Choice(name, name == input.account, enabled) { onChange(input.copy(account = name)) }
                    }
                }
                Text("分类", color = Ink, fontWeight = FontWeight.SemiBold)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    val categories = if (out) listOf("餐饮", "交通", "日用", "居家") else listOf("工资", "奖金", "其他")
                    for (name in categories) {
                        Choice(name, name == input.category, enabled) {
                            onChange(input.copy(category = if (name == input.category) "" else name))
                        }
                    }
                }
                OutlinedTextField(input.merchant, { onChange(input.copy(merchant = it)) }, Modifier.fillMaxWidth(),
                    label = { Text("商户或说明（选填）") }, singleLine = true, enabled = enabled,
                    shape = RoundedCornerShape(12.dp))
                TextButton(onClick = { expanded = !expanded }, contentPadding = PaddingValues(0.dp)) {
                    Text("${input.date}  ·  " + if (expanded) "收起" else "修改日期或加备注")
                }
                if (expanded) {
                    OutlinedTextField(input.date, { onChange(input.copy(date = it)) }, Modifier.fillMaxWidth(),
                        label = { Text("日期 YYYY-MM-DD") }, singleLine = true, enabled = enabled)
                    OutlinedTextField(input.note, { onChange(input.copy(note = it)) }, Modifier.fillMaxWidth(),
                        label = { Text("备注（选填）") }, enabled = enabled)
                }
            }
        }
        Text("${if (out) "付款人" else "收款人"} · ${user.displayName.ifBlank { "我" }}（本人）   ${book.visibility}",
            color = Muted, fontSize = 13.sp)
        if (error != null) Text(error, color = MaterialTheme.colors.error)
        else if (pending && !saving) Text("上次结果待确认。重试会沿用原请求，尚未入账时会补记。", color = Pine)
        Button(onClick = {
            val submitted = amount.text.toString()
            if (quickMinor(submitted) == minor && minor != null) save(submitted)
        }, enabled = !saving && minor != null && input.account.isNotBlank() && input.date.isNotBlank(),
            shape = RoundedCornerShape(15.dp), modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp)) {
            Text(when {
                saving -> "正在核对…"
                pending -> "核对并重试保存"
                else -> "记入${book.name} " + (minor?.let(::formatMoney) ?: "")
            }, fontWeight = FontWeight.Bold, fontSize = 16.sp)
        }
        Spacer(Modifier.height(16.dp))
    }
}
