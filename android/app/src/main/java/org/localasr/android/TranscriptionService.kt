package org.localasr.android
import android.app.Activity
import android.os.Bundle
import android.content.Intent
import android.net.Uri
import android.media.MediaExtractor
import android.media.MediaCodec
import android.media.MediaFormat
import android.widget.*
import android.view.ViewGroup
import com.k2fsa.sherpa.onnx.*
import java.nio.ByteOrder
import java.util.Locale

import android.app.Service
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.os.IBinder
import android.os.PowerManager
import android.os.Build
import android.os.SystemClock
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class TranscriptionService: Service() {
 data class Snapshot(val running:Boolean=false,val status:String="请选择录音或视频",val progress:Int=0,val output:String="",val results:Map<String,String> = emptyMap())
 companion object {
  @Volatile var snapshot=Snapshot()
   private set
  private const val CHANNEL="localasr_transcription"
  private const val ID=173
  const val STOP="org.localasr.android.STOP"
  const val PARALLEL="parallel_npu"
  const val SCHEDULE="npu_schedule"
  const val PERF="htp_performance"
  const val DIAGNOSTICS="实时运行诊断.tsv"
  const val PREPARE="org.localasr.android.PREPARE"
 }
 @Volatile private var cancelled=false
 private var worker:Thread?=null
 @Volatile private var wake:PowerManager.WakeLock?=null
 private val wakeGuard=Any()
 private var watchdog:ScheduledExecutorService?=null
 private val activeChunks=ConcurrentHashMap<String,Pair<Long,Long>>()
 private val stallLogged=ConcurrentHashMap<String,Long>()
 private val pm get()=getSystemService(PowerManager::class.java)
 private val diagLock=Any()
 private val diag get()=File(filesDir,DIAGNOSTICS)
 @Volatile private var monitoring=false
 private var registered=false
 private var lastNotify=0L
 private val screenEvents=object:BroadcastReceiver(){
  override fun onReceive(context:Context?,intent:Intent?){event("SCREEN",intent?.action?:"unknown")}
 }
 private fun event(kind:String,detail:String,model:String="",audio:Double=0.0,wall:Long=0,awake:Long=0){
  if(!monitoring)return
  val line=listOf(System.currentTimeMillis(),SystemClock.elapsedRealtime(),SystemClock.uptimeMillis(),pm.isInteractive,pm.isDeviceIdleMode,pm.isIgnoringBatteryOptimizations(packageName),wake?.isHeld==true,kind,model,String.format(Locale.US,"%.3f",audio),wall,awake,detail.replace('\t',' ').replace('\n',' ')).joinToString("\t")+"\n"
  synchronized(diagLock){try{diag.appendText(line)}catch(_:Exception){}}
 }
 private fun beginDiagnostics(){
  synchronized(diagLock){diag.writeText("epoch_ms\telapsed_ms\tuptime_ms\tscreen_interactive\tdoze\tbattery_allowlist\twakelock_held\tevent\tmodel\taudio_end_seconds\twall_ms\tawake_ms\tdetail\n")}
  monitoring=true;event("START","task started")
  var previousWall=SystemClock.elapsedRealtime();var previousAwake=SystemClock.uptimeMillis()
  watchdog=Executors.newSingleThreadScheduledExecutor().also { scheduler ->
   scheduler.scheduleWithFixedDelay({
    try{
     if(!monitoring||cancelled)return@scheduleWithFixedDelay
     val wall=SystemClock.elapsedRealtime();val awake=SystemClock.uptimeMillis()
     val slept=((wall-previousWall)-(awake-previousAwake)).coerceAtLeast(0)
     previousWall=wall;previousAwake=awake
     if(slept>=1000)event("SYSTEM_SUSPEND","elapsedRealtime advanced while uptime paused",wall=slept)
     synchronized(wakeGuard){
      if(monitoring&&!cancelled&&wake?.isHeld==false){wake?.acquire(6L*60*60*1000);event("WAKELOCK_REACQUIRED","lock had expired or was released")}
     }
     val rt=Runtime.getRuntime()
     val thermal=if(Build.VERSION.SDK_INT>=29)pm.currentThermalStatus else -1
     event("HEARTBEAT","thermal="+thermal+"; java_heap_used="+(rt.totalMemory()-rt.freeMemory())+"; java_heap_max="+rt.maxMemory()+"; active="+activeChunks.keys.joinToString(","))
     activeChunks.forEach{(name,times)->
      if(awake-times.second>=30_000&&(awake-(stallLogged[name]?:0L)>=30_000)){
       stallLogged[name]=awake
       event("STALL_SUSPECTED","native inference pending; no unsafe concurrent release",name,wall=wall-times.first,awake=awake-times.second)
      }
     }
    }catch(_:Exception){}
   },15,15,TimeUnit.SECONDS)
  }
 }

 private val manager get()=getSystemService(NotificationManager::class.java)
 override fun onBind(intent:Intent?):IBinder?=null
 override fun onCreate(){super.onCreate(); manager.createNotificationChannel(NotificationChannel(CHANNEL,"本地转录",NotificationManager.IMPORTANCE_LOW))
  val f=IntentFilter().apply{addAction(Intent.ACTION_SCREEN_ON);addAction(Intent.ACTION_SCREEN_OFF)}
  if(Build.VERSION.SDK_INT>=33)registerReceiver(screenEvents,f,Context.RECEIVER_NOT_EXPORTED) else registerReceiver(screenEvents,f)
  registered=true
 }
 private fun notification(s:Snapshot,ongoing:Boolean):Notification {
  val open=PendingIntent.getActivity(this,0,Intent(this,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
  val stop=PendingIntent.getService(this,1,Intent(this,TranscriptionService::class.java).setAction(STOP),PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
  val b=Notification.Builder(this,CHANNEL).setSmallIcon(android.R.drawable.ic_media_play).setContentTitle("LocalASR 本地转录").setContentText(s.status).setContentIntent(open).setOnlyAlertOnce(true).setOngoing(ongoing)
  if(ongoing)b.setProgress(100,s.progress,s.progress==0).addAction(Notification.Action.Builder(android.R.drawable.ic_delete,"停止",stop).build())
  return b.build()
 }
 override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int {
  if(intent?.action==STOP){cancelled=true;if(worker==null)stopSelf();return START_NOT_STICKY}
  if(worker!=null)return START_NOT_STICKY
  val u=intent?.data
  val preparing=intent?.action==PREPARE
  if(u==null&&!preparing){stopSelf();return START_NOT_STICKY}
  cancelled=false
  snapshot=Snapshot(true,if(preparing)"解压内置 NPU 模型…" else "启动五模型 NPU 转录…")
  startForeground(ID,notification(snapshot,true))
  try {
   synchronized(wakeGuard){wake=pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"LocalASR:Transcription").apply {setReferenceCounted(false);acquire(6L*60*60*1000)}}
   val schedule=if(intent==null)0 else intent.getIntExtra(SCHEDULE,if(intent.getBooleanExtra(PARALLEL,false))2 else 0)
   worker=Thread { if(preparing)prepare() else process(requireNotNull(u),schedule,intent?.getBooleanExtra(PERF,true)!=false) }.also {it.start()}
  } catch(e:Throwable){snapshot=Snapshot(status="启动失败："+e.message);finish()}
  return START_NOT_STICKY
 }
 private fun checkCancelled(){if(cancelled)throw InterruptedException("已停止转录")}
 private fun finish(){
  event("FINISH",snapshot.status);monitoring=false
  watchdog?.shutdownNow();watchdog=null;activeChunks.clear();stallLogged.clear()
  synchronized(wakeGuard){try{wake?.let {if(it.isHeld)it.release()}}finally{wake=null}}
  stopForeground(STOP_FOREGROUND_REMOVE)
  try{manager.notify(ID+1,notification(snapshot,false))}catch(_:Exception){}
  stopSelf()
 }
 override fun onDestroy(){cancelled=true;event("DESTROY","service destroyed");monitoring=false;watchdog?.shutdownNow();if(registered){unregisterReceiver(screenEvents);registered=false};synchronized(wakeGuard){wake?.let {if(it.isHeld)it.release()};wake=null};super.onDestroy()}
 @Synchronized private fun update(message:String,pct:Int,preview:String=snapshot.output){
  snapshot=Snapshot(true,message,pct.coerceIn(0,99),preview)
  val now=SystemClock.elapsedRealtime();if(now-lastNotify>=1000){lastNotify=now;try{manager.notify(ID,notification(snapshot,true))}catch(_:Exception){}}
 }
 private fun prepare(){
  try{NpuModels.prepare(this,{checkCancelled()}){msg,pct->update(msg,pct)};snapshot=Snapshot(status="五个内置模型已就绪；无需联网",progress=100)}
  catch(e:Throwable){snapshot=Snapshot(status=if(cancelled)"本地解压已停止；已校验的模型保留" else "模型准备失败："+(e.message?:e.toString()))}
  finally{finish()}
 }
 private fun thermalPause(){
  if(Build.VERSION.SDK_INT<29)return
  val pm=getSystemService(PowerManager::class.java)
  val prior=snapshot.status;var paused=false
  while(pm.currentThermalStatus>=PowerManager.THERMAL_STATUS_SEVERE){
   checkCancelled();if(!paused){paused=true;event("THERMAL_PAUSE","thermal="+pm.currentThermalStatus);update("设备温度过高，自动等待降温",snapshot.progress)}
   Thread.sleep(1000)
  }
  if(paused){event("THERMAL_RESUME","thermal="+pm.currentThermalStatus);update(prior,snapshot.progress)}
 }
 private fun ts(v:Double):String {val n=(v*1000).toLong();return String.format(Locale.US,"%02d:%02d:%02d,%03d",n/3600000,n/60000%60,n/1000%60,n%1000)}
 private fun clean(s:String)=s.replace(Regex("(^|[，。！？；、\\s])(?:嗯+|呃+|额+)(?=[，。！？；、\\s]|$)"),"$"+"1")
 data class Segment(val begin:Double,val end:Double)
 private data class Cached(val file:File?,val samples:FloatArray?,val count:Int,val rate:Int,val time:Segment)
 private fun process(u:Uri,schedule:Int,highPerformance:Boolean){
  val cache=File(cacheDir,"asr-pcm-session")
  try{
   beginDiagnostics()
   require(NpuModels.supported()){"设备不是 SM8850："+NpuModels.device()}
   require(NpuModels.allReady(this)){"请先安装五个 NPU 模型"}
   cache.deleteRecursively();require(cache.mkdirs()){"无法创建本地音频缓存"}
   val chunks=mutableListOf<Cached>()
   val ramLimit=minOf(64L*1024*1024,Runtime.getRuntime().maxMemory()/8)
   var ramBytes=0L
   var diskBytes=0L
   val times=mutableListOf<Segment>()
   val transcripts=MutableList<List<String>>(NpuModels.packs.size){emptyList()}
   val report=StringBuilder("设备：").appendLine(NpuModels.device()).appendLine("模型推理：QNN HTP / v81；实际后端和并行程度须真机验证。").appendLine("模式："+when(schedule){0->"智能并行";2->"全程双模型并行实验";else->"单模型顺序"})
   report.appendLine("HTP 高性能模式："+highPerformance).appendLine("Whisper：合并最多 3 个短分片，约 24–27 秒；统一时间窗投票。")
   val begin=SystemClock.elapsedRealtime()
   var seconds=0.0
   update("一次性解码音频，准备本地缓存…",0)
   decode(u){a,rate,total->
    checkCancelled()
    val start=seconds;seconds+=a.size.toDouble()/rate
    val seg=Segment(start,seconds);times.add(seg)
    val size=a.size*4L
    if(ramBytes+size<=ramLimit){
     chunks.add(Cached(null,a,a.size,rate,seg));ramBytes+=size
    }else{
     val f=File(cache,chunks.size.toString()+".pcm")
     require(cache.usableSpace>size+128_000_000L){"剩余空间不足，请至少留出 128 MB 缓存余量"}
     val bytes=ByteBuffer.allocate(a.size*4).order(ByteOrder.LITTLE_ENDIAN)
     bytes.asFloatBuffer().put(a);f.writeBytes(bytes.array())
     chunks.add(Cached(f,null,a.size,rate,seg));diskBytes+=size
    }
    if(chunks.size%8==0){event("CACHE_PROGRESS","decoded",audio=seconds);update("音频预解码 · "+ts(seconds),if(total>0)(seconds/total*5).toInt().coerceIn(0,5) else 0)}
   }
   require(chunks.isNotEmpty()){"没有可转录音频"}
   event("CACHE_READY",chunks.size.toString()+" segments; ram_bytes="+ramBytes+"; disk_bytes="+diskBytes,audio=seconds)
   report.appendLine("PCM 缓存：内存 "+ramBytes+" bytes；磁盘 "+diskBytes+" bytes")
   val windows=chunks.chunked(3).flatMap{group->if(group.all{it.rate==group[0].rate})listOf(group) else group.map{listOf(it)}}
   times.clear();times.addAll(windows.map{Segment(it.first().time.begin,it.last().time.end)})
   val completed=DoubleArray(NpuModels.packs.size)
   val modelStatus=Array(NpuModels.packs.size){"等待"}
   val elapsed=LongArray(NpuModels.packs.size)
   val progressLock=Any()
   val failure=AtomicBoolean(false)
   val initLock=Any()
   fun progress(index:Int,sec:Double,label:String,preview:String?=null){
    synchronized(progressLock){
     completed[index]=sec;modelStatus[index]=label
     val pct=5+(completed.sum()/(seconds*NpuModels.packs.size)*94).toInt().coerceIn(0,94)
     val text=NpuModels.packs.indices.joinToString("\n"){j->NpuModels.packs[j].name+" "+modelStatus[j]}+"\n最近进度更新："+java.text.SimpleDateFormat("HH:mm:ss",Locale.US).format(java.util.Date())
     update(text,pct,preview?:snapshot.output)
    }
   }
   fun runModel(index:Int){
    val pack=NpuModels.packs[index];val t0=SystemClock.elapsedRealtime()
    val out=mutableListOf<String>()
    try{
     checkCancelled();progress(index,0.0,"加载")
     event("MODEL_START","initializing",pack.name)
     val engine=synchronized(initLock){NpuModels.engine(this,pack,highPerformance)}
     engine.use{
      event("MODEL_READY","loaded",pack.name)
      fun infer(parts:List<Cached>):String {
       checkCancelled();if(failure.get())error("另一模型失败")
       thermalPause()
       val totalSamples=parts.sumOf{it.count}
       val a=if(parts.size==1&&parts[0].samples!=null)requireNotNull(parts[0].samples) else FloatArray(totalSamples).also{target->
        var offset=0
        for(chunk in parts){
         val samples=chunk.samples
         if(samples!=null)samples.copyInto(target,offset)
         else ByteBuffer.wrap(requireNotNull(chunk.file).readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(target,offset,chunk.count)
         offset+=chunk.count
        }
       }
       val w=SystemClock.elapsedRealtime();val up=SystemClock.uptimeMillis()
       event("CHUNK_START","inference begins",pack.name,parts.first().time.begin)
       activeChunks[pack.name]=Pair(w,up)
       val recognized=try{if(a.all{kotlin.math.abs(it)<0.000001f})"" else engine.recognize(a,parts.first().rate)}finally{activeChunks.remove(pack.name);stallLogged.remove(pack.name)}
       val wall=SystemClock.elapsedRealtime()-w;val awake=SystemClock.uptimeMillis()-up
       val end=parts.last().time.end
       event("CHUNK_END","inference done",pack.name,end,wall,awake)
       progress(index,end,ts(end).substringBefore(',')+" / "+ts(seconds).substringBefore(','),if(index==0)out.takeLast(30).joinToString("\n") else null)
       return recognized
      }
      for(window in windows){
       val text=if(pack.id=="whisper")infer(window) else window.map{infer(listOf(it))}.joinToString(" ")
       out.add(text)
      }
     }
     transcripts[index]=out;elapsed[index]=SystemClock.elapsedRealtime()-t0
     event("MODEL_END","complete",pack.name,seconds,elapsed[index])
     progress(index,seconds,"完成")
    }catch(e:Throwable){failure.set(true);event("MODEL_ERROR",e.toString(),pack.name);throw e}
   }
   fun runParallel(indices:List<Int>){
    val pool=Executors.newFixedThreadPool(2)
    try{
     val futures=indices.map{i->pool.submit(Runnable{if(!failure.get())runModel(i)})}
     var err:Throwable?=null
     for(f in futures){try{f.get()}catch(e:Exception){if(err==null)err=e.cause?:e}}
     err?.let{throw it}
    }finally{pool.shutdown()}
   }
   when(schedule){
    0->{runParallel(listOf(0,1));for(i in 2 until NpuModels.packs.size)runModel(i)}
    2->runParallel(NpuModels.packs.indices.toList())
    else->for(i in NpuModels.packs.indices)runModel(i)
   }
   require(transcripts.all{it.size==times.size}){"模型时间窗不一致"}
   NpuModels.packs.forEachIndexed{j,p->report.appendLine(p.name+"：请求 QNN HTP，"+transcripts[j].size+" 投票时间窗，耗时 "+elapsed[j]/1000.0+" 秒")}
   require(times.isNotEmpty()){"没有可转录音频"}
   update("五模型对齐投票中…",99)
   val srt=StringBuilder();val edited=StringBuilder();val check=StringBuilder();var count=0
   for(i in times.indices){
    checkCancelled();val variants=transcripts.map{it[i]}
    val vote=Consensus.vote(variants);val line=clean(vote.text).ifBlank{vote.text}
    if(line.isNotBlank()){count++;edited.appendLine(line);srt.appendLine(count).appendLine(ts(times[i].begin)+" --> "+ts(times[i].end)).appendLine(line).appendLine()}
    if(vote.uncertain){check.appendLine(ts(times[i].begin)+" --> "+ts(times[i].end));NpuModels.packs.forEachIndexed{j,p->check.appendLine(p.name+"："+variants[j])}; check.appendLine("投票："+line).appendLine()}
   }
   report.appendLine("音频秒："+times.last().end).appendLine("总耗时秒："+(android.os.SystemClock.elapsedRealtime()-begin)/1000.0)
   val results=linkedMapOf("五模型投票逐字稿.txt" to edited.toString(),"字幕.srt" to srt.toString(),"待核对.txt" to check.toString(),"性能报告.txt" to report.toString())
   NpuModels.packs.forEachIndexed{j,p->results[p.name+"-原始逐字稿.txt"]=transcripts[j].joinToString("\n")}
   event("RESULT","vote completed",audio=seconds)
   // Completed exports survive Activity recreation and process restarts.
   val saved=java.io.File(filesDir,"last-results");saved.mkdirs()
   for((name,body) in results)java.io.File(saved,name).writeText(body)
   File(saved,"Paraformer原始逐字稿.txt").delete()
   snapshot=Snapshot(false,"完成 · 五模型 NPU 投票 · "+count+" 段",100,edited.toString(),results)
  }catch(e:Throwable){snapshot=snapshot.copy(running=false,status=if(cancelled)"已停止转录" else "NPU 转录失败（未自动改用 CPU/GPU）："+e.toString())}
  finally{cache.deleteRecursively();finish()}
 }
 private fun decode(u:Uri, consume:(FloatArray,Int,Double)->Unit){
  val ex=MediaExtractor(); var codec:MediaCodec?=null
  try {
   ex.setDataSource(this,u,null)
   val i=(0 until ex.trackCount).firstOrNull{ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/")==true}?:error("没有音轨")
   ex.selectTrack(i); val f=ex.getTrackFormat(i); var rate=f.getInteger(MediaFormat.KEY_SAMPLE_RATE); var ch=f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
   val total=if(f.containsKey(MediaFormat.KEY_DURATION))f.getLong(MediaFormat.KEY_DURATION)/1e6 else 0.0
   val c=MediaCodec.createDecoderByType(f.getString(MediaFormat.KEY_MIME)!!); codec=c; c.configure(f,null,null,0); c.start()
   var inputDone=false; var done=false; val info=MediaCodec.BufferInfo(); var chunk=FloatArray(rate*9); var pos=0; var encoding=2
   fun emitFull(){
    // Look for a quiet 25 ms boundary in the last 1.3 s; carry remaining samples forward.
    val frame=(rate/40).coerceAtLeast(1);var cut=chunk.size;var best=Float.MAX_VALUE
    val from=(rate*78/10).coerceAtMost(chunk.size-frame)
    for(k in from until chunk.size-frame step frame){var e=0f;for(j in k until k+frame)e+=chunk[j]*chunk[j];if(e<best){best=e;cut=k+frame/2}}
    if(cut<rate*7)cut=chunk.size
    consume(chunk.copyOf(cut),rate,total)
    val remain=chunk.size-cut;val next=FloatArray(rate*9);chunk.copyInto(next,0,cut,chunk.size);chunk=next;pos=remain
   }
   while(!done){
    checkCancelled()
    if(!inputDone){val idx=c.dequeueInputBuffer(10000); if(idx>=0){ val b=c.getInputBuffer(idx)!!; val n=ex.readSampleData(b,0); if(n<0){c.queueInputBuffer(idx,0,0,0,MediaCodec.BUFFER_FLAG_END_OF_STREAM);inputDone=true}else{c.queueInputBuffer(idx,0,n,ex.sampleTime,0);ex.advance()} }}
    val idx=c.dequeueOutputBuffer(info,10000)
    if(idx==MediaCodec.INFO_OUTPUT_FORMAT_CHANGED){val o=c.outputFormat; rate=o.getInteger(MediaFormat.KEY_SAMPLE_RATE);ch=o.getInteger(MediaFormat.KEY_CHANNEL_COUNT);encoding=if(o.containsKey(MediaFormat.KEY_PCM_ENCODING))o.getInteger(MediaFormat.KEY_PCM_ENCODING) else 2; require(encoding==2||encoding==4){"不支持的 PCM 格式"}; if(pos==0)chunk=FloatArray(rate*9)}
    if(idx>=0){val b=c.getOutputBuffer(idx)!!; b.position(info.offset);b.limit(info.offset+info.size);b.order(ByteOrder.LITTLE_ENDIAN);val bytes=if(encoding==4)4 else 2
     while(b.remaining()>=ch*bytes){var sum=0f;repeat(ch){sum+=if(encoding==4)b.float else b.short/32768f};chunk[pos++]=sum/ch;if(pos==chunk.size){emitFull()}}
     done=(info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM)!=0;c.releaseOutputBuffer(idx,false)
    }
   }
   if(pos>0)consume(chunk.copyOf(pos),rate,total)
  }finally{codec?.release();ex.release()}
 }
}
