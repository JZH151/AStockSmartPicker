package com.example.astockpicker

import android.content.Context
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import kotlin.math.roundToInt

data class Quote(val code:String,val name:String,val price:Double,val change:Double,val amount:Double,val turnover:Double)
data class Signal(val quote:Quote,val score:Int,val ma5:Double,val ma10:Double,val ma20:Double,val ma60:Double,val dif:Double,val dea:Double,val volumeRatio:Double,val reasons:List<String>)

class MainActivity:ComponentActivity(){
    override fun onCreate(savedInstanceState:Bundle?){super.onCreate(savedInstanceState);setContent{PickerApp(this)}}
}

private fun httpText(url:String):String {
    val c=(URL(url).openConnection() as HttpURLConnection).apply {
        requestMethod="GET";connectTimeout=10000;readTimeout=12000
        setRequestProperty("User-Agent","Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36")
        setRequestProperty("Referer","https://quote.eastmoney.com/")
    }
    try { if(c.responseCode !in 200..299) error("HTTP ${c.responseCode}"); return c.inputStream.bufferedReader().use{it.readText()} }
    finally { c.disconnect() }
}

private suspend fun fetchMarket():List<Quote> = withContext(Dispatchers.IO){
    val fs=URLEncoder.encode("m:0+t:6,m:0+t:80,m:1+t:2,m:1+t:23","UTF-8")
    val fields="f2,f3,f6,f8,f12,f14"
    val raw=httpText("https://push2.eastmoney.com/api/qt/clist/get?pn=1&pz=5000&po=1&np=1&fltt=2&invt=2&fid=f6&fs=$fs&fields=$fields")
    val diff=JSONObject(raw).optJSONObject("data")?.optJSONArray("diff")?:return@withContext emptyList()
    buildList {
        for(i in 0 until diff.length()){
            val o=diff.optJSONObject(i)?:continue
            val code=o.optString("f12");val name=o.optString("f14")
            val p=o.optDouble("f2",Double.NaN);val ch=o.optDouble("f3",Double.NaN)
            val amount=o.optDouble("f6",0.0)/100000000.0;val turn=o.optDouble("f8",0.0)
            if(code.matches(Regex("\\d{6}")) && name.isNotBlank() && p.isFinite() && p>0 && ch.isFinite() && !name.contains("ST",true) && !name.contains("退")) add(Quote(code,name,p,ch,amount,turn))
        }
    }
}

private suspend fun fetchSignal(q:Quote):Signal?=withContext(Dispatchers.IO){
    val market=if(q.code.startsWith("6")||q.code.startsWith("9")) "1" else "0"
    val secid="$market.${q.code}"
    val url="https://push2his.eastmoney.com/api/qt/stock/kline/get?secid=$secid&klt=101&fqt=1&lmt=100&end=20500101&iscca=1&fields1=f1,f2,f3,f4,f5,f6&fields2=f51,f52,f53,f54,f55,f56,f57,f58,f59,f60,f61"
    val raw=httpText(url)
    val arr=JSONObject(raw).optJSONObject("data")?.optJSONArray("klines")?:return@withContext null
    if(arr.length()<60)return@withContext null
    val closes=mutableListOf<Double>();val volumes=mutableListOf<Double>()
    for(i in 0 until arr.length()){
        val parts=arr.optString(i).split(",")
        if(parts.size<6)continue
        val close=parts[2].toDoubleOrNull()?:continue
        val vol=parts[5].toDoubleOrNull()?:0.0
        closes.add(close);volumes.add(vol)
    }
    if(closes.size<60)return@withContext null
    fun ma(n:Int)=closes.takeLast(n).average()
    fun ema(values:List<Double>,period:Int):List<Double>{
        val k=2.0/(period+1);val out=mutableListOf<Double>();var e=values.first()
        for(v in values){e=v*k+e*(1-k);out.add(e)}
        return out
    }
    val e12=ema(closes,12);val e26=ema(closes,26)
    val difs=closes.indices.map{e12[it]-e26[it]}
    val deas=ema(difs,9)
    val dif=difs.last();val dea=deas.last()
    val avgVol=volumes.takeLast(6).dropLast(1).average().coerceAtLeast(1.0)
    val vr=volumes.last()/avgVol
    val m5=ma(5);val m10=ma(10);val m20=ma(20);val m60=ma(60)
    val reasons=mutableListOf<String>();var score=0
    if(q.price>m20){score+=20;reasons.add("现价高于MA20")}
    if(m5>m10){score+=15;reasons.add("MA5高于MA10")}
    if(m10>m20){score+=20;reasons.add("MA10高于MA20")}
    if(m20>m60){score+=15;reasons.add("MA20高于MA60")}
    if(dif>dea){score+=20;reasons.add("MACD DIF高于DEA")}
    if(vr>=1.2){score+=10;reasons.add("成交量较近5日均量放大")}
    Signal(q,score,m5,m10,m20,m60,dif,dea,vr,reasons)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PickerApp(context:Context){
    val prefs=context.getSharedPreferences("picker",Context.MODE_PRIVATE)
    var tab by remember{mutableIntStateOf(0)}
    var code by remember{mutableStateOf("")}
    var favorites by remember{mutableStateOf(prefs.getString("favorites","600519 贵州茅台|000001 平安银行|300750 宁德时代")!!.split("|").filter{it.isNotBlank()})}
    var quotes by remember{mutableStateOf<List<Quote>>(emptyList())}
    var signals by remember{mutableStateOf<List<Signal>>(emptyList())}
    var loading by remember{mutableStateOf(false)}
    var status by remember{mutableStateOf("点击扫描，先获取沪深A股行情，再对成交额靠前的股票计算日线指标。")}
    var capital by remember{mutableStateOf("50000")}
    var riskPct by remember{mutableStateOf("0.5")}
    var entry by remember{mutableStateOf("10.00")}
    var stop by remember{mutableStateOf("9.50")}
    var target by remember{mutableStateOf("11.00")}
    val scope= rememberCoroutineScope()
    fun saveFav(list:List<String>){favorites=list;prefs.edit().putString("favorites",list.joinToString("|")).apply()}
    MaterialTheme{
        Scaffold(topBar={TopAppBar(title={Text("A股短线智能选股助手")})},bottomBar={
            NavigationBar{listOf("智能选股","自选股","风险计算","说明").forEachIndexed{i,s->NavigationBarItem(selected=tab==i,onClick={tab=i},label={Text(s)},icon={})}}
        }){padding->
            Column(Modifier.padding(padding).padding(12.dp).fillMaxSize()){
                when(tab){
                    0->{
                        Text("沪深A股短线扫描",style=MaterialTheme.typography.titleLarge)
                        Text("先获取市场行情，再对成交额靠前的候选股计算MA与MACD。")
                        Spacer(Modifier.height(8.dp))
                        Button(enabled=!loading,onClick={
                            loading=true;status="正在获取市场列表…";signals=emptyList()
                            scope.launch{
                                try{
                                    quotes=fetchMarket()
                                    if(quotes.isEmpty()) error("行情列表为空")
                                    val candidates=quotes.filter{it.amount>=1.0&&it.change in -3.0..7.0&&it.turnover>=0.5}.sortedByDescending{it.amount}.take(60)
                                    status="行情列表 ${quotes.size} 只；正在计算 ${candidates.size} 只候选股的日线指标…"
                                    val sem=Semaphore(4)
                                    val results=withTimeoutOrNull(150000L){
                                        coroutineScope{candidates.map{q->async{sem.withPermit{runCatching{fetchSignal(q)}.getOrNull()}}}.awaitAll()}
                                    }?:emptyList()
                                    signals=results.filterNotNull().sortedByDescending{it.score}
                                    status="扫描完成：市场列表 ${quotes.size} 只，技术分析成功 ${signals.size} 只。行情可能延迟或缺失。"
                                }catch(e:Exception){status="扫描失败：${e.message?: "网络或接口错误"}"}
                                finally{loading=false}
                            }
                        }){Text(if(loading)"扫描中…" else "开始扫描")}
                        Text(status,style=MaterialTheme.typography.bodySmall)
                        if(signals.isNotEmpty()){
                            Text("按规则匹配分排序 · 最高100分",style=MaterialTheme.typography.titleSmall)
                            LazyColumn(Modifier.weight(1f)){
                                items(signals,key={it.quote.code}){s->
                                    ElevatedCard(Modifier.fillMaxWidth().padding(vertical=3.dp)){
                                        Column(Modifier.padding(10.dp)){
                                            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween){
                                                Text("${s.quote.name} ${s.quote.code}",style=MaterialTheme.typography.titleMedium)
                                                Text("${s.score}/100分",color=if(s.score>=70)MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                                            }
                                            Text(String.format(Locale.CHINA,"现价 %.2f  涨跌 %.2f%%  成交额 %.2f亿",s.quote.price,s.quote.change,s.quote.amount))
                                            Text(String.format(Locale.CHINA,"MA5 %.2f  MA10 %.2f  MA20 %.2f  MA60 %.2f",s.ma5,s.ma10,s.ma20,s.ma60))
                                            Text(String.format(Locale.CHINA,"MACD DIF %.3f / DEA %.3f  量比 %.2f",s.dif,s.dea,s.volumeRatio))
                                            Text(if(s.reasons.isEmpty())"暂不符合主要趋势条件" else s.reasons.joinToString("；"),style=MaterialTheme.typography.bodySmall)
                                            TextButton(onClick={saveFav((favorites+"${s.quote.code} ${s.quote.name}").distinct())}){Text("加入自选")}
                                        }
                                    }
                                }
                            }
                        }
                    }
                    1->{
                        Text("自选股（自动保存在本机）",style=MaterialTheme.typography.titleLarge)
                        Row(verticalAlignment=Alignment.CenterVertically){
                            OutlinedTextField(code,{code=it},Modifier.weight(1f),label={Text("输入代码或名称")})
                            Spacer(Modifier.width(6.dp))
                            Button(onClick={if(code.isNotBlank())saveFav((favorites+code.trim()).distinct());code=""}){Text("添加")}
                        }
                        LazyColumn{items(favorites){f->Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween,verticalAlignment=Alignment.CenterVertically){Text(f,Modifier.padding(8.dp));TextButton(onClick={saveFav(favorites-f)}){Text("删除")}}}}
                    }
                    2->{
                        Text("交易风险计算器",style=MaterialTheme.typography.titleLarge)
                        OutlinedTextField(capital,{capital=it},label={Text("账户资金（元）")},modifier=Modifier.fillMaxWidth())
                        OutlinedTextField(riskPct,{riskPct=it},label={Text("单笔风险比例（%）")},modifier=Modifier.fillMaxWidth())
                        OutlinedTextField(entry,{entry=it},label={Text("计划买入价（元）")},modifier=Modifier.fillMaxWidth())
                        OutlinedTextField(stop,{stop=it},label={Text("计划止损价（元）")},modifier=Modifier.fillMaxWidth())
                        OutlinedTextField(target,{target=it},label={Text("计划目标价（元）")},modifier=Modifier.fillMaxWidth())
                        val funds=capital.toDoubleOrNull()?:0.0;val risk=(riskPct.toDoubleOrNull()?:0.0).coerceIn(0.0,100.0)
                        val e=entry.toDoubleOrNull()?:0.0;val st=stop.toDoubleOrNull()?:0.0;val t=target.toDoubleOrNull()?:0.0
                        val maxLoss=funds*risk/100;val perShare=e-st
                        val shares=if(e>st&&st>0)(maxLoss/perShare).toInt()/100*100 else 0
                        val cost=shares*e;val rr=if(e>st)(t-e)/(e-st) else 0.0
                        Divider(Modifier.padding(vertical=8.dp))
                        Text("单笔最大计划亏损：%.2f元".format(maxLoss))
                        Text("参考股数：$shares 股（按100股整数手向下取整）")
                        Text("参考占用资金：%.2f元".format(cost))
                        Text("计划盈亏比：%.2f".format(rr))
                        Text("以上为数学估算，未计手续费、滑点、跳空和涨跌停无法成交风险。")
                    }
                    else->{
                        Text("版本说明与风险提示",style=MaterialTheme.typography.titleLarge)
                        Text("本版功能：公开行情列表、候选股日K线MA5/10/20/60、MACD DIF/DEA、近5日量能比较、规则评分、自选股本地保存、仓位与盈亏比计算。")
                        Spacer(Modifier.height(8.dp))
                        Text("限制：行情来自东方财富公开网页接口，可能延迟、限流、变更或在部分网络不可用；技术指标仅对成交额等条件筛出的最多60只候选股计算，不等于对全市场每只股票完成技术分析。评分是规则匹配分，不是上涨概率。")
                        Spacer(Modifier.height(8.dp))
                        Text("不自动交易，不连接券商账户，不保证收益。请核对行情和交易规则，先用模拟交易验证。")
                    }
                }
            }
        }
    }
}
