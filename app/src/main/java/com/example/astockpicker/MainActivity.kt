package com.example.astockpicker

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.clickable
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
data class Signal(val quote:Quote,val score:Int,val ma5:Double,val ma10:Double,val ma20:Double,val ma60:Double,val dif:Double,val dea:Double,val histogram:Double,val volumeRatio:Double,val breakout:Boolean,val pullback:Boolean,val trendUp:Boolean,val strongPullback:Boolean,val stabilized:Boolean,val pullbackGrade:String,val setup:String,val riskNote:String,val reasons:List<String>,val pullbackReasons:List<String>)

class MainActivity:ComponentActivity(){
    override fun onCreate(savedInstanceState:Bundle?){super.onCreate(savedInstanceState);setContent{PickerApp(this)}}
}

private fun openEastMoney(context:Context,code:String){
    val packageNames=listOf("com.eastmoney.android.newyork","com.eastmoney.android.berlin")
    val marketPrefix=when{
        code.startsWith("6")||code.startsWith("9")->"sh"
        code.startsWith("4")||code.startsWith("8")->"bj"
        else->"sz"
    }
    val stockUrl="https://quote.eastmoney.com/${marketPrefix}${code}.html"
    try{
        var openedDetail=false
        for(pkg in packageNames){
            val detailIntent=Intent(Intent.ACTION_VIEW,Uri.parse(stockUrl)).setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if(detailIntent.resolveActivity(context.packageManager)!=null){
                context.startActivity(detailIntent)
                openedDetail=true
                break
            }
        }
        if(!openedDetail){
            val installed=packageNames.firstNotNullOfOrNull{pkg->context.packageManager.getLaunchIntentForPackage(pkg)?.let{pkg to it}}
            if(installed!=null){
                context.startActivity(installed.second.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                Toast.makeText(context,"已打开东方财富（${installed.first}），但该版本尚未确认支持外部个股直达，请搜索：${code}",Toast.LENGTH_LONG).show()
            }else Toast.makeText(context,"未检测到支持的东方财富App版本，请确认已安装官方App",Toast.LENGTH_LONG).show()
        }
    }catch(e:Exception){
        Toast.makeText(context,"无法打开东方财富：${e.message?: "请稍后重试"}",Toast.LENGTH_LONG).show()
    }
}

private fun httpText(url:String):String {
    var lastError:Exception?=null
    // 东方财富行情列表增加延迟域名备用；禁用gzip，降低移动网络压缩响应被截断导致EOF的概率。
    val urls=if(url.contains("push2.eastmoney.com")) listOf(url,url.replace("push2.eastmoney.com","push2delay.eastmoney.com")) else listOf(url)
    var totalAttempts=0
    for(candidate in urls){
        for(attempt in 0..2){
            totalAttempts++
            var c:HttpURLConnection?=null
            try {
                c=(URL(candidate).openConnection() as HttpURLConnection).apply {
                    requestMethod="GET"
                    connectTimeout=15000
                    readTimeout=25000
                    instanceFollowRedirects=true
                    useCaches=false
                    setRequestProperty("Connection","close")
                    setRequestProperty("Cache-Control","no-cache")
                    setRequestProperty("Accept-Encoding","identity")
                    setRequestProperty("User-Agent","Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36")
                    setRequestProperty("Referer",if(candidate.contains("eastmoney.com")) "https://quote.eastmoney.com/" else "https://finance.sina.com.cn/")
                    setRequestProperty("Accept","application/json,text/plain,*/*")
                }
                val code=c.responseCode
                if(code !in 200..299){
                    val error=IllegalStateException("HTTP $code（${URL(candidate).host}）")
                    if(code !in listOf(408,429,500,502,503,504)) throw error
                    lastError=error
                } else {
                    val body=c.inputStream.bufferedReader(Charsets.UTF_8).use{it.readText()}
                    if(body.isBlank()) throw IllegalStateException("服务器返回空内容（${URL(candidate).host}）")
                    return body
                }
            } catch(e:Exception) {
                lastError=IllegalStateException("${URL(candidate).host}：${e.message?:e.javaClass.simpleName}",e)
            } finally {
                c?.disconnect()
            }
            if(attempt<2) Thread.sleep(700L*(attempt+1))
        }
    }
    throw IllegalStateException("请求失败（共${totalAttempts}次尝试）：${lastError?.message?: "网络连接中断"}",lastError)
}

private suspend fun fetchMarket():List<Quote> = withContext(Dispatchers.IO){
    val fs=URLEncoder.encode("m:0+t:6,m:0+t:80,m:1+t:2,m:1+t:23","UTF-8")
    val fields="f2,f3,f6,f8,f12,f14"
    val all=linkedMapOf<String,Quote>()
    var rawRows=0
    var reportedTotal=-1
    // 东方财富行情列表按每页100条分页，最多读取60页，并核对接口报告的总条数。
    for(page in 1..60){
        val pageUrl="https://push2.eastmoney.com/api/qt/clist/get?pn=$page&pz=100&po=1&np=1&fltt=2&invt=2&fid=f6&fs=$fs&fields=$fields"
        var raw:String?=null
        var lastError:Exception?=null
        for(attempt in 0..2){
            try{raw=httpText(pageUrl);lastError=null;break}
            catch(e:Exception){lastError=e;if(attempt<2)Thread.sleep(500L*(attempt+1))}
        }
        if(raw==null)throw(lastError?:IllegalStateException("行情第${page}页获取失败"))
        val data=JSONObject(raw).optJSONObject("data")?:throw IllegalStateException("行情第${page}页缺少data字段")
        val diff=data.optJSONArray("diff")?:throw IllegalStateException("行情第${page}页缺少diff字段")
        if(page==1)reportedTotal=data.optInt("total",-1)
        if(diff.length()==0)break
        rawRows+=diff.length()
        for(i in 0 until diff.length()){
            val o=diff.optJSONObject(i)?:continue
            val code=o.optString("f12");val name=o.optString("f14")
            val p=o.optDouble("f2",Double.NaN);val ch=o.optDouble("f3",Double.NaN)
            val amount=o.optDouble("f6",0.0)/100000000.0;val turn=o.optDouble("f8",0.0)
            if(code.matches(Regex("\\d{6}")) && name.isNotBlank() && p.isFinite() && p>0 && ch.isFinite() && !name.contains("ST",true) && !name.contains("退")) {
                all[code]=Quote(code,name,p,ch,amount,turn)
            }
        }
        if(diff.length()<100)break
    }
    if(reportedTotal>0 && rawRows<reportedTotal)throw IllegalStateException("行情分页不完整：接口报告${reportedTotal}条，实际读取${rawRows}条，请稍后重试")
    all.values.toList()
}

private fun marketCode(code:String):String = when {
    code.startsWith("6") || code.startsWith("9") -> "sh$code"
    code.startsWith("4") || code.startsWith("8") -> "bj$code"
    else -> "sz$code"
}
private fun fetchEastMoneyKlines(q:Quote):JSONArray {
    val market=if(q.code.startsWith("6")||q.code.startsWith("9")) "1" else "0"
    val secid="$market.${q.code}"
    val url="https://push2his.eastmoney.com/api/qt/stock/kline/get?secid=$secid&klt=101&fqt=1&lmt=100&end=20500101&iscca=1&fields1=f1,f2,f3,f4,f5,f6&fields2=f51,f52,f53,f54,f55,f56,f57,f58,f59,f60,f61"
    val arr=JSONObject(httpText(url)).optJSONObject("data")?.optJSONArray("klines") ?: throw IllegalStateException("东方财富未返回日K线")
    if(arr.length()<60)throw IllegalStateException("东方财富日K线不足60根")
    return arr
}
private fun fetchSinaKlines(q:Quote):JSONArray {
    val symbol=marketCode(q.code)
    val url="https://money.finance.sina.com.cn/quotes_service/api/json_v2.php/CN_MarketData.getKLineData?symbol=$symbol&scale=240&ma=no&datalen=100"
    val source=JSONArray(httpText(url))
    if(source.length()<60)throw IllegalStateException("新浪日K线不足60根")
    val normalized=JSONArray()
    for(i in 0 until source.length()){
        val row=source.optJSONObject(i)?:continue
        val date=row.optString("day");val open=row.optString("open");val close=row.optString("close")
        val high=row.optString("high");val low=row.optString("low");val volume=row.optString("volume")
        if(date.isNotBlank()&&open.isNotBlank()&&close.isNotBlank())normalized.put("$date,$open,$close,$high,$low,$volume")
    }
    if(normalized.length()<60)throw IllegalStateException("新浪有效日K线不足60根")
    return normalized
}
private fun fetchTencentKlines(q:Quote):JSONArray {
    val symbol=marketCode(q.code)
    val param=URLEncoder.encode("$symbol,day,,,100,qfq","UTF-8")
    val root=JSONObject(httpText("https://web.ifzq.gtimg.cn/appstock/app/fqkline/get?param=$param"))
    val data=root.optJSONObject("data")?:throw IllegalStateException("腾讯日K线缺少data")
    val stock=data.optJSONObject(symbol)?:throw IllegalStateException("腾讯未返回该股票日K线")
    val source=stock.optJSONArray("qfqday")?:stock.optJSONArray("day")?:throw IllegalStateException("腾讯未返回日线数组")
    if(source.length()<60)throw IllegalStateException("腾讯日K线不足60根")
    val normalized=JSONArray()
    for(i in 0 until source.length()){
        val row=source.optJSONArray(i)?:continue
        if(row.length()>=6)normalized.put("${row.optString(0)},${row.optString(1)},${row.optString(2)},${row.optString(3)},${row.optString(4)},${row.optString(5)}")
    }
    if(normalized.length()<60)throw IllegalStateException("腾讯有效日K线不足60根")
    return normalized
}
private fun loadKlinesWithFallback(q:Quote,context:Context):JSONArray {
    val prefs=context.getSharedPreferences("picker_kline_cache",Context.MODE_PRIVATE)
    val key="daily_${q.code}";val now=System.currentTimeMillis()
    val cached=prefs.getString(key,null)
    if(cached!=null)try{
        val obj=JSONObject(cached);val age=now-obj.optLong("time",0L);val rows=JSONArray(obj.optString("rows","[]"))
        if(age in 0..600000L&&rows.length()>=60)return rows
    }catch(_:Exception){}
    val errors=mutableListOf<String>()
    val providers=listOf<Pair<String,()->JSONArray>>("东方财富" to {fetchEastMoneyKlines(q)},"新浪财经" to {fetchSinaKlines(q)},"腾讯财经" to {fetchTencentKlines(q)})
    for((name,provider) in providers)try{
        val rows=provider()
        if(rows.length()>=60){
            prefs.edit().putString(key,JSONObject().put("time",now).put("rows",rows.toString()).toString()).apply()
            return rows
        }
    }catch(e:Exception){errors.add("$name：${e.message?:e.javaClass.simpleName}")}
    throw IllegalStateException(errors.joinToString("；").ifBlank{"所有日K线数据源均不可用"})
}
private suspend fun fetchSignal(q:Quote,context:Context):Signal?=withContext(Dispatchers.IO){
    val arr=loadKlinesWithFallback(q,context)
    val closes=mutableListOf<Double>();val volumes=mutableListOf<Double>();val highs=mutableListOf<Double>();val lows=mutableListOf<Double>();val opens=mutableListOf<Double>()
    for(i in 0 until arr.length()){
        val parts=arr.optString(i).split(",")
        if(parts.size<6)continue
        val open=parts[1].toDoubleOrNull()?:continue;val close=parts[2].toDoubleOrNull()?:continue
        val high=parts[3].toDoubleOrNull()?:close;val low=parts[4].toDoubleOrNull()?:close;val vol=parts[5].toDoubleOrNull()?:0.0
        if(close>0){closes.add(close);opens.add(open);highs.add(high);lows.add(low);volumes.add(vol)}
    }
    if(closes.size<60)throw IllegalStateException("有效日线不足60根（${q.code}）")
    // 日线价格和均线统一使用同一组前复权收盘价，避免拿未复权现价比较复权均线。
    fun ma(values:List<Double>,n:Int)=values.takeLast(n).average()
    fun ema(values:List<Double>,period:Int):List<Double>{
        val k=2.0/(period+1);val out=mutableListOf<Double>();var e=values.first()
        for(v in values){e=v*k+e*(1-k);out.add(e)}
        return out
    }
    val e12=ema(closes,12);val e26=ema(closes,26)
    val difs=closes.indices.map{e12[it]-e26[it]}
    val deas=ema(difs,9)
    val hist=difs.indices.map{difs[it]-deas[it]}
    val dif=difs.last();val dea=deas.last();val histogram=hist.last()
    val avgVol=volumes.takeLast(6).dropLast(1).average().coerceAtLeast(1.0)
    val vr=volumes.last()/avgVol
    val m5=ma(closes,5);val m10=ma(closes,10);val m20=ma(closes,20);val m60=ma(closes,60)
    val prevM20=ma(closes.dropLast(1),20)
    val close=closes.last()
    val priorHigh=highs.dropLast(1).takeLast(20).maxOrNull()?:close
    val breakout=close>priorHigh
    val nearMa10=kotlin.math.abs(close-m10)/m10<=0.025
    val nearMa20=kotlin.math.abs(close-m20)/m20<=0.025
    val pullback=close>m20 && (nearMa10||nearMa20) && vr<1.15
    val trendUp=close>m20 && m5>m10 && m10>m20 && m20>m60 && m20>prevM20
    val prior10Return=if(closes.size>=11)(closes[closes.size-2]/closes[closes.size-11]-1)*100 else 0.0
    val supportDistance=minOf(kotlin.math.abs(lows.last()-m10)/m10,kotlin.math.abs(lows.last()-m20)/m20)
    val touchedSupport=supportDistance<=0.025 && close>=m20*0.985
    val recentVol=volumes.takeLast(3).average()
    val baseVol=volumes.dropLast(3).takeLast(5).average().coerceAtLeast(1.0)
    val volumeContract=recentVol<baseVol*0.90
    val prevClose=closes[closes.lastIndex-1]
    val candleRange=(highs.last()-lows.last()).coerceAtLeast(0.0001)
    val lowerShadow=minOf(opens.last(),close)-lows.last()
    val bullishCandle=close>opens.last() && close>=prevClose
    val hammer=lowerShadow/candleRange>=0.35 && close>prevClose && close>=m20*0.985
    val stabilized=bullishCandle||hammer
    val strongPullback=trendUp && prior10Return>=8.0 && touchedSupport && volumeContract
    val pullbackGrade=when{strongPullback&&stabilized->"A级·回踩起稳";strongPullback->"B级·等待确认";trendUp&&touchedSupport->"C级·支撑观察";else->"D级·不符合"}
    val pullbackReasons=mutableListOf<String>()
    if(trendUp)pullbackReasons.add("均线多头且MA20向上")
    if(prior10Return>=8.0)pullbackReasons.add("前10日上涨 %.1f%%".format(prior10Return))
    if(touchedSupport)pullbackReasons.add("回踩MA10/MA20支撑区")
    if(volumeContract)pullbackReasons.add("近3日均量较此前5日萎缩")
    if(stabilized)pullbackReasons.add(if(hammer)"出现长下影止跌形态" else "阳线收复且收盘转强")
    val histogramRising=hist.size>=3 && hist.last()>hist[hist.lastIndex-1] && hist[hist.lastIndex-1]>=hist[hist.lastIndex-2]
    val macdCross=hist.size>=2 && hist.last()>0 && hist[hist.lastIndex-1]<=0
    val fiveDayReturn=if(closes.size>=6)(close/closes[closes.size-6]-1)*100 else 0.0
    val reasons=mutableListOf<String>();var score=0
    // 趋势结构：25分
    if(close>m20){score+=7;reasons.add("收盘价站上MA20")}
    if(m5>m10){score+=5;reasons.add("MA5高于MA10")}
    if(m10>m20){score+=5;reasons.add("MA10高于MA20")}
    if(m20>m60){score+=4;reasons.add("MA20高于MA60")}
    if(m20>prevM20){score+=4;reasons.add("MA20向上")}
    // 量价结构：20分
    if(breakout){score+=12;reasons.add("收盘突破前20日高点")}
    if(vr in 1.2..3.0){score+=8;reasons.add("成交量温和放大")}
    // 买点形态：20分
    if(breakout){score+=15;reasons.add("平台突破形态")}
    else if(pullback){score+=12;reasons.add("缩量回踩均线")}
    if(nearMa10||nearMa20){score+=5;reasons.add("价格接近短中期均线")}
    // MACD动能：10分
    if(dif>dea){score+=6;reasons.add("MACD处于多头")}
    if(histogramRising){score+=4;reasons.add("MACD柱体连续改善")}
    if(macdCross)reasons.add("MACD近期金叉")
    // 流动性与风险条件：25分
    if(q.amount>=3.0){score+=8;reasons.add("成交额达到3亿元")}
    if(q.turnover in 1.0..15.0){score+=7;reasons.add("换手率处于适中区间")}
    if(q.change in -1.0..5.0){score+=5;reasons.add("当日涨跌幅未明显过热")}
    if(fiveDayReturn<20.0){score+=5;reasons.add("近5日涨幅未超过20%")}
    val riskNote=when{
        fiveDayReturn>=20.0 -> "近5日涨幅偏大，谨防追高"
        vr>4.0 -> "成交量异常放大，注意分歧风险"
        q.turnover>20.0 -> "换手率偏高，波动风险较大"
        else -> "仍需结合大盘、板块和盘中走势判断"
    }
    val setup=when{
        breakout && score>=70 -> "平台突破关注"
        strongPullback && stabilized -> "强势回踩已起稳"
        strongPullback -> "强势回踩等待确认"
        pullback && score>=65 -> "缩量回踩关注"
        trendUp && score>=65 -> "趋势跟踪"
        else -> "观察等待"
    }
    Signal(q,score,m5,m10,m20,m60,dif,dea,histogram,vr,breakout,pullback,trendUp,strongPullback,stabilized,pullbackGrade,setup,riskNote,reasons,pullbackReasons)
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
            NavigationBar{listOf("智能选股","强势回踩","自选股","风险计算","说明").forEachIndexed{i,s->NavigationBarItem(selected=tab==i,onClick={tab=i},label={Text(s)},icon={})}}
        }){padding->
            Column(Modifier.padding(padding).padding(12.dp).fillMaxSize()){
                when(tab){
                    0->{
                        Text("沪深A股短线扫描",style=MaterialTheme.typography.titleLarge)
                        Text("东方财富主行情，新浪/腾讯日K线备用；自动缓存有效日线，再计算MA与MACD。")
                        Spacer(Modifier.height(8.dp))
                        Button(enabled=!loading,onClick={
                            loading=true;status="正在获取市场列表…";signals=emptyList()
                            scope.launch{
                                try{
                                    quotes=fetchMarket()
                                    if(quotes.isEmpty()) error("行情列表为空")
                                    val candidates=quotes.filter{it.amount>=0.5&&it.change in -5.0..8.0&&it.turnover>=0.3}.sortedByDescending{it.amount}.take(1000)
                                    if(candidates.isEmpty()) error("行情已获取（${quotes.size}只），但当前成交额、涨跌幅和换手率条件下没有候选股；可稍后重试")
                                    status="行情列表 ${quotes.size} 只；初筛候选 ${candidates.size} 只。开始分批分析…"
                                    val sem=Semaphore(3)
                                    val results=mutableListOf<Signal>()
                                    val failureCounts=linkedMapOf<String,Int>()
                                    var attempted=0
                                    candidates.chunked(30).forEachIndexed{batchIndex,batch->
                                        val batchResults=coroutineScope{
                                            batch.map{q->async{
                                                sem.withPermit{
                                                    try{
                                                        val result=withTimeoutOrNull(40000L){
                                                            var signal:Signal?=null
                                                            var lastError:Exception?=null
                                                            repeat(2){
                                                                if(signal==null){
                                                                    try{signal=fetchSignal(q,context)}
                                                                    catch(e:kotlinx.coroutines.CancellationException){throw e}
                                                                    catch(e:Exception){lastError=e}
                                                                }
                                                            }
                                                            signal to (lastError?.message)
                                                        }
                                                        result?: (null to "单只分析超时")
                                                    }catch(e:kotlinx.coroutines.CancellationException){throw e}
                                                    catch(e:Exception){null to (e.message?:e.javaClass.simpleName)}
                                                }
                                            }}.awaitAll()
                                        }
                                        batchResults.forEach{(signal,error)->
                                            if(signal!=null)results.add(signal!!)
                                            else{
                                                val reason=error?: "日线数据为空"
                                                val key=reason.take(70)
                                                failureCounts[key]=(failureCounts[key]?:0)+1
                                            }
                                        }
                                        attempted+=batch.size
                                        signals=results.sortedByDescending{it.score}
                                        val failed=attempted-results.size
                                        val commonFailure=failureCounts.maxByOrNull{it.value}?.let{"；主要失败原因：${it.key}（${it.value}只）"}?:""
                                        status="扫描中：已处理 $attempted/${candidates.size} 只，成功 ${results.size} 只，失败 $failed 只（第 ${batchIndex+1}/${(candidates.size+29)/30} 批）$commonFailure"
                                    }
                                    signals=results.sortedByDescending{it.score}
                                    val commonFailure=failureCounts.maxByOrNull{it.value}?.let{"；主要失败原因：${it.key}（${it.value}只）"}?:""
                                    status="扫描完成：行情列表 ${quotes.size} 只，初筛候选 ${candidates.size} 只，技术分析成功 ${signals.size} 只，失败 ${candidates.size-signals.size} 只$commonFailure。可点击个股查看东方财富。"
                                }catch(e:Exception){status="扫描失败：${e.message?: "网络或接口错误"}"}
                                finally{loading=false}
                            }
                        }){Text(if(loading)"扫描中…" else "开始扫描")}
                        Text(status,style=MaterialTheme.typography.bodySmall)
                        if(signals.isNotEmpty()){
                            Text("综合规则评分排序 · 满分100分（不是上涨概率）",style=MaterialTheme.typography.titleSmall)
                            LazyColumn(Modifier.weight(1f)){
                                items(signals,key={it.quote.code}){s->
                                    ElevatedCard(Modifier.fillMaxWidth().padding(vertical=3.dp).clickable{openEastMoney(context,s.quote.code)}){
                                        Column(Modifier.padding(10.dp)){
                                            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween){
                                                Text("${s.quote.name} ${s.quote.code}",style=MaterialTheme.typography.titleMedium,modifier=Modifier.clickable{openEastMoney(context,s.quote.code)})
                                                Text("${s.score}/100分",color=if(s.score>=70)MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                                            }
                                            Text(s.setup,style=MaterialTheme.typography.titleSmall,color=MaterialTheme.colorScheme.primary)
                                            Text(String.format(Locale.CHINA,"现价 %.2f  涨跌 %.2f%%  成交额 %.2f亿  换手 %.2f%%",s.quote.price,s.quote.change,s.quote.amount,s.quote.turnover))
                                            Text(String.format(Locale.CHINA,"MA5 %.2f  MA10 %.2f  MA20 %.2f  MA60 %.2f",s.ma5,s.ma10,s.ma20,s.ma60))
                                            Text(String.format(Locale.CHINA,"MACD DIF %.3f / DEA %.3f / 柱体 %.3f  量比 %.2f",s.dif,s.dea,s.histogram,s.volumeRatio))
                                            Text(s.riskNote,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.error)
                                            Text(if(s.reasons.isEmpty())"暂不符合主要趋势条件" else s.reasons.joinToString("；"),style=MaterialTheme.typography.bodySmall)
                                            TextButton(onClick={saveFav((favorites+"${s.quote.code} ${s.quote.name}").distinct())}){Text("加入自选")}
                                            TextButton(onClick={openEastMoney(context,s.quote.code)}){Text("东方财富看K线")}
                                        }
                                    }
                                }
                            }
                        }
                    }
                    1->{
                        Text("强势回踩起稳 · 独立策略",style=MaterialTheme.typography.titleLarge)
                        Text("先看强趋势，再看缩量回踩，最后等待K线企稳确认。A/B/C/D为形态等级，不代表收益概率。",style=MaterialTheme.typography.bodySmall)
                        val pullbackSignals=signals.filter{it.pullbackGrade!="D级·不符合"}.sortedWith(compareBy<Signal>{when(it.pullbackGrade){"A级·回踩起稳"->0;"B级·等待确认"->1;else->2}}.thenByDescending{it.score})
                        if(pullbackSignals.isEmpty()) Text("暂无符合条件的股票。请先到“智能选股”点击开始扫描。")
                        else LazyColumn(Modifier.weight(1f)){
                            items(pullbackSignals,key={it.quote.code}){s->
                                ElevatedCard(Modifier.fillMaxWidth().padding(vertical=3.dp)){
                                    Column(Modifier.padding(10.dp)){
                                        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween){
                                            Text("${s.quote.name} ${s.quote.code}",style=MaterialTheme.typography.titleMedium,modifier=Modifier.clickable{openEastMoney(context,s.quote.code)})
                                            Text(s.pullbackGrade,color=if(s.stabilized)MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                                        }
                                        Text(String.format(Locale.CHINA,"现价 %.2f  涨跌 %.2f%%  量比 %.2f",s.quote.price,s.quote.change,s.volumeRatio))
                                        Text(String.format(Locale.CHINA,"MA10 %.2f  MA20 %.2f  综合分 %d/100",s.ma10,s.ma20,s.score))
                                        Text(if(s.pullbackReasons.isEmpty())"尚未满足完整条件" else s.pullbackReasons.joinToString("；"),style=MaterialTheme.typography.bodySmall)
                                        Text(s.riskNote,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.error)
                                        TextButton(onClick={saveFav((favorites+"${s.quote.code} ${s.quote.name}").distinct())}){Text("加入自选")}
                                            TextButton(onClick={openEastMoney(context,s.quote.code)}){Text("东方财富看K线")}
                                    }
                                }
                            }
                        }
                    }
                    2->{
                        Text("自选股（自动保存在本机）",style=MaterialTheme.typography.titleLarge)
                        Row(verticalAlignment=Alignment.CenterVertically){
                            OutlinedTextField(code,{code=it},Modifier.weight(1f),label={Text("输入代码或名称")})
                            Spacer(Modifier.width(6.dp))
                            Button(onClick={if(code.isNotBlank())saveFav((favorites+code.trim()).distinct());code=""}){Text("添加")}
                        }
                        LazyColumn{items(favorites){f->Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween,verticalAlignment=Alignment.CenterVertically){Text(f,Modifier.padding(8.dp));TextButton(onClick={saveFav(favorites-f)}){Text("删除")}}}}
                    }
                    3->{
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
                        Text("本版功能：公开行情列表、东方财富/新浪/腾讯三路日K线容灾、10分钟本地缓存、最多1000只候选股日线分析、MA趋势、MACD柱体改善与金叉提示、20日平台突破、缩量均线回踩、量比、综合评分、自选股本地保存、仓位与盈亏比计算。")
                        Spacer(Modifier.height(8.dp))
                        Text("限制：行情来自公开网页接口，可能延迟、限流、变更或在部分网络不可用；备用源与缓存只能提高可用性，不能保证始终成功；技术指标仅对成交额等条件筛出的最多1000只候选股计算，不等于对全市场每只股票完成技术分析。评分是规则匹配分，不是上涨概率；目前未接入板块强度数据，也未完成历史回测。")
                        Spacer(Modifier.height(8.dp))
                        Text("不自动交易，不连接券商账户，不保证收益。请核对行情和交易规则，先用模拟交易验证。")
                    }
                }
            }
        }
    }
}
