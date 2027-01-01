package com.example.astockpicker

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) { super.onCreate(savedInstanceState); setContent { PickerApp() } }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PickerApp() {
    var tab by remember { mutableStateOf(0) }
    var code by remember { mutableStateOf("") }
    var stocks by remember { mutableStateOf(listOf("600519 贵州茅台", "000001 平安银行", "300750 宁德时代")) }
    MaterialTheme {
        Scaffold(topBar = { TopAppBar(title = { Text("A股短线智能选股助手") }) }, bottomBar = {
            NavigationBar { listOf("智能选股", "自选股", "风险计算", "说明").forEachIndexed { i, s -> NavigationBarItem(selected = tab == i, onClick = { tab = i }, label = { Text(s) }, icon = {}) } }
        }) { pad ->
            Column(Modifier.padding(pad).padding(16.dp).fillMaxSize()) {
                when (tab) {
                    0 -> { Text("短线策略观察", style = MaterialTheme.typography.titleLarge); Text("策略：趋势回踩 MA10/MA20、平台放量突破"); Spacer(Modifier.height(12.dp)); Text("示例观察池（非实时推荐）"); stocks.forEach { ElevatedCard(Modifier.fillMaxWidth().padding(vertical=4.dp)) { Column(Modifier.padding(12.dp)) { Text(it); Text("等待接入行情数据后计算均线、MACD与量比") } } } }
                    1 -> { Text("我的自选股", style = MaterialTheme.typography.titleLarge); Row { OutlinedTextField(code, { code = it }, Modifier.weight(1f), label = { Text("输入代码或名称") }); Button(onClick = { if (code.isNotBlank()) { stocks = stocks + code; code = "" } }) { Text("添加") } }; stocks.forEach { Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { Text(it, Modifier.padding(8.dp)); TextButton(onClick = { stocks = stocks - it }) { Text("删除") } } } }
                    2 -> { var capital by remember { mutableStateOf("50000") }; var risk by remember { mutableStateOf("0.5") }; Text("风险计算器", style = MaterialTheme.typography.titleLarge); OutlinedTextField(capital, { capital = it }, label = { Text("账户资金（元）") }); OutlinedTextField(risk, { risk = it }, label = { Text("单笔风险比例（%）") }); val amount = (capital.toDoubleOrNull() ?: 0.0) * (risk.toDoubleOrNull() ?: 0.0) / 100; Text("单笔最大计划亏损：%.2f 元".format(amount), Modifier.padding(top=16.dp)) }
                    else -> { Text("使用说明", style = MaterialTheme.typography.titleLarge); Text("本版本为功能原型：暂未接入实时行情、全市场扫描、K线图和本地持久化。评分不代表上涨概率，不保证收益。请先模拟交易验证，切勿仅凭信号买卖。") }
                }
            }
        }
    }
}
