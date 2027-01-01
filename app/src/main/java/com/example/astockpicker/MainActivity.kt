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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

data class Quote(
    val code: String, val name: String, val price: Double,
    val change: Double, val amount: Double, val turnover: Double
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { PickerApp() }
    }
}

private suspend fun fetchMarket(): List<Quote> = withContext(Dispatchers.IO) {
    val fields = "f2,f3,f5,f6,f8,f12,f14"
    val fs = URLEncoder.encode("m:0+t:6,m:0+t:80,m:1+t:2,m:1+t:23", "UTF-8")
    val url = URL("https://push2.eastmoney.com/api/qt/clist/get?pn=1&pz=5000&po=1&np=1&fltt=2&invt=2&fid=f6&fs=$fs&fields=$fields")
    val connection = (url.openConnection() as HttpURLConnection).apply {
        requestMethod = "GET"
        connectTimeout = 12000
        readTimeout = 20000
        setRequestProperty("User-Agent", "Mozilla/5.0")
        setRequestProperty("Referer", "https://quote.eastmoney.com/")
    }
    try {
        val body = connection.inputStream.bufferedReader().use { it.readText() }
        val root = JSONObject(body)
        val data = root.optJSONObject("data") ?: return@withContext emptyList()
        val diff = data.optJSONArray("diff") ?: return@withContext emptyList()
        buildList {
            for (i in 0 until diff.length()) {
                val item = diff.optJSONObject(i) ?: continue
                val code = item.optString("f12")
                val name = item.optString("f14")
                val price = item.optDouble("f2", Double.NaN)
                val change = item.optDouble("f3", Double.NaN)
                val amount = item.optDouble("f6", 0.0) / 100000000.0
                val turnover = item.optDouble("f8", 0.0)
                if (code.isNotBlank() && name.isNotBlank() && price.isFinite() && price > 0 && change.isFinite()) {
                    add(Quote(code, name, price, change, amount, turnover))
                }
            }
        }
    } finally {
        connection.disconnect()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PickerApp() {
    var tab by remember { mutableIntStateOf(0) }
    var code by remember { mutableStateOf("") }
    var stocks by remember { mutableStateOf(listOf("600519 贵州茅台", "000001 平安银行", "300750 宁德时代")) }
    var quotes by remember { mutableStateOf<List<Quote>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("点击“开始扫描”获取公开行情") }
    val scope = rememberCoroutineScope()

    MaterialTheme {
        Scaffold(
            topBar = { TopAppBar(title = { Text("A股短线智能选股助手") }) },
            bottomBar = {
                NavigationBar {
                    listOf("智能选股", "自选股", "风险计算", "说明").forEachIndexed { i, label ->
                        NavigationBarItem(selected = tab == i, onClick = { tab = i }, label = { Text(label) }, icon = {})
                    }
                }
            }
        ) { padding ->
            Column(Modifier.padding(padding).padding(14.dp).fillMaxSize()) {
                when (tab) {
                    0 -> {
                        Text("沪深A股行情扫描", style = MaterialTheme.typography.titleLarge)
                        Text("公开行情数据 · 按涨跌幅与成交额初筛")
                        Spacer(Modifier.height(8.dp))
                        Button(
                            enabled = !loading,
                            onClick = {
                                loading = true
                                status = "正在请求东方财富公开行情…"
                                scope.launch {
                                    try {
                                        quotes = fetchMarket()
                                        status = if (quotes.isEmpty()) "未取得行情。可能是网络限制或接口暂不可用，请稍后重试。" else "已获取 ${quotes.size} 只股票；数据可能延迟。"
                                    } catch (e: Exception) {
                                        status = "行情获取失败：${e.message ?: "网络或接口错误"}"
                                    } finally { loading = false }
                                }
                            }
                        ) { Text(if (loading) "扫描中…" else "开始扫描") }
                        Text(status, style = MaterialTheme.typography.bodySmall)
                        Spacer(Modifier.height(8.dp))
                        if (quotes.isNotEmpty()) {
                            val filtered = quotes.filter { it.change in -2.0..6.0 && it.amount >= 1.0 && it.turnover > 0.5 }
                                .sortedWith(compareByDescending<Quote> { it.amount }.thenByDescending { it.change })
                                .take(100)
                            Text("初筛结果：${filtered.size} 只（成交额≥1亿元、换手率>0.5%、涨跌幅-2%至6%）", style = MaterialTheme.typography.titleSmall)
                            LazyColumn {
                                items(filtered, key = { it.code }) { q ->
                                    ElevatedCard(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                                        Column(Modifier.padding(10.dp)) {
                                            Text("${q.name}（${q.code}）", style = MaterialTheme.typography.titleMedium)
                                            Text(String.format(Locale.CHINA, "现价 %.2f  涨跌幅 %.2f%%", q.price, q.change))
                                            Text(String.format(Locale.CHINA, "成交额 %.2f亿元  换手率 %.2f%%", q.amount, q.turnover))
                                        }
                                    }
                                }
                            }
                        }
                    }
                    1 -> {
                        Text("我的自选股", style = MaterialTheme.typography.titleLarge)
                        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            OutlinedTextField(code, { code = it }, Modifier.weight(1f), label = { Text("输入代码或名称") })
                            Spacer(Modifier.width(6.dp))
                            Button(onClick = { if (code.isNotBlank()) { stocks = stocks + code.trim(); code = "" } }) { Text("添加") }
                        }
                        stocks.forEach { item ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(item, Modifier.padding(8.dp))
                                TextButton(onClick = { stocks = stocks - item }) { Text("删除") }
                            }
                        }
                    }
                    2 -> {
                        var capital by remember { mutableStateOf("50000") }
                        var risk by remember { mutableStateOf("0.5") }
                        Text("风险计算器", style = MaterialTheme.typography.titleLarge)
                        OutlinedTextField(capital, { capital = it }, label = { Text("账户资金（元）") })
                        OutlinedTextField(risk, { risk = it }, label = { Text("单笔风险比例（%）") })
                        val amount = (capital.toDoubleOrNull() ?: 0.0) * (risk.toDoubleOrNull() ?: 0.0) / 100
                        Text("单笔最大计划亏损：%.2f 元".format(amount), Modifier.padding(top = 16.dp))
                    }
                    else -> {
                        Text("使用说明", style = MaterialTheme.typography.titleLarge)
                        Text("当前版本已接入东方财富公开行情接口，扫描结果按成交额、换手率和涨跌幅初筛。公开接口可能限流、延迟或变化。尚未完成历史K线MA/MACD计算、全市场技术信号扫描及本地数据持久化。所有结果仅供研究，不构成买卖建议。")
                    }
                }
            }
        }
    }
}
